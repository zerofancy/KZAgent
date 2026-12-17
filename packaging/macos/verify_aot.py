"""Verify the shipped DMG, including relocation and HotSpot's timestamp guard."""

import hashlib
import os
from pathlib import Path
import plistlib
import subprocess
import sys
import tempfile


def run(*args):
    return subprocess.run(args, check=True, capture_output=True, text=True).stdout


def verify(source, dmg):
    with tempfile.TemporaryDirectory(prefix="kzagent-dmg-aot-") as temporary:
        root = Path(temporary)
        mount = root / "mounted"
        run("/usr/bin/hdiutil", "attach", str(dmg), "-readonly", "-nobrowse",
            "-mountpoint", str(mount), "-plist")
        try:
            installed = root / "installed" / "KZAgent.app"
            run("/usr/bin/ditto", str(mount / "KZAgent.app"), str(installed))
        finally:
            run("/usr/bin/hdiutil", "detach", str(mount))

        app_dir = installed / "Contents/app"
        source_dir = source / "Contents/app"
        jars = sorted(source_dir.glob("*.jar"))
        if not jars or not (app_dir / "app.aot").is_file():
            raise RuntimeError("Release JARs or app.aot are missing")
        for original in [*jars, source_dir / "app.aot"]:
            copied = app_dir / original.name
            if hashlib.sha256(original.read_bytes()).digest() != hashlib.sha256(copied.read_bytes()).digest():
                raise RuntimeError(f"DMG changed file contents: {original.name}")
            # HotSpot stores and compares mtimes at whole-second precision.
            if int(original.stat().st_mtime) != int(copied.stat().st_mtime):
                raise RuntimeError(f"DMG changed file timestamp: {original.name}")

        with (installed / "Contents/Info.plist").open("rb") as stream:
            version = plistlib.load(stream).get("CFBundleShortVersionString")
        print(f"DMG {version}: {len(jars)} JARs and AOT cache preserve contents and timestamps.")

        cfg = (app_dir / "KZAgent.cfg").read_text()
        # Reuse the launcher's exact classpath order and JVM options.
        def values(key):
            return [
                line.split("=", 1)[1].replace("$APPDIR", str(app_dir))
                for line in cfg.splitlines() if line.startswith(key + "=")
            ]

        options = values("java-options")
        if not any(option.startswith("-XX:AOTCache=") for option in options):
            raise RuntimeError("Launcher does not enable AOT")
        if "--enable-native-access=ALL-UNNAMED" not in options:
            raise RuntimeError("Launcher does not enable Skiko/JNA native access")
        java = installed / "Contents/runtime/Contents/Home/bin/java"
        command = [
            str(java), *options, "-XX:AOTMode=on", "-Xlog:aot",
            "-cp", os.pathsep.join(values("app.classpath")), "-version",
        ]
        result = subprocess.run(command, capture_output=True, text=True)
        print(result.stdout + result.stderr)
        if result.returncode:
            raise RuntimeError("Relocated DMG application cannot load its AOT cache")

        # Ensure the check actually rejects a stale cache, rather than silently
        # falling back to ordinary class loading as the default launcher does.
        main_jar = app_dir / Path(values("app.classpath")[0]).name
        stat = main_jar.stat()
        os.utime(main_jar, (stat.st_atime, stat.st_mtime + 60))
        stale = subprocess.run(command, capture_output=True, text=True)
        if stale.returncode == 0 or "timestamp has changed" not in stale.stdout + stale.stderr:
            raise RuntimeError("Strict AOT verification did not reject a changed JAR timestamp")
        print("PASS: relocated AOT loads; changing a JAR timestamp correctly fails strict loading.")


if __name__ == "__main__":
    verify(Path(sys.argv[1]).resolve(), Path(sys.argv[2]).resolve())
