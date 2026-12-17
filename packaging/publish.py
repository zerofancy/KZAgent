#!/usr/bin/env python3
"""把已构建的 KZAgent 安装包发布到更新服务：R2 直传后原子发布分发。"""

import argparse
import hashlib
import http.client
import json
import os
import platform
import re
import sys
import time
import urllib.parse
import uuid
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
# Gradle 任务 generateAppVersionMetadata 的产物，与安装包内打包的版本元数据同源。
VERSION_METADATA = ROOT / "build/generated/resources/appMetadata/com/kzagent/kagent/app-version.properties"
CHANGELOG = ROOT / "CHANGELOG.md"
DEFAULT_BASE_URL = "https://zp.ntutn.top"
DEFAULT_SOFTWARE = "kzagent"
# 到更新服务的 TLS 握手可能间歇性失败：每一步只重试连接失败和可重试状态，
# 且始终沿用同一个幂等键与相同的请求字节。
CONNECT_TIMEOUT = 10
READ_TIMEOUT = 60
UPLOAD_READ_TIMEOUT = 120
STEP_DEADLINE = 240
UPLOAD_DEADLINE = 1800
RETRYABLE_STATUS = {429, 500, 502, 503, 504}
# 与桌面端 desktopPackageTypeForOs 的严格映射保持一致。
PACKAGE_TYPE_BY_OS = {"MacOS": "dmg", "Windows": "exe", "Linux": "deb"}
OS_BY_SYSTEM = {"Darwin": "MacOS", "Windows": "Windows", "Linux": "Linux"}
ARCH_BY_MACHINE = {"arm64": "ARM64", "aarch64": "ARM64", "x86_64": "X86_64", "amd64": "X86_64"}
DISPLAY_NAME = {"MacOS": "macOS", "X86_64": "x86_64"}
USER_AGENT = "KZAgent-Publisher"
# Token 与预签名 uploadUrl 都属于凭据，任何输出都必须先经过 scrub()。
SECRETS = []


class PublishError(Exception):
    pass


def scrub(text):
    for secret in SECRETS:
        text = text.replace(secret, "<redacted>")
    return str(text)


def say(text):
    print(scrub(text), flush=True)


def check(condition, message):
    if not condition:
        raise PublishError(message)


class _Connection(http.client.HTTPSConnection):
    """握手阶段用较短的超时以便快速换地址重试，传输阶段再放宽。"""

    def __init__(self, host, port, read_timeout):
        # 较大的分块可以减少上传大文件时的系统调用次数。
        super().__init__(host, port, timeout=CONNECT_TIMEOUT, blocksize=1 << 16)
        self.read_timeout = read_timeout

    def connect(self):
        super().connect()
        self.sock.settimeout(self.read_timeout)


def read_properties(path):
    values = {}
    if path.is_file():
        for raw_line in path.read_text(encoding="utf-8").splitlines():
            line = raw_line.strip()
            match = None if line.startswith(("#", "!")) else re.match(r"([^=:\s]+)\s*[=:]\s*(.*)$", line)
            if match:
                values[match.group(1)] = match.group(2).strip()
    return values


def json_field(payload, *keys):
    try:
        value = json.loads(payload)
        for key in keys:
            value = value[key]
        return value
    except (ValueError, KeyError, IndexError, TypeError):
        return None


def safe_url(url):
    # 预签名地址的查询串本身就是凭据，展示时只保留路径。
    return url.split("?", 1)[0]


def describe_error(status, payload):
    code = json_field(payload, "error", "code")
    if code is not None:
        message = json_field(payload, "error", "message")
        return f"HTTP {status} {code}: {message} (retryable={json_field(payload, 'error', 'retryable')})"
    # 对象存储的错误正文是 XML，可能带访问密钥标识，只提取错误码。
    xml_code = re.search(rb"<Code>(.*?)</Code>", payload)
    if xml_code:
        return f"HTTP {status} {xml_code.group(1).decode('utf-8', 'replace')}"
    return f"HTTP {status} {payload[:300]!r}"


def retry_delay(headers):
    try:
        return min(float(headers.get("Retry-After", 2)), 30)
    except ValueError:
        return 2


def send(method, url, body=None, headers=None, deadline=STEP_DEADLINE, read_timeout=READ_TIMEOUT):
    """发送 HTTPS 请求并返回 (status, headers, body)。

    只重试连接失败与可重试的状态码；不跟随重定向，3xx 原样返回给调用方。
    """
    check(url.startswith("https://"), f"只允许 HTTPS 地址：{safe_url(url)}")
    target = urllib.parse.urlsplit(url)
    path = target.path + (f"?{target.query}" if target.query else "")
    request_headers = {"User-Agent": USER_AGENT, **(headers or {})}
    limit = time.monotonic() + deadline
    while True:
        if hasattr(body, "seek"):
            body.seek(0)
        connection = _Connection(target.hostname, target.port, read_timeout)
        try:
            try:
                connection.request(method, path, body=body, headers=request_headers)
                response = connection.getresponse()
                status, response_headers, payload = response.status, response.headers, response.read()
            finally:
                connection.close()
        except (OSError, http.client.HTTPException) as error:
            if time.monotonic() >= limit:
                raise PublishError(f"{method} {safe_url(url)}: {type(error).__name__} {error}") from None
            time.sleep(2)
            continue
        unretryable = json_field(payload, "error", "retryable") is False
        if status in RETRYABLE_STATUS and not unretryable and time.monotonic() < limit:
            time.sleep(retry_delay(response_headers))
            continue
        return status, response_headers, payload


