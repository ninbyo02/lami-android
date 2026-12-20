package io.github.ninbyo02.lami.skills.payment

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LinkTestPaymentTest {
    @Test fun onlyExplicitLinkTestRequestsOpenReview() {
        assertEquals(LinkTestCommand(100, false), linkTestCommand("ラミィ、Linkで１００円のテスト決済をして"))
        assertEquals(LinkTestCommand(1234, false), linkTestCommand("リンクで1,234円の決済テストをして"))
        assertEquals(LinkTestCommand(100, true), linkTestCommand("Linkのテスト決済の状況を教えて"))
        assertEquals(LinkTestCommand(null, false), linkTestCommand("Linkで1.5円のテスト決済"))
        assertNull(linkTestCommand("Linkで100円支払って"))
        assertNull(linkTestCommand("Linkのテスト決済の方法を教えて"))
        assertNull(linkTestCommand("Linkのテスト決済スキルを実装して"))
        assertNull(linkTestCommand("Linkでテスト決済しないで"))
    }

    @Test fun approvalLinkMustBeAnActualLinkApprovalPage() {
        val valid = "https://app.link.com/activity/approve/lsrq_Test01"
        assertEquals(valid, linkTestApprovalUrl(valid))
        assertNull(linkTestApprovalUrl("http://app.link.com/activity/approve/lsrq_Test01"))
        assertNull(linkTestApprovalUrl("https://app.link.com.evil.test/activity/approve/lsrq_Test01"))
        assertNull(linkTestApprovalUrl("https://app.link.com@evil.test/activity/approve/lsrq_Test01"))
        assertNull(linkTestApprovalUrl("https://app.link.com/settings"))
    }
}
