package me.rerere.rikkahub.data.qq

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OneBotV11CodecTest {

    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun `parses group array message with @bot, reply, text, and image`() {
        val raw = """
            {
              "post_type": "message",
              "message_type": "group",
              "self_id": 10001,
              "user_id": 20002,
              "group_id": 30003,
              "message_id": 901,
              "sender": {"nickname": "Alice", "card": "群名片Alice"},
              "message": [
                {"type": "reply", "data": {"id": "880"}},
                {"type": "at", "data": {"qq": "10001"}},
                {"type": "text", "data": {"text": " 看看这张图 "}},
                {"type": "image", "data": {"file": "abc.jpg", "url": "https://img.example/1.jpg"}}
              ]
            }
        """.trimIndent()
        val msg = OneBotV11Codec.parseMessageEvent(json.parseToJsonElement(raw).jsonObject)
        assertNotNull(msg)
        msg!!
        assertEquals("ob:g:30003", msg.chatKey)
        assertEquals("20002", msg.senderId)
        assertEquals("群名片Alice", msg.senderName)
        assertEquals("看看这张图", msg.text)
        assertTrue(msg.isGroup)
        assertTrue(msg.mentionedBot)
        assertEquals("880", msg.replyToMessageId)
        assertEquals(1, msg.attachments.size)
        assertEquals(QqAttachmentKind.IMAGE, msg.attachments[0].kind)
        assertEquals("https://img.example/1.jpg", msg.attachments[0].url)
    }

    @Test
    fun `parses string CQ-code private message and unescapes entities`() {
        val raw = """
            {
              "post_type": "message",
              "message_type": "private",
              "self_id": 10001,
              "user_id": 55555,
              "message_id": 902,
              "sender": {"nickname": "Bob"},
              "message": "hello &#91;a&#44;b&#93; &amp; ok [CQ:file,name=test.txt,url=https://f.example/test.txt,file_size=1234]"
            }
        """.trimIndent()
        val msg = OneBotV11Codec.parseMessageEvent(json.parseToJsonElement(raw).jsonObject)
        assertNotNull(msg)
        msg!!
        assertEquals("ob:p:55555", msg.chatKey)
        assertFalse(msg.isGroup)
        assertEquals("hello [a,b] & ok", msg.text)
        assertEquals(1, msg.attachments.size)
        assertEquals(QqAttachmentKind.FILE, msg.attachments[0].kind)
        assertEquals("test.txt", msg.attachments[0].fileName)
        assertEquals(1234L, msg.attachments[0].sizeBytes)
    }

    @Test
    fun `ignores self-echoed messages`() {
        val raw = """
            {
              "post_type": "message",
              "message_type": "private",
              "self_id": 10001,
              "user_id": 10001,
              "message_id": 903,
              "message": "echo"
            }
        """.trimIndent()
        assertNull(OneBotV11Codec.parseMessageEvent(json.parseToJsonElement(raw).jsonObject))
    }
}