def api(token, base_url, method, path, key=None, payload=None):
    """调用发布接口。带幂等键的请求重试时沿用同一个键和同一份请求字节。"""
    headers = {"Authorization": f"Bearer {token}"}
    if key is not None:
        headers.update({"Content-Type": "application/json", "Idempotency-Key": key})
    return send(method, base_url.rstrip("/") + path, payload, headers)


def target():
    system, machine = platform.system(), platform.machine().lower()
    os_name = OS_BY_SYSTEM.get(system)
    arch = ARCH_BY_MACHINE.get(machine)
    check(os_name and arch, f"无法在 {system}/{machine} 上确定发布目标")
    return os_name, arch, PACKAGE_TYPE_BY_OS[os_name]


def sha256(path):
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for block in iter(lambda: stream.read(1 << 20), b""):
            digest.update(block)
    return digest.hexdigest()


def release_notes(version):
    """面向用户的更新说明取自 CHANGELOG 对应版本，不包含面向开发的验证记录。"""
    match = re.search(rf"^## {re.escape(version)}\b[^\n]*\n(.*?)(?=^## |\Z)", CHANGELOG.read_text(encoding="utf-8"), re.S | re.M)
    check(match is not None, f"CHANGELOG.md 中没有 {version} 的条目")
    body = re.split(r"(?m)^### 验证\s*$", match.group(1))[0].strip()
    check(body, f"CHANGELOG.md 中 {version} 的条目为空")
    markdown = f"## KZAgent {version}\n\n{body}"
    plain = re.sub(r"(?m)^#+\s*", "", markdown).replace("`", "").replace("**", "")
    return markdown, plain.strip()


def live_summary(base_url, query):
    status, _, payload = send("GET", base_url.rstrip("/") + "/api/v1/updates?" + query)
    title = json_field(payload, "items", 0, "latest", "distributionTitle")
    if status == 200 and title:
        return f"{title} (versionCode {json_field(payload, 'items', 0, 'latest', 'versionCode')})"
    return f"暂无（{describe_error(status, payload)}）"


