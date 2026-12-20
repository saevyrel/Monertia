package com.monertia.core.notification

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * M6 自动发现纯逻辑单测：产品线索识别/归一、账户保守匹配（多相似账户不取第一个、映射复用、缺产品名不盲配）、
 * 待确认元数据编解码、跨来源合并说明。全部为合成样例。
 */
class CreditDiscoveryTest {

    // ------------------------------------------------------------ 产品线索

    @Test
    fun productHintsAreDetectedFromSyntheticTexts() {
        assertEquals("京东白条", CreditProductCatalog.detect("您已使用京东白条支付¥199.00"))
        assertEquals("京东白条", CreditProductCatalog.detect("京东 白条 支付成功 ¥20.00"))
        assertEquals("白条", CreditProductCatalog.detect("白条支付成功¥20.00"))
        assertEquals("花呗", CreditProductCatalog.detect("花呗消费提醒：您已使用花呗支付¥88.00"))
        assertEquals("美团月付", CreditProductCatalog.detect("您已使用美团月付支付¥36.00"))
        assertEquals("美团月付", CreditProductCatalog.detect("美团 月付 支付成功 ¥36.00"))
        assertEquals("抖音月付", CreditProductCatalog.detect("抖音月付支付成功¥50.00"))
        assertEquals("微信分付", CreditProductCatalog.detect("微信分付支付成功，金额¥50.00"))
        assertEquals("分付", CreditProductCatalog.detect("分付支付成功，金额¥50.00"))
        assertEquals("京东金条", CreditProductCatalog.detect("京东金条支付成功¥100.00"))
        assertEquals("信用购", CreditProductCatalog.detect("信用购支付成功¥66.00"))
        assertEquals("分期乐", CreditProductCatalog.detect("分期乐支付成功¥66.00"))
        assertEquals("先用后付", CreditProductCatalog.detect("先用后付支付成功¥66.00"))
        // 没有品牌、只说“月付”：返回泛称，不猜品牌
        assertEquals("月付", CreditProductCatalog.detect("您已使用月付支付¥36.00"))
        assertNull(CreditProductCatalog.detect("您已支付¥10.00"))
        assertNull(CreditProductCatalog.detect(""))
    }

    @Test
    fun productKeyNormalizesAliasesButKeepsGenericMonthlySeparate() {
        assertEquals("京东白条", CreditProductCatalog.productKey("京东白条"))
        assertEquals("京东白条", CreditProductCatalog.productKey("白条"))
        assertEquals("京东白条", CreditProductCatalog.productKey(" 京东 白条 "))
        assertEquals("微信分付", CreditProductCatalog.productKey("分付"))
        assertEquals("微信分付", CreditProductCatalog.productKey("微信分付"))
        assertEquals("美团月付", CreditProductCatalog.productKey("美团月付"))
        // 泛称“月付”不能归到某一个品牌
        assertEquals("月付", CreditProductCatalog.productKey("月付"))
        assertEquals("月付", CreditProductCatalog.productKey(" 月付 "))
        assertEquals("招行信用卡", CreditProductCatalog.productKey("招行信用卡"))
        assertNull(CreditProductCatalog.productKey(null))
        assertNull(CreditProductCatalog.productKey("   "))
        assertTrue(CreditProductCatalog.isKnown("白条"))
        assertFalse(CreditProductCatalog.isKnown("招行信用卡"))
    }

    // ------------------------------------------------------------ 账户匹配

    private fun accounts(vararg pairs: Pair<Long, String>): List<CreditAccountRef> =
        pairs.map { CreditAccountRef(it.first, it.second) }

    @Test
    fun uniqueMatchWorksForExactAliasAndContainment() {
        // 唯一账户“白条”，线索“京东白条”：别名命中 → 唯一
        assertEquals(
            CreditAccountMatch.Unique(1L, "唯一匹配：白条"),
            matchCreditAccount("京东白条", accounts(1L to "白条"))
        )
        // 线索“白条”，只有一个“京东白条”账户 → 唯一
        assertEquals(
            1L,
            matchCreditAccount("白条", accounts(1L to "京东白条")).uniqueAccountId
        )
        // 自定义/相似名：唯一“我的白条”账户包含别名 → 唯一
        assertEquals(3L, matchCreditAccount("白条", accounts(3L to "我的白条")).uniqueAccountId)
        // 自定义产品：账户名包含线索/线索包含账户名，且唯一
        assertEquals(4L, matchCreditAccount("招行信用卡", accounts(4L to "招行信用卡")).uniqueAccountId)
        assertEquals(5L, matchCreditAccount("招行信用卡副卡", accounts(5L to "招行信用卡")).uniqueAccountId)
    }

