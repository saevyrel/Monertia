package com.monertia.app.data

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.monertia.app.data.db.MonertiaDatabase
import com.monertia.app.data.db.AccountEntity
import com.monertia.app.data.db.BalanceSnapshotEntity
import com.monertia.app.service.buildSmsCaptured
import com.monertia.core.credit.CreditRepaymentRule
import com.monertia.core.model.AccountKind
import com.monertia.core.model.CreditProductType
import com.monertia.core.model.SnapshotReason
import com.monertia.core.model.TxType
import com.monertia.core.notification.CaptureSource
import com.monertia.core.notification.CapturedNotification
import com.monertia.core.notification.CreditPendingMeta
import com.monertia.core.notification.CreditPendingScene
import com.monertia.core.notification.NotificationRecordStatus
import com.monertia.core.notification.ParsedKind
import com.monertia.core.notification.PendingClassification
import com.monertia.core.notification.PendingKind
import com.monertia.core.notification.PendingStatus
import com.monertia.core.notification.TxSourceRole
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.ZoneId

/**
 * M6 自动发现端到端（Robolectric + Room）：
 * - 首次发现「美团月付 ¥36.00」支付通知 → 自动发现待确认（不自动创建产品、不入账、不推断历史欠款）；
 * - 同一笔的短信到达 → 合并到同一待确认（不同来源 role、金额/产品/时间窗证据充分才合并），重复广播不重复；
 * - 用户确认一次：创建产品 + 保存次月还款日规则 + 只记一笔消费 + 持久化产品映射；
 *   重复点击幂等；后续同产品（含别名“白条/京东白条”）直接复用映射/产品，不再询问、不重复创建；
 * - 多个相似账户（“白条”与“京东白条”同时存在）不自动取第一个：进待确认带候选，确认选中的目标后复用映射；
 * - 还款成功保留产品线索并记到目标产品；缺少产品名/多个相似账户时进还款待确认，不盲配；还款提醒/营销不入账；
 * - 「月付」通用消费只记该笔，不推断历史欠款；
 * - 通知+短信+手动补录跨来源去重；信用退款不误记消费/收入；撤销确认可退款回退并保留审计。
 *
 * 全部为合成通知/短信文本（非真实用户原文），使用合成账本。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class M6AutoDiscoveryTest {

    private lateinit var db: MonertiaDatabase
    private lateinit var repo: MonertiaRepository
    private val zone = ZoneId.of("Asia/Shanghai")
    private var base: Long = 0L
    private var t0: Long = 0L
    private var wechatId: Long = 0L
    private var bankId: Long = 0L

    @Before
    fun setUp() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, MonertiaDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        repo = MonertiaRepository(db, zone)
        // 时间全部落在过去几分钟内，保证“计入今天”且不与初始快照同毫秒。
        base = System.currentTimeMillis() - 10 * 60_000L
        t0 = base + 2 * 60_000L
        // 用 M6 跳过初始化（只建现金账户、不建 legacy 花呗/白条/美团月付），
        // 再按需插入带初始快照的现金账户；信用产品由各用例显式创建。
        // 注意：旧 onboard() 会无条件创建 3 个 legacy 信用账户，不适合作为“首次发现”测试的起点。
        repo.m6SkipOnboarding(base)
        val cashSeeds = listOf(
            MonertiaRepository.CASH_WECHAT to 100_000L,
            MonertiaRepository.CASH_ALIPAY to 50_000L,
            MonertiaRepository.CASH_BANK to 500_000L,
            MonertiaRepository.CASH_CASH to 10_000L
        )
        for ((name, cents) in cashSeeds) {
            val id = db.accountDao().insert(
                AccountEntity(name = name, kind = AccountKind.CASH.name, createdAt = base)
            )
            db.snapshotDao().insert(
                BalanceSnapshotEntity(
                    accountId = id, asOf = base, balanceCents = cents,
                    reason = SnapshotReason.INITIAL.name, note = "合成测试初始资金", createdAt = base
                )
            )
        }
        repo.refresh()
        wechatId = repo.dashboard.value.accounts.first { it.name == MonertiaRepository.CASH_WECHAT }.id
        bankId = repo.dashboard.value.accounts.first { it.name == MonertiaRepository.CASH_BANK }.id
    }

    @After
    fun tearDown() {
        db.close()
    }

    // ------------------------------------------------------------ 辅助

    private fun n(
        pkg: String,
        key: String,
        title: String,
        text: String,
        postTime: Long,
        source: CaptureSource = CaptureSource.NOTIFICATION
    ): CapturedNotification = CapturedNotification(
        packageName = pkg,
        notificationKey = key,
        postTime = postTime,
        receivedAt = postTime + 20,
        title = title,
        text = text,
        source = source
    )

    private fun sms(sender: String, text: String, postTime: Long): CapturedNotification = CapturedNotification(
        packageName = "sms",
        notificationKey = "sms:$sender:$postTime",
        postTime = postTime,
        receivedAt = postTime + 20,
        title = "银行/运营商短信 $sender",
        text = text,
        source = CaptureSource.SMS
    )

    private suspend fun creditAccounts(): List<com.monertia.core.model.Account> =
        repo.dashboard.value.accounts.filter { it.kind == AccountKind.CREDIT && !it.archived }

    private suspend fun debt(accountId: Long): Long =
        repo.dashboard.value.credit!!.products.first { it.accountId == accountId }.debtCents

    private suspend fun product(accountId: Long) =
        repo.dashboard.value.credit!!.products.first { it.accountId == accountId }

    private fun balance(accountName: String): Long =
        repo.dashboard.value.accountViews.first { it.name == accountName }.balanceCents

    private suspend fun productMap(productKey: String): Long? =
        db.appMetaDao().get(MonertiaRepository.META_PRODUCT_MAP_PREFIX + productKey)?.toLongOrNull()

    private suspend fun newCreditProduct(name: String, type: CreditProductType, debtCents: Long = 0L): Long =
        repo.addCreditProduct(name = name, productType = type, debtCents = debtCents, now = base)

    // ============================================================ 1. 首次发现 → 短信合并 → 确认一次 → 复用

    @Test
    fun firstDiscoveryMergesNotificationAndSmsThenConfirmsOnceAndReusesMapping() = runBlocking {
        val wallet = n(
            "com.sankuai.meituan", "mt-pay-1", "美团", "您已使用美团月付支付¥36.00", t0
        )
        val o1 = repo.recordCapturedNotification(wallet)
        assertEquals("discovery_pending", o1.kind)
        assertNull(o1.txId)
        val pendingId = o1.pendingId!!
        val p1 = repo.dashboard.value.pending.single { it.id == pendingId }
        assertEquals(PendingKind.CREDIT_PRODUCT_DISCOVERY, p1.kind)
        assertEquals(3600L, p1.amountCents)
        val m1 = CreditPendingMeta.decode(p1.note)!!
        assertEquals(CreditPendingScene.DISCOVERY, m1.scene)
        assertEquals("美团月付", m1.product)
        assertEquals(listOf("支付通知"), m1.sourceLabels)
        assertEquals(listOf(TxSourceRole.WALLET.name), m1.sourceRoles)
        assertTrue("尚无已有产品时不应有候选", m1.candidateAccountIds.isEmpty())
        // 发现阶段：不创建产品、不入账、不推断历史欠款
        assertTrue(creditAccounts().isEmpty())
        assertTrue(db.creditProfileDao().getAll().isEmpty())
        assertTrue(db.transactionDao().getAll().isEmpty())

        // 同一笔的短信（BANK_SMS）到达：跨来源证据充分 → 合并进同一待确认，不新建第二笔
        val smsCapture = CapturedNotification(
            packageName = "sms",
            notificationKey = "sms:美团:$t0",
            postTime = t0 + 20_000L,
            receivedAt = t0 + 20_020L,
            title = "银行/运营商短信 美团",
            text = "【美团】您已使用美团月付支付36.00元",
            source = CaptureSource.SMS
        )
        val o2 = repo.recordCapturedNotification(smsCapture)
        assertEquals("credit_merged", o2.kind)
        assertEquals(pendingId, o2.pendingId)
        assertEquals(1, repo.dashboard.value.pending.size)
        val p2 = repo.dashboard.value.pending.single { it.id == pendingId }
        val m2 = CreditPendingMeta.decode(p2.note)!!
        assertEquals(listOf("支付通知", "短信"), m2.sourceLabels)
        assertEquals(listOf(TxSourceRole.WALLET.name, TxSourceRole.BANK_SMS.name), m2.sourceRoles)
        assertEquals(2, m2.mergedCount)
        assertEquals(2, p2.evidenceCount)
        assertTrue(db.transactionDao().getAll().isEmpty())

        // 同一短信重复广播（同 key/postTime/正文，仅 receivedAt 不同）→ duplicate，不重复补证据
        val oDup = repo.recordCapturedNotification(smsCapture.copy(receivedAt = smsCapture.receivedAt + 5_000L))
        assertEquals("duplicate", oDup.kind)
        assertEquals(2, repo.dashboard.value.pending.single { it.id == pendingId }.evidenceCount)

        // 用户确认一次：添加美团月付并记账（默认 8 日）
        val now = System.currentTimeMillis()
        val res = repo.confirmCreditDiscovery(pendingId, CreditDiscoveryConfirmRequest(repaymentDay = 8, now = now))
        assertEquals("美团月付", res.productName)
        assertTrue(res.createdProduct)
        assertFalse(res.linkedExisting)
        val acct = creditAccounts().single()
        assertEquals("美团月付", acct.name)
        assertEquals(acct.id, res.accountId)

        val txs = db.transactionDao().getAll()
        assertEquals("只记确认的这一笔消费", 1, txs.size)
        val tx = txs.single()
        assertEquals(TxType.EXPENSE_CREDIT.name, tx.type)
        assertEquals(3600L, tx.amountCents)
        assertEquals(t0, tx.occurredAt)
        assertEquals(acct.id, tx.fundingAccountId)
        assertEquals(3600L, debt(acct.id))

        val prod = product(acct.id)
        assertEquals(CreditProductType.MEITUAN, prod.profile?.productType)
        assertEquals(CreditRepaymentRule.NATURAL_MONTH.key, prod.profile?.repaymentRule)
        assertEquals(8, prod.profile?.repaymentDay)
        assertNull("不推断历史本期应还", prod.profile?.currentDueCents)
        assertTrue("不推断历史账单", db.creditBillDao().getAll().none { it.creditAccountId == acct.id })
        assertEquals(3600L, prod.unbilledCents)

        // 确认一次后持久化产品映射
        assertEquals(acct.id, productMap("美团月付"))

        // 通知与短信都关联到该交易（主通知 LINKED，短信 EVIDENCE_ONLY）；交易有两条来源 role
        val recs = db.notificationDao().getAll()
        assertEquals(2, recs.size)
        assertTrue(recs.all { it.linkedTxId == res.txId })
        assertEquals(NotificationRecordStatus.LINKED.name, recs.first { it.notificationKey == "mt-pay-1" }.status)
        assertEquals(NotificationRecordStatus.EVIDENCE_ONLY.name, recs.first { it.notificationKey == "sms:美团:$t0" }.status)
        assertEquals(
            setOf(TxSourceRole.WALLET.name, TxSourceRole.BANK_SMS.name),
            db.txSourceDao().getForTx(res.txId).map { it.role }.toSet()
        )

        // 待确认状态：CONFIRMED + resolvedTxId/relatedTxId（已关联提示/去账本用）
        val pe = db.pendingDao().getById(pendingId)!!
        assertEquals(PendingStatus.CONFIRMED.name, pe.status)
        assertEquals(res.txId, pe.resolvedTxId)
        assertEquals(res.txId, pe.relatedTxId)
        assertFalse(CreditPendingMeta.decode(pe.note)!!.undone)

        // 重复点击/重复确认幂等：同一 txId、不新建消费、不新建产品、不改规则
        val res2 = repo.confirmCreditDiscovery(pendingId, CreditDiscoveryConfirmRequest(repaymentDay = 9, now = now + 1_000L))
        assertEquals(res.txId, res2.txId)
        assertEquals(1, db.transactionDao().getAll().size)
        assertEquals(1, creditAccounts().size)
        assertEquals(3600L, debt(acct.id))
        assertEquals(8, product(acct.id).profile?.repaymentDay)

        // 后续同一产品的通知：映射复用，自动记到已有关联产品，不再询问、不重复创建产品
        val later = n("com.sankuai.meituan", "mt-pay-2", "美团", "您已使用美团月付支付¥20.00", t0 + 120_000L)
        val o3 = repo.recordCapturedNotification(later)
        assertEquals("created", o3.kind)
        assertEquals(2, db.transactionDao().getAll().size)
        assertEquals(1, creditAccounts().size)
        assertEquals(5600L, debt(acct.id))
        assertTrue(repo.dashboard.value.pending.isEmpty())
    }

    // ============================================================ 2. 多个相似账户不取第一个 + 确认后复用

    @Test
    fun similarAccountsAreNotAutoPickedAndConfirmedChoiceIsReused() = runBlocking {
        // 先建“白条”，再建“京东白条”：两个相似账户，若取第一个会错选“白条”。
        val bt = newCreditProduct("白条", CreditProductType.BAITIAO)
        val jd = newCreditProduct("京东白条", CreditProductType.BAITIAO)
        val wallet = n(
            "com.jingdong.app.mall", "jd-pay-1", "京东",
            "您已使用京东白条支付¥199.00", t0
        )
        val o1 = repo.recordCapturedNotification(wallet)
        assertEquals("discovery_pending", o1.kind)
        val pendingId = o1.pendingId!!
        val p = repo.dashboard.value.pending.single { it.id == pendingId }
        val meta = CreditPendingMeta.decode(p.note)!!
        assertEquals("京东白条", meta.product)
        assertEquals("候选应列出全部相似账户", listOf(bt, jd), meta.candidateAccountIds)
        assertNull("多个候选时不得预选/建议第一个", p.suggestedAccountId)
        assertTrue("多相似账户不得自动入账", db.transactionDao().getAll().isEmpty())
        assertEquals(0L, debt(bt))
        assertEquals(0L, debt(jd))

        // 用户确认关联到“京东白条”（第二个账户）→ 只记到该账户
        val res = repo.confirmCreditDiscovery(
            pendingId,
            CreditDiscoveryConfirmRequest(repaymentDay = 10, linkAccountId = jd, now = System.currentTimeMillis())
        )
        assertFalse(res.createdProduct)
        assertEquals(jd, res.accountId)
        val tx1 = db.transactionDao().getAll().single()
        assertEquals(TxType.EXPENSE_CREDIT.name, tx1.type)
        assertEquals(19900L, tx1.amountCents)
        assertEquals(jd, tx1.fundingAccountId)
        assertEquals(19900L, debt(jd))
        assertEquals("未被选中的相似账户不应被记账", 0L, debt(bt))
        assertEquals(2, creditAccounts().size)
        assertEquals(jd, productMap("京东白条"))

        // 后续“白条”通知（产品键仍是京东白条）→ 复用已确认映射，记到京东白条；不再询问、不建新账户
        val later = n("com.jingdong.app.mall", "jd-pay-2", "京东", "您已使用白条支付¥50.00", t0 + 120_000L)
        val o2 = repo.recordCapturedNotification(later)
        assertEquals("created", o2.kind)
        assertEquals(24900L, debt(jd))
        assertEquals(0L, debt(bt))
        assertEquals(2, creditAccounts().size)
        assertEquals(2, db.transactionDao().getAll().size)
        assertTrue(repo.dashboard.value.pending.isEmpty())
    }

    // ============================================================ 3. 还款成功/提醒/营销 + 跨来源合并

    @Test
    fun repaymentSuccessUsesProductClueAndRemindersOrMarketingAreNotPosted() = runBlocking {
        val hua = newCreditProduct("花呗", CreditProductType.HUABEI, debtCents = 10_000L)

        // 1) 还款提醒（不是交易，不是营销，不是还款成功）→ ignored，不入账、不待确认
        val reminder = sms("工商银行", "【工商银行】您本期账单应还1,000.00元，将于12月20日自动扣款，请保持余额充足。", t0)
        val oRem = repo.recordCapturedNotification(reminder)
        assertEquals("ignored", oRem.kind)
        assertTrue(db.transactionDao().getAll().isEmpty())
        assertTrue(repo.dashboard.value.pending.isEmpty())
        val remRec = db.notificationDao().getAll().single { it.notificationKey == "sms:工商银行:$t0" }
        assertEquals(ParsedKind.REPAYMENT_REMINDER.name, remRec.parseKind)
        assertEquals(NotificationRecordStatus.IGNORED.name, remRec.status)

        // 2) 营销（含还款/最高可借/免息券字样）→ ignored，绝不记成收入/支出/还款
        val marketing = sms("支付宝", "【支付宝】花呗还款立减5元，最高可借¥200000，快来领取优惠券！", t0 + 5_000L)
        val oMkt = repo.recordCapturedNotification(marketing)
        assertEquals("ignored", oMkt.kind)
        assertTrue(db.transactionDao().getAll().isEmpty())
        assertTrue(repo.dashboard.value.pending.isEmpty())

        // 3) 还款成功 + 产品线索（花呗）→ 记到目标产品，不当作消费
        val repay = sms("工商银行", "【工商银行】您的花呗还款成功，金额36.00元。", t0 + 10_000L)
        val oRepay = repo.recordCapturedNotification(repay)
        assertEquals("created", oRepay.kind)
        val repayTxId = oRepay.txId!!
        val tx1 = db.transactionDao().getById(repayTxId)!!
        assertEquals(TxType.REPAYMENT.name, tx1.type)
        assertEquals(3600L, tx1.amountCents)
        val postings1 = db.transactionDao().postingsFor(repayTxId)
        assertTrue(postings1.any { it.role == "CASH_LEG" && it.accountId == bankId })
        assertTrue(postings1.any { it.role == "CREDIT_LEG" && it.accountId == hua })
        assertEquals(6400L, debt(hua))
        assertEquals(500_000L - 3600L, balance(MonertiaRepository.CASH_BANK))

        // 4) 还款成功但缺产品名（信用卡）→ 还款待确认，带候选信用账户；不盲配、不入账
        val generic = sms("工商银行", "【工商银行】您的信用卡还款成功，金额10.00元。", t0 + 20_000L)
        val oGeneric = repo.recordCapturedNotification(generic)
        assertEquals("pending", oGeneric.kind)
        val gp = repo.dashboard.value.pending.single { it.kind == PendingKind.CREDIT_REPAYMENT_PENDING }
        assertEquals(1000L, gp.amountCents)
        assertNull("多个/缺线索时不预选目标", gp.suggestedAccountId)
        val gm = CreditPendingMeta.decode(gp.note)!!
        assertEquals(CreditPendingScene.REPAYMENT, gm.scene)
        assertNull(gm.product)
        assertEquals(listOf(hua), gm.candidateAccountIds)
        assertEquals(1, db.transactionDao().getAll().size)
        assertEquals(6400L, debt(hua))

        // 5) 同一笔还款的钱包通知（花呗线索）到达 → 合并进原待确认并补产品线索/候选（跨来源，不新建第二笔）
        val walletRepay = n("com.eg.android.AlipayGphone", "ali-repay-1", "支付宝", "花呗还款成功，金额¥10.00元", t0 + 30_000L)
        val oWallet = repo.recordCapturedNotification(walletRepay)
        assertEquals("credit_merged", oWallet.kind)
        assertEquals(gp.id, oWallet.pendingId)
        assertEquals(1, repo.dashboard.value.pending.size)
        val merged = repo.dashboard.value.pending.single { it.id == gp.id }
        val mm = CreditPendingMeta.decode(merged.note)!!
        assertEquals("花呗", mm.product)
        assertEquals(listOf("短信", "支付通知"), mm.sourceLabels)
        assertEquals(listOf(hua), mm.candidateAccountIds)
        assertEquals(hua, merged.suggestedAccountId)
        assertEquals(2, merged.evidenceCount)
        // 合并进原待确认不产生新交易：仍只有第 3 步自动入账的那一笔还款。
        assertEquals(1, db.transactionDao().getAll().size)

        // 6) 用户确认目标信用账户（花呗）→ 生成一笔还款；映射持久化；后续同产品还款自动入账
        val confirmedTx = repo.confirmPending(
            gp.id,
            PendingConfirmRequest(
                classification = PendingClassification.REPAYMENT,
                cashAccountId = bankId,
                creditAccountId = hua
            )
        )
        val tx2 = db.transactionDao().getById(confirmedTx)!!
        assertEquals(TxType.REPAYMENT.name, tx2.type)
        assertEquals(1000L, tx2.amountCents)
        assertEquals(5400L, debt(hua))
        assertEquals(500_000L - 3600L - 1000L, balance(MonertiaRepository.CASH_BANK))
        assertTrue(repo.dashboard.value.pending.isEmpty())
        assertEquals(hua, productMap("花呗"))
    }

    // ============================================================ 4. 多个相似账户的还款不取第一个

    @Test
    fun repaymentWithSimilarAccountsBecomesPendingWithCandidatesAndNeverPicksFirst() = runBlocking {
        val bt = newCreditProduct("白条", CreditProductType.BAITIAO, debtCents = 10_000L)
        val jd = newCreditProduct("京东白条", CreditProductType.BAITIAO, debtCents = 10_000L)
        val smsRepay = sms("工商银行", "【工商银行】您的京东白条还款成功，金额50.00元。", t0)
        val o = repo.recordCapturedNotification(smsRepay)
        assertEquals("pending", o.kind)
        val pendingId = o.pendingId!!
        val p = repo.dashboard.value.pending.single { it.id == pendingId }
        assertEquals(PendingKind.CREDIT_REPAYMENT_PENDING, p.kind)
        val meta = CreditPendingMeta.decode(p.note)!!
        assertEquals("京东白条", meta.product)
        assertEquals(listOf(bt, jd), meta.candidateAccountIds)
        assertNull(p.suggestedAccountId)
        assertTrue("多相似账户不得自动选第一个入账", db.transactionDao().getAll().isEmpty())
        assertEquals(10_000L, debt(bt))
        assertEquals(10_000L, debt(jd))

        // 用户明确选择第二个（京东白条）
        repo.confirmPending(
            pendingId,
            PendingConfirmRequest(
                classification = PendingClassification.REPAYMENT,
                cashAccountId = bankId,
                creditAccountId = jd,
                amountCents = 5000L
            )
        )
        assertEquals(10_000L, debt(bt))
        assertEquals(5000L, debt(jd))
        assertEquals(jd, productMap("京东白条"))

        // 后续“白条”还款 → 复用映射记到京东白条，不再询问
        val next = sms("工商银行", "【工商银行】您的白条还款成功，金额50.00元。", t0 + 120_000L)
        val o2 = repo.recordCapturedNotification(next)
        assertEquals("created", o2.kind)
        assertEquals(10_000L, debt(bt))
        assertEquals(0L, debt(jd))
        assertEquals(2, db.transactionDao().getAll().size)
    }

    // ============================================================ 5. 「月付」消费不推断历史欠款

    @Test
    fun genericMonthlyConsumptionRecordsOnlyThatExpenseWithoutInferringHistory() = runBlocking {
        val mt = newCreditProduct("美团月付", CreditProductType.MEITUAN, debtCents = 10_000L)
        // 标题不含“美团”，正文只说“月付”：泛称线索匹配到唯一已有“美团月付”账户
        val cap = n("com.sankuai.meituan", "mt-generic-1", "支付通知", "您已使用月付支付¥36.00", t0)
        val o = repo.recordCapturedNotification(cap)
        assertEquals("created", o.kind)
        val txs = db.transactionDao().getAll()
        assertEquals("只记该笔消费，不生成历史记录", 1, txs.size)
        assertEquals(TxType.EXPENSE_CREDIT.name, txs.single().type)
        assertEquals(3600L, txs.single().amountCents)
        assertEquals(mt, txs.single().fundingAccountId)
        // 欠款 = 期初已知 10,000 + 本次 3,600；不把“月付”当全部历史余额来覆盖/推断
        assertEquals(13_600L, debt(mt))
        val prod = product(mt)
        assertEquals(3600L, prod.unbilledCents)
        assertNull(prod.profile?.currentDueCents)
        assertTrue(db.creditBillDao().getAll().none { it.creditAccountId == mt })
    }

    @Test
    fun genericMonthlyFirstDiscoveryCreatesOnlyConfirmedProductAndSingleExpense() = runBlocking {
        val cap = n("com.sankuai.meituan", "mt-generic-2", "支付通知", "您已使用月付支付¥36.00", t0)
        val o = repo.recordCapturedNotification(cap)
        assertEquals("discovery_pending", o.kind)
        val pendingId = o.pendingId!!
        val p = repo.dashboard.value.pending.single { it.id == pendingId }
        assertEquals("月付", CreditPendingMeta.decode(p.note)!!.product)
        assertTrue(CreditPendingMeta.decode(p.note)!!.candidateAccountIds.isEmpty())
        val res = repo.confirmCreditDiscovery(pendingId, CreditDiscoveryConfirmRequest(repaymentDay = 8, now = System.currentTimeMillis()))
        assertEquals("月付", res.productName)
        assertTrue(res.createdProduct)
        val acct = creditAccounts().single()
        assertEquals("月付", acct.name)
        assertEquals(CreditProductType.CUSTOM, product(acct.id).profile?.productType)
        assertEquals(CreditRepaymentRule.NATURAL_MONTH.key, product(acct.id).profile?.repaymentRule)
        assertEquals(8, product(acct.id).profile?.repaymentDay)
        assertNull(product(acct.id).profile?.currentDueCents)
        assertEquals("只记这一笔；不推断历史欠款", 3600L, debt(acct.id))
        assertEquals(1, db.transactionDao().getAll().size)
        assertTrue(db.creditBillDao().getAll().none { it.creditAccountId == acct.id })
    }

    // ============================================================ 6. 手动补录 + 通知跨来源去重

    @Test
    fun manualEntriesAreNotDoubleBookedWhenNotificationArrives() = runBlocking {
        val hua = newCreditProduct("花呗", CreditProductType.HUABEI, debtCents = 0L)
        val manualAt = t0 - 60_000L
        val manualCreditTx = repo.recordCreditExpense(
            creditAccountId = hua, amountCents = 3600L, occurredAt = manualAt,
            merchant = "某商户", channel = "支付宝", now = System.currentTimeMillis()
        )
        assertEquals(3600L, debt(hua))

        // 通知金额/方向/商户与 1 分钟内手动补录兼容 → 只关联为佐证，不重复记消费
        val invoice = n("com.eg.android.AlipayGphone", "ali-manual-1", "支付宝", "花呗消费提醒：您已使用花呗支付¥36.00，商户：某商户", t0)
        val oc = repo.recordCapturedNotification(invoice)
        assertEquals("linked", oc.kind)
        assertEquals(manualCreditTx, oc.txId)
        assertEquals(1, db.transactionDao().getAll().count { it.type == TxType.EXPENSE_CREDIT.name })
        assertEquals(3600L, debt(hua))
        val creditRec = db.notificationDao().getAll().single { it.notificationKey == "ali-manual-1" }
        assertEquals(NotificationRecordStatus.EVIDENCE_ONLY.name, creditRec.status)
        assertEquals(manualCreditTx, creditRec.linkedTxId)

        // 现金手动补录 + 微信支付通知：同样不重复记一笔
        val manualCashTx = repo.addManualExpense(
            amountCents = 1000L, cashAccountId = wechatId, occurredAt = manualAt, merchant = "瑞幸咖啡"
        )
        val wx = n("com.tencent.mm", "wx-manual-1", "微信支付", "微信支付凭证：您已支付¥10.00，收款方:瑞幸咖啡", t0)
        val ow = repo.recordCapturedNotification(wx)
        assertEquals("linked", ow.kind)
        assertEquals(manualCashTx, ow.txId)
        assertEquals(1, db.transactionDao().getAll().count { it.type == TxType.EXPENSE_CASH.name })
        assertEquals(100_000L - 1000L, balance(MonertiaRepository.CASH_WECHAT))
    }

    // ============================================================ 7. 信用退款：不退成消费/收入，冲减欠款

    @Test
    fun creditRefundSuccessReducesDebtAndIsNotRecordedAsExpenseOrIncome() = runBlocking {
        val hua = newCreditProduct("花呗", CreditProductType.HUABEI, debtCents = 0L)
        val pay = n("com.eg.android.AlipayGphone", "ali-hb-pay-1", "支付宝", "花呗消费提醒：您已使用花呗支付¥88.00", t0)
        val oPay = repo.recordCapturedNotification(pay)
        assertEquals("created", oPay.kind)
        assertEquals(8800L, debt(hua))
        val payTxId = oPay.txId!!

        // 同一笔的花呗退款短信：作为 REFUND_CREDIT 冲减欠款与未出账，不是收入、不是新消费
        val refundSms = sms("支付宝", "【支付宝】您的花呗退款成功，退款金额¥88.00元已原路退回。", t0 + 120_000L)
        val oRefund = repo.recordCapturedNotification(refundSms)
        assertEquals("created", oRefund.kind)
        val refundTxId = oRefund.txId!!
        val txs = db.transactionDao().getAll()
        assertEquals(2, txs.size)
        assertEquals(1, txs.count { it.type == TxType.EXPENSE_CREDIT.name })
        assertEquals(1, txs.count { it.type == TxType.REFUND_CREDIT.name })
        val refundTx = db.transactionDao().getById(refundTxId)!!
        assertEquals(8800L, refundTx.amountCents)
        assertEquals(payTxId, refundTx.refundOfTxId)
        assertEquals("退款后欠款回到 0", 0L, debt(hua))
        val prod = product(hua)
        assertEquals(0L, prod.unbilledCents)
        assertEquals(0L, prod.deltaCents)
        assertTrue(repo.dashboard.value.pending.isEmpty())
        assertEquals(refundTxId, db.notificationDao().getAll().single { it.notificationKey == "sms:支付宝:${t0 + 120_000L}" }.linkedTxId)
    }

    // ============================================================ 8. 通知先发现、用户后手动补录：确认时不重复记

    @Test
    fun discoveryConfirmLinksExistingManualRecordInsteadOfDoublePosting() = runBlocking {
        val wallet = n("com.sankuai.meituan", "mt-manual-link-1", "美团", "您已使用美团月付支付¥36.00", t0)
        val o1 = repo.recordCapturedNotification(wallet)
        assertEquals("discovery_pending", o1.kind)
        val pendingId = o1.pendingId!!

        // 通知之后用户自己添加产品并手动记了同一笔：
        val acct = repo.addCreditProduct("美团月付", CreditProductType.MEITUAN, debtCents = 0L, now = base)
        val manualTx = repo.recordCreditExpense(
            creditAccountId = acct, amountCents = 3600L, occurredAt = t0, merchant = null,
            now = System.currentTimeMillis()
        )

        // 此时再确认自动发现：应关联到已有手动记录（不新建第二笔消费），并写入映射/关闭待确认
        val res = repo.confirmCreditDiscovery(pendingId, CreditDiscoveryConfirmRequest(repaymentDay = 8, now = System.currentTimeMillis()))
        assertTrue("应识别已有手动补录并只关联", res.linkedExisting)
        assertEquals(manualTx, res.txId)
        assertFalse(res.createdProduct)
        val txs = db.transactionDao().getAll()
        assertEquals(1, txs.size)
        assertEquals(manualTx, txs.single().id)
        assertEquals(1, creditAccounts().size)
        assertEquals(3600L, debt(acct))
        assertEquals(acct, productMap("美团月付"))
        val pe = db.pendingDao().getById(pendingId)!!
        assertEquals(PendingStatus.CONFIRMED.name, pe.status)
        assertEquals(manualTx, pe.resolvedTxId)
        assertTrue(repo.dashboard.value.pending.isEmpty())
    }

    // ============================================================ 9. 撤销确认：全额退款回退、幂等、可重新处理

    @Test
    fun undoDiscoveryConfirmationRefundsExpenseKeepsAuditAndCanBeReconfirmed() = runBlocking {
        val wallet = n("com.sankuai.meituan", "mt-undo-1", "美团", "您已使用美团月付支付¥36.00", t0)
        val o1 = repo.recordCapturedNotification(wallet)
        val pendingId = o1.pendingId!!
        val res = repo.confirmCreditDiscovery(pendingId, CreditDiscoveryConfirmRequest(repaymentDay = 8, now = System.currentTimeMillis()))
        val acct = res.accountId
        assertEquals(3600L, debt(acct))
        assertEquals(1, db.transactionDao().getAll().size)

        val undo = repo.undoCreditDiscovery(pendingId)
        assertTrue(undo.refunded)
        assertFalse(undo.reopened)
        assertEquals("撤销后欠款回退", 0L, debt(acct))
        val txs = db.transactionDao().getAll()
        assertEquals(2, txs.size)
        assertEquals(1, txs.count { it.type == TxType.EXPENSE_CREDIT.name })
        assertEquals(1, txs.count { it.type == TxType.REFUND_CREDIT.name })
        assertEquals(res.txId, txs.first { it.type == TxType.REFUND_CREDIT.name }.refundOfTxId)
        val pe = db.pendingDao().getById(pendingId)!!
        assertEquals(PendingStatus.DISMISSED.name, pe.status)
        val meta = CreditPendingMeta.decode(pe.note)!!
        assertTrue(meta.undone)
        // 保留审计与交易，不物理删除
        assertTrue(db.auditDao().forEntity("pending", pendingId).any { it.detail.contains("undo credit discovery") })

        // 再次撤销：幂等，不再重复退款
        val undo2 = repo.undoCreditDiscovery(pendingId)
        assertFalse(undo2.refunded)
        assertEquals(2, db.transactionDao().getAll().size)

        // 重新处理 → 再确认：生成新的一笔消费（旧消费/退款保留审计），欠款重新为 3600
        repo.reopenPending(pendingId)
        assertEquals(PendingStatus.READY_TO_CONFIRM.name, db.pendingDao().getById(pendingId)!!.status)
        val res2 = repo.confirmCreditDiscovery(pendingId, CreditDiscoveryConfirmRequest(repaymentDay = 8, now = System.currentTimeMillis() + 1_000L))
        assertEquals(acct, res2.accountId)
        assertEquals(3600L, debt(acct))
        assertEquals(3, db.transactionDao().getAll().size)
        val pe2 = db.pendingDao().getById(pendingId)!!
        assertEquals(PendingStatus.CONFIRMED.name, pe2.status)
        assertFalse(CreditPendingMeta.decode(pe2.note)!!.undone)
    }

    // ============================================================ 10. 短信广播身份：同一短信重发不重复，不同时间独立

    @Test
    fun sameSmsBroadcastIsDuplicateWhileDifferentSmsTimestampIsIndependent() = runBlocking {
        val body = "【美团】您已使用美团月付支付¥36.00元"
        val first = buildSmsCaptured("美团", body, messageTimestampMillis = t0, now = t0 + 20L)
        val o1 = repo.recordCapturedNotification(first)
        assertEquals("discovery_pending", o1.kind)

        // 同一短信被系统再次广播（同短信时间戳，receivedAt 不同）→ 同一 deliveryKey → duplicate
        val rebroadcast = buildSmsCaptured("美团", body, messageTimestampMillis = t0, now = t0 + 900L)
        assertEquals(first.notificationKey, rebroadcast.notificationKey)
        assertEquals(first.postTime, rebroadcast.postTime)
        val oDup = repo.recordCapturedNotification(rebroadcast)
        assertEquals("duplicate", oDup.kind)
        assertEquals(1, db.notificationDao().getAll().size)
        assertEquals(1, repo.dashboard.value.pending.size)

        // 另一条短信（不同时间戳）→ 不同 key/postTime：同渠道不同 key 不自动合并（保留“可能是第二笔真实消费”的旧规则）
        val another = buildSmsCaptured("美团", body, messageTimestampMillis = t0 + 1_000L, now = t0 + 1_020L)
        val oAnother = repo.recordCapturedNotification(another)
        assertEquals("discovery_pending", oAnother.kind)
        assertEquals(2, repo.dashboard.value.pending.size)
        assertEquals(2, db.notificationDao().getAll().size)
    }
}
