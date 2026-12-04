package me.rerere.rikkahub.data.qq

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class QqOfficialBotParserTest {

    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun `parses C2C_MESSAGE_CREATE with protocol-relative attachment URL`() {
        val d = json.parseToJsonElement("""
            {
              "id": "msg_c2c_1",
              "content": "hello official bot",
              "author": {"user_openid": "USER_OPENID_9"},
              "attachments": [
                {"content_type": "image/png", "filename": "shot.png", "url": "//cdn.example/shot.png", "size": 4096}
              ]
            }
        """.trimIndent()).jsonObject

        val msg = QqOfficialBotClient.parseDispatchEvent("C2C_MESSAGE_CREATE", "evt_1", d)
        assertNotNull(msg)
        msg!!
        assertEquals("qq:c2c:USER_OPENID_9", msg.chatKey)
        assertEquals("hello official bot", msg.text)
        assertEquals(1, msg.attachments.size)
        assertEquals("https://cdn.example/shot.png", msg.attachments[0].url)
        assertEquals(QqAttachmentKind.IMAGE, msg.attachments[0].kind)
    }

    @Test
    fun `parses GROUP_AT_MESSAGE_CREATE and strips mention tags`() {
        val d = json.parseToJsonElement("""
            {
              "id": "msg_grp_1",
              "group_openid": "GRP_OPENID_7",
              "content": "<@!bot123>  查一下天气",
              "author": {"member_openid": "MEM_OPENID_2"}
            }
        """.trimIndent()).jsonObject

        val msg = QqOfficialBotClient.parseDispatchEvent("GROUP_AT_MESSAGE_CREATE", "evt_2", d)
        assertNotNull(msg)
        msg!!
        assertEquals("qq:group:GRP_OPENID_7", msg.chatKey)
        assertEquals("MEM_OPENID_2", msg.senderId)
        assertEquals("查一下天气", msg.text)
        assertTrue(msg.isGroup)
        assertTrue(msg.mentionedBot)
    }

    @Test
    fun `ignores guild messages sent by bots`() {
        val d = json.parseToJsonElement("""
            {
              "id": "msg_ch_1",
              "channel_id": "CH_1",
              "content": "bot message",
              "author": {"id": "BOT_1", "username": "OtherBot", "bot": true}
            }
        """.trimIndent()).jsonObject

        assertNull(QqOfficialBotClient.parseDispatchEvent("AT_MESSAGE_CREATE", "evt_3", d))
    }

    @Test
    fun `builds valid identify and resume gateway payloads`() {
        val identify = json.parseToJsonElement(
            QqOfficialBotClient.buildIdentifyPayload("tok123", QqOfficialIntentsPreset.GROUP_AND_C2C.bitmask)
        ).jsonObject
        assertEquals("2", identify["op"].toString())
        assertEquals("\"QQBot tok123\"", identify["d"]!!.jsonObject["token"].toString())

        val resume = json.parseToJsonElement(
            QqOfficialBotClient.buildResumePayload("tok123", "sid-9", 42L)
        ).jsonObject
        assertEquals("6", resume["op"].toString())
        assertEquals("42", resume["d"]!!.jsonObject["seq"].toString())
    }
}
