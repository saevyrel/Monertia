package com.monertia.core.notification

import org.junit.Assert.*
import org.junit.Test

class NotificationPlatformTest {
    private fun payment(pkg: String, text: String = "已支付¥14.21") =
        CapturedNotification(pkg, "test", 1L, 2L, "支付通知", text)

    @Test fun everySupportedPackageUsesOneClassifier() {
        for (source in NotificationPlatform.entries) for (pkg in source.packages) {
            assertSame(source, NotificationPlatform.resolve(pkg))
            assertNull(NotificationPlatform.resolve("unrelated.$pkg"))
            assertNull(NotificationPlatform.resolve("$pkg.unrelated"))
            assertEquals(source.group == PlatformGroup.BANK, NotificationSourceClassifier.isBankAppPackage(pkg))
            if (source.group == PlatformGroup.CARRIER) {
                assertEquals(source.channel, NotificationSourceClassifier.carrierOf(payment(pkg), "", ""))
            } else {
                assertEquals(source.channel, NotificationSourceClassifier.channelOf(payment(pkg)))
            }
        }
    }

    @Test fun knownAliasesAndSharedLedgerChannels() {
        assertSame(NotificationPlatform.CCB, NotificationPlatform.resolve("com.chinamworld.main"))
        assertSame(NotificationPlatform.CCB, NotificationPlatform.resolve("com.ccb"))
        assertSame(NotificationPlatform.BOC, NotificationPlatform.resolve("com.chinamworld.bocmbci"))
        assertSame(NotificationPlatform.ALIPAY, NotificationPlatform.resolve("com.eg.android.AlipayGphone"))
        assertNull(NotificationPlatform.resolve("com.android.cts.ctsshim"))
        assertEquals(NotificationPlatform.JD.channel, NotificationPlatform.JD_FINANCE.channel)
        assertNotEquals(NotificationPlatform.JD.name, NotificationPlatform.JD_FINANCE.name)
    }

    @Test fun newSourcesAcceptPaymentsAndRejectPromotion() {
        for (pkg in listOf("com.jd.jrapp", "com.xunmeng.pinduoduo")) {
            val parsed = NotificationParser().parse(payment(pkg))
            assertEquals(pkg, ParsedKind.TRANSACTION, parsed.kind)
            assertEquals(1421L, parsed.amountCents)
            assertEquals(DirectionHint.EXPENSE, parsed.directionHint)
            val ad = NotificationParser().parse(payment(pkg, "优惠券满100元减20元，快来领取！"))
            assertEquals(pkg, ParsedKind.IGNORED, ad.kind)
        }
    }
}