    @Test
    fun multipleSimilarAccountsAreAmbiguousAndNeverPickFirst() {
        val similar = accounts(10L to "京东白条", 11L to "白条")
        // 线索“京东白条”：两个账户都与线索相似 → 不取第一个，返回全部候选
        val a = matchCreditAccount("京东白条", similar)
        assertTrue(a is CreditAccountMatch.Ambiguous)
        assertEquals(listOf(10L, 11L), (a as CreditAccountMatch.Ambiguous).candidateIds)
        // 线索“白条”：同样有两个相似账户（精确“白条”+别名“京东白条”）→ 仍由用户确认一次
        val b = matchCreditAccount("白条", similar)
        assertTrue(b is CreditAccountMatch.Ambiguous)
        assertEquals(listOf(10L, 11L), (b as CreditAccountMatch.Ambiguous).candidateIds)

        // 两个自定义相似账户
        val custom = accounts(20L to "招行信用卡", 21L to "招行信用卡副卡")
        val c = matchCreditAccount("招行信用卡", custom)
        assertTrue(c is CreditAccountMatch.Ambiguous)
        assertEquals(listOf(20L, 21L), (c as CreditAccountMatch.Ambiguous).candidateIds)

        // 泛称“月付”匹配两个品牌月付 → 歧义，不猜
        val monthly = accounts(30L to "美团月付", 31L to "抖音月付")
        val d = matchCreditAccount("月付", monthly)
        assertTrue(d is CreditAccountMatch.Ambiguous)
        assertEquals(listOf(30L, 31L), (d as CreditAccountMatch.Ambiguous).candidateIds)
    }

    @Test
    fun confirmedMappingIsReusedBeforeNameMatching() {
        val similar = accounts(10L to "京东白条", 11L to "白条")
        // 用户曾确认“京东白条 → 白条(11)”：后续即使存在多个相似账户也直接复用映射
        val mapped = matchCreditAccount("京东白条", similar, mapping = mapOf("京东白条" to 11L))
        assertEquals(CreditAccountMatch.Unique(11L, "已确认映射"), mapped)
        // 同产品键的另一种写法（“白条”）也复用同一映射
        val alias = matchCreditAccount("白条", similar, mapping = mapOf("京东白条" to 11L))
        assertEquals(CreditAccountMatch.Unique(11L, "已确认映射"), alias)
        // 映射指向已不存在的账户：忽略映射，回到保守匹配
        val stale = matchCreditAccount("京东白条", similar, mapping = mapOf("京东白条" to 999L))
        assertTrue(stale is CreditAccountMatch.Ambiguous)

        // 映射按产品键独立：只映射了“京东白条”，不影响“花呗”
        val hua = matchCreditAccount("花呗", accounts(10L to "京东白条", 12L to "花呗"), mapping = mapOf("京东白条" to 10L))
        assertEquals(12L, hua.uniqueAccountId)
    }

    @Test
    fun missingProductHintNeverBlindMatchesEvenWithSingleCreditAccount() {
        val only = accounts(1L to "花呗")
        assertEquals(CreditAccountMatch.None, matchCreditAccount(null, only))
        assertEquals(CreditAccountMatch.None, matchCreditAccount("", only))
        assertEquals(CreditAccountMatch.None, matchCreditAccount("   ", only))
        // 线索与现有账户不相似：不强行归类到唯一信用账户
        assertEquals(CreditAccountMatch.None, matchCreditAccount("美团月付", only))
        assertEquals(CreditAccountMatch.None, matchCreditAccount("月付", only))
        // 没有信用账户
        assertEquals(CreditAccountMatch.None, matchCreditAccount("花呗", emptyList()))
    }

