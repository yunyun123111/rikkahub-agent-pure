package me.rerere.rikkahub.data.qq

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class QqBotConfigAndWhitelistTest {

    private fun withTempStore(block: suspend (DataStore<Preferences>) -> Unit) = runBlocking {
        val dir = Files.createTempDirectory("qq-config-test").toFile()
        try {
            val store = PreferenceDataStoreFactory.create(
                produceFile = { File(dir, "qq_bot_test.preferences_pb") },
            )
            block(store)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `config round-trips all fields through DataStore`() = withTempStore { store ->
        val cfg = QqBotConfig(
            enabled = true,
            protocolMode = QqProtocolMode.OFFICIAL_BOT,
            oneBotWsUrl = "ws://10.0.0.2:3001",
            oneBotAccessToken = "ob_secret",
            oneBotReversePort = 9090,
            oneBotReversePath = "/custom/ws",
            oneBotGroupRequireAt = false,
            officialAppId = "10203040",
            officialAppSecret = "sec_xyz",
            officialSandbox = true,
            officialIntentsPreset = QqOfficialIntentsPreset.GROUP_C2C_AND_GUILD,
            whitelist = setOf("123456", "group:987654"),
            allowAll = false,
            defaultChatKey = "qq:c2c:OPENID_1",
            assistantId = "assist-uuid-1",
            streamScreenshots = false,
            maxCharsPerMessage = 1500,
        )
        store.edit { writeQqBotConfig(it, cfg) }
        val read = readQqBotConfig(store.data.first())
        assertEquals(cfg, read)
    }

    @Test
    fun `missing preferences read default config`() = withTempStore { store ->
        val read = readQqBotConfig(store.data.first())
        assertEquals(QqBotConfig(), read)
        assertFalse(read.isUsable)
    }

    @Test
    fun `chat target parser handles all canonical and shorthand formats`() {
        assertEquals(QqChatTarget.OneBotPrivate(12345L), QqChatTarget.parse("ob:p:12345"))
        assertEquals(QqChatTarget.OneBotGroup(67890L), QqChatTarget.parse("ob:g:67890"))
        assertEquals(QqChatTarget.OneBotGroup(67890L), QqChatTarget.parse("group:67890"))
        assertEquals(QqChatTarget.OfficialC2C("U1"), QqChatTarget.parse("qq:c2c:U1"))
        assertEquals(QqChatTarget.OfficialGroup("G1"), QqChatTarget.parse("qq:group:G1"))
        assertEquals(QqChatTarget.OfficialGuildChannel("C1"), QqChatTarget.parse("qq:ch:C1"))
        assertEquals(QqChatTarget.OfficialGuildDm("D1"), QqChatTarget.parse("qq:dms:D1"))
        assertEquals(
            QqChatTarget.OneBotPrivate(555L),
            QqChatTarget.parse("555", fallbackMode = QqProtocolMode.ONEBOT_FORWARD_WS),
        )
        assertEquals(
            QqChatTarget.OfficialC2C("OPEN123"),
            QqChatTarget.parse("OPEN123", fallbackMode = QqProtocolMode.OFFICIAL_BOT),
        )
        assertNull(QqChatTarget.parse("   "))
    }

    @Test
    fun `strict whitelist rejects empty list unless allowAll is enabled`() {
        val msg = QqIncomingMessage(
            messageId = "1",
            target = QqChatTarget.OneBotGroup(999L),
            senderId = "12345",
            text = "hi",
            isGroup = true,
            mentionedBot = true,
        )
        assertFalse(QqWhitelist.isAllowed(QqBotConfig(whitelist = emptySet(), allowAll = false), msg))
        assertTrue(QqWhitelist.isAllowed(QqBotConfig(whitelist = emptySet(), allowAll = true), msg))
        assertTrue(QqWhitelist.isAllowed(QqBotConfig(whitelist = setOf("12345")), msg))
        assertTrue(QqWhitelist.isAllowed(QqBotConfig(whitelist = setOf("group:999")), msg))
        assertTrue(QqWhitelist.isAllowed(QqBotConfig(whitelist = setOf("ob:g:999")), msg))
        assertFalse(QqWhitelist.isAllowed(QqBotConfig(whitelist = setOf("88888")), msg))
    }

    @Test
    fun `hasValidEndpoint validates per protocol`() {
        assertTrue(QqBotConfig(protocolMode = QqProtocolMode.ONEBOT_FORWARD_WS, oneBotWsUrl = "wss://bot.example/ws").hasValidEndpoint)
        assertFalse(QqBotConfig(protocolMode = QqProtocolMode.ONEBOT_FORWARD_WS, oneBotWsUrl = "http://bad").hasValidEndpoint)
        assertTrue(QqBotConfig(protocolMode = QqProtocolMode.ONEBOT_REVERSE_WS, oneBotReversePort = 8080).hasValidEndpoint)
        assertFalse(QqBotConfig(protocolMode = QqProtocolMode.ONEBOT_REVERSE_WS, oneBotReversePort = 80).hasValidEndpoint)
        assertNotNull(QqBotConfig(protocolMode = QqProtocolMode.OFFICIAL_BOT, officialAppId = "a", officialAppSecret = "b").takeIf { it.hasValidEndpoint })
        assertFalse(QqBotConfig(protocolMode = QqProtocolMode.OFFICIAL_BOT, officialAppId = "a", officialAppSecret = "").hasValidEndpoint)
    }
}
