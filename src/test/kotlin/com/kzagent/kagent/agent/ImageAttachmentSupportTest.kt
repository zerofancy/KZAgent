package com.kzagent.kagent.agent

import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import com.kzagent.kagent.desktop.FileSessionRepository
import com.kzagent.kagent.desktop.toDisplayMessages
import com.kzagent.kagent.desktop.ui.cleanupTemporaryImages
import com.kzagent.kagent.desktop.ui.importImagePaths
import com.kzagent.kagent.desktop.ui.importImagesFromTransferable
import com.kzagent.kagent.desktop.ui.isPasteShortcut
import com.kzagent.kagent.desktop.ui.persistPendingImages
import com.kzagent.kagent.llm.AgentMessage
import com.kzagent.kagent.llm.AssistantReply
import com.kzagent.kagent.llm.ChatModel
import com.kzagent.kagent.llm.ImageAttachment
import com.kzagent.kagent.llm.toOpenAiJson
import com.kzagent.kagent.tools.ToolRegistry
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.awt.Image
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.Transferable
import java.awt.datatransfer.UnsupportedFlavorException
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ImageAttachmentSupportTest {

    @Test
    fun `persists image into session attachments directory and encodes data url`() {
        val dir = createTempDirectory("kzagent-img-store")
        try {
            val sessionFile = dir.resolve("session-1.jsonl")
            val sourcePng = dir.resolve("screenshot.png")
            Files.write(sourcePng, createTestPngBytes(32, 16))

            val persisted = SessionAttachmentStore.persistImageFile(sessionFile, sourcePng)
            val savedPath = Path.of(persisted.path)
            assertTrue(Files.isRegularFile(savedPath))
            assertTrue(savedPath.startsWith(SessionAttachmentFiles.forSession(sessionFile)))
            assertEquals("image/png", persisted.mimeType)
            assertEquals("screenshot.png", persisted.fileName)
            assertEquals(32, persisted.width)
            assertEquals(16, persisted.height)
            assertTrue(persisted.sizeBytes > 0L)

            val dataUrl = SessionAttachmentStore.readAsDataUrl(persisted)
            assertNotNull(dataUrl)
            assertTrue(dataUrl.startsWith("data:image/png;base64,"))
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `rejects unsupported or missing image files`() {
        val dir = createTempDirectory("kzagent-img-invalid")
        try {
            val sessionFile = dir.resolve("session-1.jsonl")
            val textFile = dir.resolve("notes.txt")
            Files.writeString(textFile, "not an image")

            assertFailsWith<IllegalArgumentException> {
                SessionAttachmentStore.persistImageFile(sessionFile, textFile)
            }
            assertFailsWith<IllegalArgumentException> {
                SessionAttachmentStore.persistImageFile(sessionFile, dir.resolve("missing.png"))
            }
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `serializes user message to OpenAI string or multimodal vision array`() {
        val dir = createTempDirectory("kzagent-img-openai")
        try {
            val plain = AgentMessage.User("hello").toOpenAiJson()
            assertEquals(JsonPrimitive("hello"), plain["content"])

            val sessionFile = dir.resolve("session-1.jsonl")
            val pngFile = dir.resolve("ui.png")
            Files.write(pngFile, createTestPngBytes(12, 12))
            val attachment = SessionAttachmentStore.persistImageFile(sessionFile, pngFile)

            val multimodal = AgentMessage.User("请看这张图", listOf(attachment)).toOpenAiJson()
            val parts = multimodal["content"]!!.jsonArray
            assertEquals(2, parts.size)
            assertEquals("text", parts[0].jsonObject["type"]!!.jsonPrimitive.content)
            assertEquals("请看这张图", parts[0].jsonObject["text"]!!.jsonPrimitive.content)
            assertEquals("image_url", parts[1].jsonObject["type"]!!.jsonPrimitive.content)
            val url = parts[1].jsonObject["image_url"]!!.jsonObject["url"]!!.jsonPrimitive.content
            assertTrue(url.startsWith("data:image/png;base64,"))

            // Image-only message omits empty text block
            val imageOnly = AgentMessage.User("", listOf(attachment)).toOpenAiJson()
            assertEquals(1, imageOnly["content"]!!.jsonArray.size)
            assertEquals("image_url", imageOnly["content"]!!.jsonArray[0].jsonObject["type"]!!.jsonPrimitive.content)

            // Missing file gracefully degrades to text notice instead of throwing
            val missingAttachment = ImageAttachment(
                path = dir.resolve("deleted.png").toString(),
                mimeType = "image/png",
                fileName = "deleted.png",
            )
            val degraded = AgentMessage.User("desc", listOf(missingAttachment)).toOpenAiJson()
            val degradedParts = degraded["content"]!!.jsonArray
            assertEquals("text", degradedParts[1].jsonObject["type"]!!.jsonPrimitive.content)
            assertTrue(degradedParts[1].jsonObject["text"]!!.jsonPrimitive.content.contains("deleted.png"))
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `persists and restores user image attachments across JSONL and context snapshot`() = runTest {
        val dir = createTempDirectory("kzagent-img-jsonl")
        try {
            val sessionFile = dir.resolve("session-2.jsonl")
            val pngFile = dir.resolve("bug.png")
            Files.write(pngFile, createTestPngBytes(20, 10))
            val attachment = SessionAttachmentStore.persistImageFile(sessionFile, pngFile)

            val writer = SessionWriter(sessionFile)
            writer.append(AgentMessage.User("看下报错截图", listOf(attachment)))
            writer.append(AgentMessage.Assistant("已收到图片"))

            val reader = SessionReader(dir)
            val loaded = reader.loadFile(sessionFile)
            assertEquals(2, loaded.size)
            val restoredUser = loaded[0] as AgentMessage.User
            assertEquals("看下报错截图", restoredUser.content)
            assertEquals(1, restoredUser.images.size)
            assertEquals(attachment.path, restoredUser.images[0].path)
            assertEquals("image/png", restoredUser.images[0].mimeType)
            assertEquals("bug.png", restoredUser.images[0].fileName)
            assertEquals(20, restoredUser.images[0].width)
            assertEquals(10, restoredUser.images[0].height)

            // DisplayMessage projection preserves images
            val display = loaded.toDisplayMessages()
            assertEquals(1, display[0].images.size)
            assertEquals("bug.png", display[0].images[0].fileName)

            // Snapshot also preserves image attachments
            writer.appendContextSnapshot(listOf(AgentMessage.Summary("summary"), restoredUser), tokens = 1200)
            val fromSnapshot = reader.loadFile(sessionFile)
            assertEquals(2, fromSnapshot.size)
            val snapshotUser = fromSnapshot[1] as AgentMessage.User
            assertEquals(1, snapshotUser.images.size)
            assertEquals(attachment.path, snapshotUser.images[0].path)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `estimateContextTokens and compression account for image attachments`() = runTest {
        val dir = createTempDirectory("kzagent-img-compress")
        try {
            val sessionFile = dir.resolve("session-3.jsonl")
            val attachment = ImageAttachment(
                path = dir.resolve("mock.png").toString(),
                mimeType = "image/png",
                fileName = "mock.png",
            )
            val plainTokens = estimateContextTokens(listOf(AgentMessage.User("hi")))
            val withImageTokens = estimateContextTokens(listOf(AgentMessage.User("hi", listOf(attachment))))
            assertTrue(withImageTokens - plainTokens >= 1000)

            var capturedSummaryPrompt = ""
            val fakeModel = object : ChatModel {
                override suspend fun chat(messages: List<AgentMessage>, tools: List<JsonObject>): AssistantReply {
                    return AssistantReply(content = "ok")
                }

                override suspend fun chatStreaming(
                    messages: List<AgentMessage>,
                    tools: List<JsonObject>,
                    onPartialContent: (String) -> Unit,
                ): AssistantReply {
                    capturedSummaryPrompt = (messages.last() as AgentMessage.User).content
                    return AssistantReply(content = "压缩后的摘要")
                }
            }
            val agent = CodingAgent(
                model = fakeModel,
                tools = ToolRegistry(emptyList()),
                promptBuilder = PromptBuilder(dir),
                sessionWriter = SessionWriter(sessionFile),
                contextWindowSize = 10_000,
                autoCompressionKeepLastN = 1,
            )
            val history = listOf(
                AgentMessage.User("看这个界面", listOf(attachment)),
                AgentMessage.Assistant("好的"),
                AgentMessage.User("继续"),
            )
            val compressed = agent.compressHistory(history, keepLastN = 1)
            assertTrue(capturedSummaryPrompt.contains("Attached 1 image(s): mock.png"))
            assertEquals(2, compressed.size)
            assertTrue(compressed[0] is AgentMessage.Summary)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `deleting session cleans up session attachments directory`() = runTest {
        val dir = createTempDirectory("kzagent-img-delete")
        try {
            val repo = FileSessionRepository(dir)
            val created = repo.create(dir, "带图会话")
            val sourcePng = dir.resolve("src.png")
            Files.write(sourcePng, createTestPngBytes(8, 8))
            val persisted = SessionAttachmentStore.persistImageFile(created.sessionFile, sourcePng)
            val attachmentsDir = SessionAttachmentFiles.forSession(created.sessionFile)
            assertTrue(Files.isDirectory(attachmentsDir))
            assertTrue(Files.isRegularFile(Path.of(persisted.path)))

            repo.delete(created.sessionFile)
            assertFalse(Files.exists(attachmentsDir))
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `clipboard and drag import helpers validate count, format, and paste shortcuts`() {
        val dir = createTempDirectory("kzagent-img-import")
        try {
            assertTrue(isPasteShortcut(Key.V, isCtrlPressed = false, isMetaPressed = true, isAltPressed = false, isMacOs = true, eventType = KeyEventType.KeyDown))
            assertFalse(isPasteShortcut(Key.V, isCtrlPressed = true, isMetaPressed = false, isAltPressed = false, isMacOs = true, eventType = KeyEventType.KeyDown))
            assertTrue(isPasteShortcut(Key.V, isCtrlPressed = true, isMetaPressed = false, isAltPressed = false, isMacOs = false, eventType = KeyEventType.KeyDown))
            assertFalse(isPasteShortcut(Key.V, isCtrlPressed = true, isMetaPressed = false, isAltPressed = false, isMacOs = false, eventType = KeyEventType.KeyUp))

            val validPng = dir.resolve("ok.png")
            val invalidTxt = dir.resolve("bad.txt")
            Files.write(validPng, createTestPngBytes(10, 10))
            Files.writeString(invalidTxt, "hello")

            val result = importImagePaths(listOf(validPng, invalidTxt), currentCount = 0)
            assertEquals(1, result.attachments.size)
            assertNotNull(result.error)

            val atLimit = importImagePaths(listOf(validPng), currentCount = SessionAttachmentStore.MAX_IMAGES_PER_MESSAGE)
            assertTrue(atLimit.attachments.isEmpty())
            assertNotNull(atLimit.error)

            // ImageFlavor clipboard transferable creates a temporary PNG and persists cleanly
            val awtImage = BufferedImage(14, 14, BufferedImage.TYPE_INT_ARGB)
            val transferable = object : Transferable {
                override fun getTransferDataFlavors(): Array<DataFlavor> = arrayOf(DataFlavor.imageFlavor)
                override fun isDataFlavorSupported(flavor: DataFlavor): Boolean = flavor == DataFlavor.imageFlavor
                override fun getTransferData(flavor: DataFlavor): Any =
                    if (flavor == DataFlavor.imageFlavor) awtImage else throw UnsupportedFlavorException(flavor)
            }
            val pasted = importImagesFromTransferable(transferable, currentCount = 0)
            assertNotNull(pasted)
            assertEquals(1, pasted.attachments.size)
            assertTrue(pasted.attachments[0].isTemporary)
            val tempFile = pasted.attachments[0].path
            assertTrue(Files.isRegularFile(tempFile))

            val sessionFile = dir.resolve("session-clip.jsonl")
            val persisted = persistPendingImages(sessionFile, pasted.attachments)
            assertEquals(1, persisted.size)
            assertTrue(Files.isRegularFile(Path.of(persisted[0].path)))
            // Temporary clipboard image is cleaned up after persisting into session attachments
            assertFalse(Files.exists(tempFile))

            // Text-only transferable returns null so normal text paste proceeds
            val textOnly = object : Transferable {
                override fun getTransferDataFlavors(): Array<DataFlavor> = arrayOf(DataFlavor.stringFlavor)
                override fun isDataFlavorSupported(flavor: DataFlavor): Boolean = flavor == DataFlavor.stringFlavor
                override fun getTransferData(flavor: DataFlavor): Any = "plain text"
            }
            assertNull(importImagesFromTransferable(textOnly, currentCount = 0))
            cleanupTemporaryImages(emptyList())
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    private fun createTestPngBytes(width: Int, height: Int): ByteArray {
        val image = BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB)
        return ByteArrayOutputStream().use { out ->
            ImageIO.write(image, "png", out)
            out.toByteArray()
        }
    }
}