    // ------------------------------------------------------------ 元数据 / 合并说明

    @Test
    fun pendingMetaRoundTripsThroughNoteWithoutNewColumns() {
        val meta = CreditPendingMeta(
            scene = CreditPendingScene.DISCOVERY,
            product = "美团月付",
            productKey = "美团月付",
            candidateAccountIds = listOf(3L, 7L),
            sourceLabels = listOf("支付通知", "短信"),
            sourceRoles = listOf("WALLET", "BANK_SMS"),
            mergedCount = 2,
            merchant = "某商户",
            channel = "美团",
            linkedExisting = false,
            undone = false
        )
        val note = meta.encode()
        assertTrue(note.startsWith(CreditPendingMeta.PREFIX))
        val decoded = CreditPendingMeta.decode(note)
        assertEquals(meta, decoded)
        // 兼容旧 M3 待确认的“重新处理”后缀：编码体不含空格，追加说明不影响解码
        assertEquals(meta, CreditPendingMeta.decode("$note 重新处理"))
        // 非 M6CREDIT 的旧 note 不误判
        assertNull(CreditPendingMeta.decode("信用产品：花呗"))
        assertNull(CreditPendingMeta.decode("多个候选交易，需人工选择"))
        assertNull(CreditPendingMeta.decode(null))
    }

    @Test
    fun legacyNoteStillYieldsCreditProductHint() {
        assertEquals("花呗", creditProductHintFromNote("信用产品：花呗"))
        assertEquals("京东白条", creditProductHintFromNote("信用产品：京东白条 其他说明"))
        val meta = CreditPendingMeta(
            scene = CreditPendingScene.DISCOVERY, product = "美团月付", productKey = "美团月付"
        )
        assertEquals("美团月付", creditProductHintFromNote(meta.encode()))
        assertNull(creditProductHintFromNote("没有产品线索"))
    }

    @Test
    fun sourceLabelsMergeAndSummaryDescribeCrossSourceEvidence() {
        val meta = CreditPendingMeta(
            scene = CreditPendingScene.DISCOVERY, product = "美团月付",
            sourceLabels = listOf("支付通知"), sourceRoles = listOf("WALLET"), mergedCount = 1
        )
        val merged = meta.withSource("短信", "BANK_SMS")
        assertEquals(listOf("支付通知", "短信"), merged.sourceLabels)
        assertEquals(listOf("WALLET", "BANK_SMS"), merged.sourceRoles)
        assertEquals(2, merged.mergedCount)
        // 重复来源不重复计数
        val again = merged.withSource("短信", "BANK_SMS")
        assertEquals(merged, again)
        assertEquals("支付通知与短信已合并", creditSourceSummary(merged.sourceLabels))
        assertEquals("来自支付通知", creditSourceSummary(listOf("支付通知")))
        assertEquals("支付通知、短信、银行通知已合并", creditSourceSummary(listOf("支付通知", "短信", "银行通知", "短信")))
        assertEquals("待确认来源", creditSourceSummary(emptyList()))
    }

    @Test
    fun sourceRolesMapToChineseLabelsAndPendingPackageRoles() {
        assertEquals("支付通知", creditSourceLabel(TxSourceRole.WALLET.name))
        assertEquals("短信", creditSourceLabel(TxSourceRole.BANK_SMS.name))
        assertEquals("银行通知", creditSourceLabel(TxSourceRole.BANK_APP.name))
        assertEquals("运营商通知", creditSourceLabel(TxSourceRole.CARRIER_CONFIRMATION.name))
        assertEquals(TxSourceRole.BANK_SMS, creditRoleOfPackage("sms"))
        assertEquals(TxSourceRole.BANK_SMS, creditRoleOfPackage("95588"))
        assertEquals(TxSourceRole.BANK_APP, creditRoleOfPackage("com.icbc"))
        assertEquals(TxSourceRole.WALLET, creditRoleOfPackage("com.sankuai.meituan"))
        assertEquals(TxSourceRole.BANK_SMS, creditRoleOfPackage("com.android.mms", CaptureSource.SMS))
    }
}