def main():
    global USER_AGENT
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("installer", type=Path, help="要发布的安装包（在本机对应平台上构建）")
    installer = parser.parse_args().installer.resolve()
    check(installer.is_file(), f"安装包不存在：{installer}")

    properties = read_properties(ROOT / "local.properties")
    # 本机从 local.properties 读取，CI 通过环境变量注入；Token 只留在进程内存中。
    token = (os.environ.get("PUBLISH_TOKEN") or properties.get("updater.publish.token", "")).strip()
    check(token and not re.search(r"\s", token), "缺少有效的发布 Token（PUBLISH_TOKEN 或 updater.publish.token）")
    SECRETS.append(token)
    base_url = properties.get("updater.publish.url") or DEFAULT_BASE_URL
    software = properties.get("updater.publish.software") or DEFAULT_SOFTWARE

    version = read_properties(VERSION_METADATA)
    version_name, version_code = version.get("versionName"), version.get("versionCode")
    check(version_name and version_code, f"缺少版本元数据，请先构建 Release：{VERSION_METADATA}")
    check(version_name in installer.name, f"安装包 {installer.name} 与版本元数据 {version_name} 不一致")
    USER_AGENT = f"KZAgent-Publisher/{version_name}"

    os_name, arch, package_type = target()
    notes_markdown, notes_plain = release_notes(version_name)
    title = f"KZAgent {version_name}"
    package_name = " ".join((DISPLAY_NAME.get(os_name, os_name), DISPLAY_NAME.get(arch, arch), package_type.upper()))
    size = installer.stat().st_size
    digest = sha256(installer)
    query = urllib.parse.urlencode({"software": software, "os": os_name, "arch": arch, "packageType": package_type})
    publish = f"/api/v1/publish/{software}"

    say(f"发布目标：{software} {os_name}/{arch} {package_type}，版本 {version_name} (versionCode {version_code})")
    say(f"安装包：{installer}，{size} 字节，SHA-256 {digest}")
    say(f"分发：{title}，软件包：{package_name}")
    say(f"发布前线上状态：{live_summary(base_url, query)}")

    # 1. 登记上传：文件名、字节数与 SHA-256 必须来自实际文件。
    registration = json.dumps({
        "filename": installer.name, "size": str(size),
        "checksumAlgorithm": "sha256", "checksumValue": digest,
    }, separators=(",", ":")).encode("utf-8")
    status, _, payload = api(token, base_url, "POST", publish + "/uploads", str(uuid.uuid4()), registration)
    check(status in (200, 201), f"登记上传失败：{describe_error(status, payload)}")
    grant = json.loads(payload)
    upload_id = grant["uploadId"]
    SECRETS.append(grant["uploadUrl"])
    say(f"[1/5] 登记上传：HTTP {status}，uploadId {upload_id}，有效期至 {grant.get('expiresAt')}")

    # 2. 直传预签名地址：不携带 Authorization，也不跟随重定向。
    # 对象存储要求明确的 Content-Length，不接受分块传输。
    with installer.open("rb") as stream:
        status, _, payload = send(grant.get("method", "PUT"), grant["uploadUrl"], stream,
                                  {"Content-Length": str(size), **grant["headers"]}, UPLOAD_DEADLINE, UPLOAD_READ_TIMEOUT)
    check(status in (200, 201, 204), f"上传失败：{describe_error(status, payload)}")
    say(f"[2/5] 上传完成：HTTP {status}")

    # 3. 完成校验：只有 READY 可用于发布；202 时遵循 Retry-After 后查询状态。
    complete_key = str(uuid.uuid4())
    for _ in range(30):
        status, headers, payload = api(token, base_url, "POST", f"{publish}/uploads/{upload_id}/complete", complete_key, b"{}")
        check(status in (200, 202), f"完成校验失败：{describe_error(status, payload)}")
        if status == 200 and json_field(payload, "status") == "READY":
            break
        time.sleep(retry_delay(headers))
        status, _, payload = api(token, base_url, "GET", f"{publish}/uploads/{upload_id}")
        check(status == 200, f"查询上传状态失败：{describe_error(status, payload)}")
        state = json_field(payload, "status")
        check(state not in ("REJECTED", "EXPIRED"), f"上传状态为 {state}，需重新登记并上传")
        if state == "READY":
            break
    else:
        raise PublishError("上传校验未在限定次数内到达 READY")
    say(f"[3/5] 上传校验：{json_field(payload, 'status') or 'READY'}")

    # 4. 发布分发：引用 uploadId，使用新的幂等键；成功后立即公开。
    distribution = json.dumps({
        "title": title,
        "descriptionMarkdown": notes_markdown,
        "descriptionPlainText": notes_plain,
        "packages": [{
            "name": package_name, "packageType": package_type,
            "versionCode": str(version_code), "versionName": version_name,
            "targets": [{"os": os_name, "arch": arch}],
            "source": "r2", "uploadId": upload_id,
        }],
    }, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
    status, _, payload = api(token, base_url, "POST", publish + "/distributions", str(uuid.uuid4()), distribution)
    check(status in (200, 201), f"发布分发失败：{describe_error(status, payload)}")
    receipt = json.loads(payload)["packages"][0]
    check(receipt.get("packageSize") == str(size) and receipt.get("checksumValue") == digest,
          f"发布回执与本地文件不一致：{receipt.get('packageSize')} 字节，摘要 {receipt.get('checksumValue')}")
    say(f"[4/5] 发布分发：HTTP {status}，distributionId {json_field(payload, 'distributionId')}，packageId {receipt.get('packageId')}")

    # 5. 回读公开更新接口与下载地址，确认用户实际拿到的内容与本地文件一致。
    status, _, payload = send("GET", base_url.rstrip("/") + "/api/v1/updates?" + query)
    latest = json_field(payload, "items", 0, "latest")
    check(status == 200 and latest, f"公开更新接口未返回已发布包：{describe_error(status, payload)}")
    check(latest["versionCode"] == str(version_code) and latest["packageSize"] == str(size) and latest["checksumValue"] == digest,
          f"公开更新记录与本地文件不一致：{latest}")
    download_url = latest["downloadUrl"]
    status, headers, _ = send("HEAD", download_url)
    check(status == 200 and headers.get("Content-Length") == str(size), f"下载地址校验失败：HTTP {status}，Content-Length {headers.get('Content-Length')}")
    say(f"[5/5] 回读确认：{latest['distributionTitle']} versionCode {latest['versionCode']}，大小与 SHA-256 一致，下载地址 HTTP 200")
    say(f"PASS: {title} 已发布到 {os_name}/{arch} {package_type}：{download_url}")


if __name__ == "__main__":
    try:
        main()
    except PublishError as failure:
        say(f"FAIL: {failure}")
        sys.exit(1)
    except (KeyError, ValueError) as failure:
        say(f"FAIL: 接口返回内容与预期不符：{failure!r}")
        sys.exit(1)
    except KeyboardInterrupt:
        say("FAIL: 已中断")
        sys.exit(130)
