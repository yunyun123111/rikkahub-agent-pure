package me.rerere.rikkahub.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class BotChannelSupportTest {

    @Test
    fun `markdown cleaner strips formatting while preserving code and URLs`() {
        val md = """
            # 标题
            这是 **粗体** 和 `inline_code` 与 [文档](https://example.com/doc)。
            > 引用内容
            ```kotlin
            val x = **not_bold**
            ```
        """.trimIndent()
        val plain = BotMarkdownCleaner.toPlainText(md)
        assertTrue(plain.contains("标题"))
        assertTrue(plain.contains("这是 粗体 和 inline_code 与 文档 (https://example.com/doc)。"))
        assertTrue(plain.contains("│ 引用内容"))
        assertTrue(plain.contains("[kotlin]\nval x = **not_bold**\n---"))
    }

    @Test
    fun `inbound dedup rejects duplicates within TTL and evicts beyond capacity`() {
        var now = 1_000L
        val dedup = InboundMessageDedup(maxEntries = 3, ttlMs = 10_000L, clock = { now })

        assertTrue(dedup.tryAcquire("m1"))
        assertFalse(dedup.tryAcquire("m1"))
        now += 15_000L
        assertTrue(dedup.tryAcquire("m1"))

        assertTrue(dedup.tryAcquire("m2"))
        assertTrue(dedup.tryAcquire("m3"))
        assertTrue(dedup.tryAcquire("m4"))
        // m1 was oldest and capacity is 3 -> evicted
        assertTrue(dedup.tryAcquire("m1"))
    }

    @Test
    fun `approval coordinator resolves numbered and shorthand replies only when pending`() {
        val coord = BotApprovalCoordinator()
        val convId = Uuid.random()
        assertNull(coord.tryConsumeApprovalReply("ob:p:1", "允许"))

        val p1 = coord.registerApproval("ob:p:1", convId, "call_1", "termux_run_command")
        val p2 = coord.registerApproval("ob:p:1", convId, "call_2", "ssh_exec")

        val r2 = coord.tryConsumeApprovalReply("ob:p:1", "/deny ${p2.index}")
        assertNotNull(r2)
        r2 as BotApprovalCoordinator.ApprovalCommand.Resolve
        assertEquals("call_2", r2.entry.toolCallId)
        assertFalse(r2.approved)

        val r1 = coord.tryConsumeApprovalReply("ob:p:1", "本对话允许")
        assertNotNull(r1)
        r1 as BotApprovalCoordinator.ApprovalCommand.Resolve
        assertEquals(p1.toolCallId, r1.entry.toolCallId)
        assertTrue(r1.approved)
        assertTrue(r1.chatScope)
        assertFalse(coord.hasPendingApprovals("ob:p:1"))
    }

    @Test
    fun `approval coordinator resolves numbered and free-form clarify questions`() {
        val coord = BotApprovalCoordinator()
        val convId = Uuid.random()
        coord.startClarify(
            BotApprovalCoordinator.PendingClarify(
                chatKey = "qq:c2c:u1",
                conversationId = convId,
                toolCallId = "ask_1",
                questions = listOf(
                    BotApprovalCoordinator.ClarifyQuestion("q1", "选哪个环境?", listOf("生产", "测试")),
                    BotApprovalCoordinator.ClarifyQuestion("q2", "输入备注", emptyList()),
                ),
            )
        )

        val res1 = coord.tryConsumeClarifyReply("qq:c2c:u1", "2")!!
        assertEquals("测试", res1.chosenAnswer)
        assertFalse(res1.isComplete)

        val res2 = coord.tryConsumeClarifyReply("qq:c2c:u1", "立刻执行")!!
        assertEquals("立刻执行", res2.chosenAnswer)
        assertTrue(res2.isComplete)
        assertNull(coord.currentClarify("qq:c2c:u1"))
    }
}
