package com.monertia.app.data

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.monertia.app.data.backup.BackupManager
import com.monertia.app.data.db.EmergencyFundEntity
import com.monertia.app.data.db.FixedCostEntity
import com.monertia.app.data.db.MonertiaDatabase
import com.monertia.core.model.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.time.Instant
import java.time.ZoneId
import kotlin.random.Random

/**
 * M8.14 独立参考模型差分测试 + 严格异常分类的真实 Room 状态机模糊测试：
 *
 * 严格区分三层数据规模：
 * - Python 独立参考模型自身模拟：15,000 账本 / 1,500,000 次操作 / 10 年期（见 tools/reliability/reference_ledger.py）；
 * - Python-Kotlin 真实生产代码差分回放：30 条独立轨迹 / 1,883 个有状态步骤（含文件型 SQLite 定期关库重开，逐分一致）；
 * - Kotlin Room 真实状态机模糊测试：零异常掩盖——合法操作必须成功，非法操作必须抛出预期 IllegalArgumentException
 *   且前后全库指纹完全一致（零部分写入），任何意外异常立即失败并输出种子与最小复现序列。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class M813DifferentialAndFuzzTest {
    private lateinit var context: Context
    private val zone = ZoneId.of("Asia/Shanghai")
    private val rooms = mutableListOf<MonertiaDatabase>()
    private val dbNames = mutableListOf<String>()

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
    }

    @After
    fun tearDown() {
        rooms.forEach { runCatching { it.close() } }
        rooms.clear()
        dbNames.forEach { name ->
            val f = context.getDatabasePath(name)
            listOf("", "-wal", "-shm", "-journal", ".pre-restore", ".restore-new").forEach { suf ->
                runCatching { File(f.path + suf).delete() }
            }
        }
        dbNames.clear()
    }

    private fun openFileDb(name: String): MonertiaDatabase {
        context.getDatabasePath(name).parentFile?.mkdirs()
        return Room.databaseBuilder(context, MonertiaDatabase::class.java, name)
            .allowMainThreadQueries().build().also { rooms += it }
    }

    private fun openMemDb(): MonertiaDatabase =
        Room.inMemoryDatabaseBuilder(context, MonertiaDatabase::class.java)
            .allowMainThreadQueries().build().also { rooms += it }

    private fun loadOracleJson(): JSONObject {
        val stream = javaClass.classLoader!!.getResourceAsStream("m813_oracle_traces.json")
            ?: error("找不到测试资源 m813_oracle_traces.json")
        return JSONObject(stream.bufferedReader(Charsets.UTF_8).use { it.readText() })
    }

    /**
     * 覆盖全部 28 张 Room 业务/元数据表的真正全库指纹（经 sqlite_master 动态遍历所有非系统表与全部列）。
     */
    private fun dbStateFingerprint(db: MonertiaDatabase): String {
        val support = db.openHelper.readableDatabase
        val tables = mutableListOf<String>()
        support.query(
            "SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%' AND name NOT LIKE 'android_%' AND name != 'room_master_table' ORDER BY name"
        ).use { c ->
            while (c.moveToNext()) tables += c.getString(0)
        }
        assertEquals("全库指纹必须覆盖全部 REQUIRED_TABLES", BackupManager.REQUIRED_TABLES.size, tables.size)
        val md = java.security.MessageDigest.getInstance("SHA-256")
        for (table in tables) {
            md.update("TABLE:$table\n".toByteArray(Charsets.UTF_8))
            val rows = mutableListOf<String>()
            support.query("SELECT * FROM \"$table\"").use { c ->
                val cols = c.columnCount
                while (c.moveToNext()) {
                    val sb = StringBuilder()
                    for (i in 0 until cols) {
                        if (i > 0) sb.append('\u001f')
                        sb.append(
                            when (c.getType(i)) {
                                android.database.Cursor.FIELD_TYPE_NULL -> "<NULL>"
                                android.database.Cursor.FIELD_TYPE_INTEGER -> "I:" + c.getLong(i)
                                android.database.Cursor.FIELD_TYPE_FLOAT -> "F:" + c.getDouble(i)
                                android.database.Cursor.FIELD_TYPE_STRING -> "S:" + c.getString(i)
                                android.database.Cursor.FIELD_TYPE_BLOB -> "B:" + c.getBlob(i).joinToString(",")
                                else -> "?"
                            }
                        )
                    }
                    rows += sb.toString()
                }
            }
            rows.sort()
            for (r in rows) {
                md.update(r.toByteArray(Charsets.UTF_8))
                md.update('\n'.code.toByte())
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    @Test
    fun differentialOracle_pythonReferenceLedgerMatchesKotlinRoomBitForBit() = runBlocking {
        val root = loadOracleJson()
        val traces = root.getJSONArray("traces")
        var totalSteps = 0

        for (ti in 0 until traces.length()) {
            val traceObj = traces.getJSONObject(ti)
            val seed = traceObj.getLong("seed")
            val steps = traceObj.getJSONArray("steps")
            val dbName = "m814-diff-$seed-${System.nanoTime()}.db"
            dbNames += dbName
            var db = openFileDb(dbName)
            var repo = MonertiaRepository(db, zone)

            val accMap = mutableMapOf<Int, Long>()
            val txMap = mutableMapOf<Int, Long>()
            val fcMap = mutableMapOf<Int, Long>()
            var nextPyTxId = 1
            var nextPyFcId = 1

            for (si in 0 until steps.length()) {
                val st = steps.getJSONObject(si)
                val op = st.getString("op")

                // 前 5 条轨迹中途定期关库重开，验证真实 SQLite 落盘重建与参考模型一致
                if (ti < 5 && si > 0 && si % 25 == 0) {
                    db.close()
                    rooms.remove(db)
                    db = openFileDb(dbName)
                    repo = MonertiaRepository(db, zone)
                }

                when (op) {
                    "init" -> {
                        val startMs = st.getLong("start_ms")
                        val cycleDays = st.getInt("cycle_days")
                        val c1Init = st.getLong("cash1_init")
                        val c2Init = st.getLong("cash2_init")
                        val emgInit = st.getLong("emergency_init")

                        repo.m6SkipOnboarding(now = startMs)
                        repo.setReferenceBudget(cashCents = c1Init, days = cycleDays, now = startMs)
                        val c1 = db.accountDao().getAll().first { it.kind == AccountKind.CASH.name }.id
                        val c2 = db.accountDao().insert(
                            com.monertia.app.data.db.AccountEntity(
                                name = "银行卡", kind = AccountKind.CASH.name,
                                accountType = ManageAccountType.BANK.key, createdAt = startMs
                            )
                        )
                        db.snapshotDao().insert(
                            com.monertia.app.data.db.BalanceSnapshotEntity(
                                accountId = c2, asOf = startMs, balanceCents = c2Init,
                                reason = SnapshotReason.INITIAL.name, createdAt = startMs
                            )
                        )
                        val cr1 = repo.addCreditProduct("花呗", CreditProductType.HUABEI, 0, 0, now = startMs)
                        val cr2 = repo.addCreditProduct("白条", CreditProductType.BAITIAO, 0, 0, now = startMs)
                        repo.confirmCreditOverview(startMs)
                        db.emergencyDao().upsertFund(
                            EmergencyFundEntity(id = 1, targetCents = 0L, initialBalanceCents = emgInit, initialAt = startMs)
                        )
                        accMap[1] = c1
                        accMap[2] = c2
                        accMap[3] = cr1
                        accMap[4] = cr2
                    }
                    "exp_cash" -> {
                        val at = st.getLong("at")
                        txMap[nextPyTxId++] = repo.addManualExpense(st.getLong("amt"), accMap[st.getInt("acc")]!!, occurredAt = at)
                    }
                    "income" -> {
                        val at = st.getLong("at")
                        txMap[nextPyTxId++] = repo.addManualIncome(st.getLong("amt"), accMap[st.getInt("acc")]!!, occurredAt = at)
                    }
                    "transfer" -> {
                        val at = st.getLong("at")
                        txMap[nextPyTxId++] = repo.addManualTransfer(
                            st.getLong("amt"), accMap[st.getInt("from")]!!, accMap[st.getInt("to")]!!, occurredAt = at
                        )
                    }
                    "emg_topup" -> repo.topUpEmergency(st.getLong("amt"), now = st.getLong("at"))
                    "emg_draw" -> repo.drawEmergency(st.getLong("amt"), now = st.getLong("at"))
                    "emg_exp" -> {
                        txMap[nextPyTxId++] = repo.payEmergencyExpense(st.getLong("amt"), accMap[st.getInt("acc")]!!, now = st.getLong("at"))
                    }
                    "refund_cash" -> {
                        val at = st.getLong("at")
                        txMap[nextPyTxId++] = repo.refundTransaction(txMap[st.getInt("orig_tx")]!!, st.getLong("amt"), occurredAt = at, now = at)
                    }
                    "rev_cash" -> repo.reverseTransaction(txMap[st.getInt("tx")]!!, "diff_rev", now = st.getLong("at"))
                    "fc_add" -> {
                        val cycleId = db.cycleDao().latestActive()!!.id
                        fcMap[nextPyFcId++] = db.fixedCostDao().insert(
                            FixedCostEntity(cycleId = cycleId, name = "FC-$si", plannedCents = st.getLong("amt"), dueAt = st.getLong("due"))
                        )
                    }
                    "fc_pay" -> {
                        val at = st.getLong("at")
                        val res = repo.payFixedCostDetailed(
                            fixedCostId = fcMap[st.getInt("fc")]!!,
                            actualCents = st.getLong("amt"),
                            accountId = accMap[st.getInt("acc")]!!,
                            viaCredit = false,
                            occurredAt = at,
                            continueRemaining = st.getBoolean("cont"),
                            now = at
                        )
                        txMap[nextPyTxId++] = res.txId
                    }
                    "exp_credit" -> {
                        val at = st.getLong("at")
                        txMap[nextPyTxId++] = repo.recordCreditExpense(accMap[st.getInt("acc")]!!, st.getLong("amt"), occurredAt = at, now = at)
                    }
                    "installment" -> {
                        val at = st.getLong("at")
                        txMap[nextPyTxId++] = repo.recordCreditExpenseWithPlan(
                            creditAccountId = accMap[st.getInt("acc")]!!,
                            principalCents = st.getLong("principal"),
                            feeCents = st.getLong("fee"),
                            totalPeriods = st.getInt("periods"),
                            firstDueEpochDay = st.getLong("first_due"),
                            occurredAt = at,
                            now = at
                        )
                    }
                    "bill" -> {
                        val at = st.getLong("at")
                        val arr = st.getJSONArray("tx_ids")
                        val linkIds = (0 until arr.length()).map { idx -> txMap[arr.getInt(idx)]!! }
                        repo.createBill(creditAccountId = accMap[st.getInt("acc")]!!, dueDate = st.getLong("due"), linkTxIds = linkIds, now = at)
                    }
                    "repay" -> {
                        val at = st.getLong("at")
                        txMap[nextPyTxId++] = repo.recordCreditRepayment(
                            creditAccountId = accMap[st.getInt("credit")]!!,
                            cashAccountId = accMap[st.getInt("cash")]!!,
                            amountCents = st.getLong("amt"),
                            occurredAt = at,
                            includeFuture = st.getBoolean("inc_future"),
                            now = at
                        )
                    }
                    "rev_repay" -> {
                        val at = st.getLong("at")
                        txMap[nextPyTxId++] = repo.reverseRepayment(txMap[st.getInt("tx")]!!, "diff_rev_repay", now = at)
                    }
                    "refund_credit" -> {
                        val at = st.getLong("at")
                        txMap[nextPyTxId++] = repo.recordCreditRefund(
                            originalTxId = txMap[st.getInt("orig_tx")]!!,
                            amountCents = st.getLong("amt"),
                            occurredAt = at,
                            now = at
                        )
                    }
                    "temp_add" -> {
                        val at = st.getLong("at")
                        val accOpt = if (st.isNull("acc")) null else accMap[st.getInt("acc")]
                        val expOpt = if (st.isNull("expires")) null else st.getLong("expires")
                        repo.addTempReserve(
                            amountCents = st.getLong("amt"),
                            note = "diff-tmp-$si",
                            creditAccountId = accOpt,
                            expiresAtEpochDay = expOpt,
                            autoSettle = st.getBoolean("auto_settle"),
                            now = at
                        )
                    }
                    "calibrate" -> {
                        val at = st.getLong("at")
                        db.snapshotDao().insert(
                            com.monertia.app.data.db.BalanceSnapshotEntity(
                                accountId = accMap[st.getInt("acc")]!!, asOf = at, balanceCents = st.getLong("bal"),
                                reason = SnapshotReason.CALIBRATION.name, createdAt = at
                            )
                        )
                    }
                    else -> fail("未知差分操作: $op")
                }

                val exp = st.getJSONObject("expected")
                val evalNow = exp.getLong("now")
                repo.refresh(evalNow)
                val dash = repo.dashboard.value
                val budget = dash.budget!!
                val credit = dash.credit!!
                val ctx = "seed=$seed step=$si op=$op"

                assertEquals("$ctx cash", exp.getLong("cash"), budget.cashCents)
                assertEquals("$ctx emergency", exp.getLong("emergency"), budget.emergencyCents)
                assertEquals("$ctx net_worth", exp.getLong("net_worth"), credit.totals.netWorthCents)
                assertEquals("$ctx m6Available", exp.getLong("available"), budget.m6AvailableCents)
                assertEquals("$ctx m6Reserved", exp.getLong("reserved"), budget.m6ReservedCents)
                assertEquals("$ctx m6TodaySpent", exp.getLong("today_spent"), budget.m6TodaySpentCents)
                assertEquals("$ctx m6Quota", exp.getLong("quota"), budget.m6ReferenceQuotaCents)
                assertEquals("$ctx m6Remaining", exp.getLong("remaining"), budget.m6TodayRemainingCents)

                val expDebts = exp.getJSONObject("credit_debts")
                val expPrepaids = exp.getJSONObject("credit_prepaids")
                val expUnbilled = exp.getJSONObject("credit_unbilled")
                val expOblig = exp.getJSONObject("credit_obligations")
                val expUnalloc = exp.getJSONObject("credit_unallocated")
                for (pyCid in listOf(3, 4)) {
                    val realCid = accMap[pyCid]!!
                    val p = credit.products.single { it.accountId == realCid }
                    assertEquals("$ctx credit($pyCid).debt", expDebts.getLong(pyCid.toString()), p.debtCents)
                    assertEquals("$ctx credit($pyCid).prepaid", expPrepaids.getLong(pyCid.toString()), p.prepaidCents)
                    assertEquals("$ctx credit($pyCid).unbilled", expUnbilled.getLong(pyCid.toString()), p.unbilledCents)
                    assertEquals("$ctx credit($pyCid).obligation", expOblig.getLong(pyCid.toString()), p.obligationCents)
                    assertEquals("$ctx credit($pyCid).unallocated", expUnalloc.getLong(pyCid.toString()), p.unallocatedCents)
                    assertEquals("$ctx credit($pyCid).delta", 0L, p.deltaCents)
                }
                totalSteps++
            }

            val lastNow = steps.getJSONObject(steps.length() - 1).getJSONObject("expected").getLong("now")
            val health = repo.checkLedgerHealth(lastNow)
            assertTrue("seed=$seed 轨迹结束健康检查必须通过：${health.findings}", health.healthy)
        }
        println("M814_DIFF_ORACLE_PASS: traces=${traces.length()} totalSteps=$totalSteps")
        assertTrue("应回放至少 1500 个差分步骤，实际=$totalSteps", totalSteps >= 1500)
    }

    /**
     * 严格零掩盖的真实 Room 状态机模糊测试：
     * - 每一步先按真实数据库状态判定合法前置条件，合法操作必须成功（若抛任何异常立即失败！）；
     * - 专门注入明确非法操作，断言必抛 IllegalArgumentException 且操作前后全库状态指纹逐字一致（零部分写入！）；
     * - 覆盖现金/应急/固定/信用消费/分期/账单/还款/重分配/撤销/部分退款/编辑/跨周期结转/加密备份恢复与并发交错；
     * - 任何异常或健康检查违例均记录种子与完整操作序列并立即失败。
     */
    @Test
    fun kotlinRoomStateMachineFuzzer_strictNoMaskedExceptionsAndZeroPartialWrites() = runBlocking {
        var validOpsExecuted = 0
        var invalidOpsRejectedCleanly = 0

        for (seedOffset in 0 until 15) {
            val seed = 814_000L + seedOffset
            val rng = Random(seed)
            val dbName = "m814-fuzz-$seed-${System.nanoTime()}.db"
            dbNames += dbName
            var db = openFileDb(dbName)
            var repo = MonertiaRepository(db, zone)
            val history = mutableListOf<String>()

            var now = 1_704_070_800_000L + seedOffset * 86_400_000L
            repo.m6SkipOnboarding(now = now)
            repo.setReferenceBudget(cashCents = rng.nextLong(80_000L, 400_000L), days = 60, now = now)
            val c1 = db.accountDao().getAll().first { it.kind == AccountKind.CASH.name }.id
            val c2 = db.accountDao().insert(
                com.monertia.app.data.db.AccountEntity(
                    name = "备用卡", kind = AccountKind.CASH.name,
                    accountType = ManageAccountType.BANK.key, createdAt = now
                )
            )
            db.snapshotDao().insert(
                com.monertia.app.data.db.BalanceSnapshotEntity(
                    accountId = c2, asOf = now, balanceCents = rng.nextLong(80_000L, 400_000L),
                    reason = SnapshotReason.INITIAL.name, createdAt = now
                )
            )
            val cr1 = repo.addCreditProduct("花呗", CreditProductType.HUABEI, 0, 0, now = now)
            val cr2 = repo.addCreditProduct("白条", CreditProductType.BAITIAO, 0, 0, now = now)
            repo.confirmCreditOverview(now)
            val cashIds = listOf(c1, c2)
            val creditIds = listOf(cr1, cr2)
            val cashExpIds = mutableListOf<Long>()
            val creditExpIds = mutableListOf<Long>()
            val repayIds = mutableListOf<Long>()
            val fixedIds = mutableListOf<Long>()

            for (step in 0 until 65) {
                now += if (rng.nextInt(12) == 0) 0L else rng.nextLong(10L, 3L * 86_400_000L)
                val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate().toEpochDay()
                val action = rng.nextInt(18)

                try {
                    when (action) {
                        // 0..1: 合法现金支出（必成功）
                        0, 1 -> {
                            val acc = cashIds.random(rng)
                            val amt = rng.nextLong(100L, 15_000L)
                            history += "s$step:exp_cash($acc,$amt)"
                            cashExpIds += repo.addManualExpense(amt, acc, occurredAt = now)
                            validOpsExecuted++
                        }
                        // 2: 合法收入（必成功）
                        2 -> {
                            val acc = cashIds.random(rng)
                            val amt = rng.nextLong(500L, 40_000L)
                            history += "s$step:income($acc,$amt)"
                            repo.addManualIncome(amt, acc, occurredAt = now)
                            validOpsExecuted++
                        }
                        // 3: 合法内部转账（必成功）
                        3 -> {
                            val amt = rng.nextLong(100L, 10_000L)
                            history += "s$step:transfer($amt)"
                            repo.addManualTransfer(amt, c1, c2, occurredAt = now)
                            validOpsExecuted++
                        }
                        // 4: 应急金补充/动用/支出（严格按当前余额决定合法性）
                        4 -> {
                            repo.refresh(now)
                            val free = repo.dashboard.value.budget?.freeCents ?: 0L
                            val emg = repo.dashboard.value.emergency?.balanceAt(now) ?: 0L
                            if (rng.nextBoolean() && free > 1000L) {
                                val amt = rng.nextLong(100L, minOf(free, 8000L))
                                history += "s$step:emg_topup($amt)"
                                repo.topUpEmergency(amt, now = now)
                                validOpsExecuted++
                            } else if (emg > 500L) {
                                val amt = rng.nextLong(100L, emg)
                                if (rng.nextBoolean()) {
                                    history += "s$step:emg_draw($amt)"
                                    repo.drawEmergency(amt, now = now)
                                } else {
                                    history += "s$step:emg_exp($amt)"
                                    cashExpIds += repo.payEmergencyExpense(amt, c1, now = now)
                                }
                                validOpsExecuted++
                            } else {
                                // 故意尝试超额动用应急金 -> 必被拒绝且零写入！
                                val before = dbStateFingerprint(db)
                                history += "s$step:INVALID_emg_draw(${emg + 100L})"
                                try {
                                    repo.drawEmergency(emg + 100L, now = now)
                                    fail("seed=$seed step=$step 超额动用应急金必须被拒绝！history=$history")
                                } catch (_: IllegalArgumentException) {
                                    assertEquals("非法操作不得产生部分写入！seed=$seed step=$step", before, dbStateFingerprint(db))
                                    invalidOpsRejectedCleanly++
                                }
                            }
                        }
                        // 5: 合法现金部分退款 OR 故意超额退款（零部分写入！）
                        5 -> {
                            val eligible = cashExpIds.firstOrNull { id ->
                                val e = db.transactionDao().getById(id)
                                if (e == null || e.status != TxStatus.POSTED.name) false
                                else {
                                    val refunded = db.transactionDao().getAll()
                                        .filter { it.refundOfTxId == id && it.status == TxStatus.POSTED.name }
                                        .sumOf { it.amountCents }
                                    e.amountCents - refunded > 10L
                                }
                            }
                            if (eligible != null) {
                                val e = db.transactionDao().getById(eligible)!!
                                val refunded = db.transactionDao().getAll()
                                    .filter { it.refundOfTxId == eligible && it.status == TxStatus.POSTED.name }
                                    .sumOf { it.amountCents }
                                val rem = e.amountCents - refunded
                                if (rng.nextInt(3) == 0) {
                                    // 故意超额退款 -> 必拒且零写入
                                    val before = dbStateFingerprint(db)
                                    history += "s$step:INVALID_over_refund($eligible,${rem + 1L})"
                                    try {
                                        repo.refundTransaction(eligible, rem + 1L, occurredAt = now, now = now)
                                        fail("seed=$seed step=$step 超额退款必须被拒绝！history=$history")
                                    } catch (_: IllegalArgumentException) {
                                        assertEquals("超额退款失败不得产生部分写入！", before, dbStateFingerprint(db))
                                        invalidOpsRejectedCleanly++
                                    }
                                } else {
                                    val take = rng.nextLong(1L, rem + 1L)
                                    history += "s$step:refund_cash($eligible,$take)"
                                    repo.refundTransaction(eligible, take, occurredAt = now, now = now)
                                    validOpsExecuted++
                                }
                            }
                        }
                        // 6: 合法编辑现金支出（金额/备注/时间）OR 故意修改已有退款支出（必拒且零写入）
                        6 -> {
                            val candidate = cashExpIds.firstOrNull { id ->
                                val e = db.transactionDao().getById(id)
                                e != null && e.status == TxStatus.POSTED.name &&
                                    db.transactionDao().allocationsFor(id).all { it.funding == Funding.DAILY.name }
                            }
                            if (candidate != null) {
                                val hasRef = db.transactionDao().getAll()
                                    .any { it.refundOfTxId == candidate && it.status == TxStatus.POSTED.name }
                                if (hasRef) {
                                    val before = dbStateFingerprint(db)
                                    history += "s$step:INVALID_edit_refunded_cash($candidate)"
                                    try {
                                        repo.editTransaction(candidate, TxEditRequest(accountId = c2, amountCents = 9999L), now = now)
                                        fail("seed=$seed step=$step 修改已有退款的现金支出必须被拒绝！")
                                    } catch (_: IllegalArgumentException) {
                                        assertEquals("拒绝编辑不得产生部分写入！", before, dbStateFingerprint(db))
                                        invalidOpsRejectedCleanly++
                                    }
                                } else {
                                    val newAmt = rng.nextLong(100L, 12_000L)
                                    history += "s$step:edit_cash($candidate,$newAmt)"
                                    repo.editTransaction(candidate, TxEditRequest(amountCents = newAmt, note = "edited-$step"), now = now)
                                    validOpsExecuted++
                                }
                            }
                        }
                        // 7: 合法撤销无退款普通现金支出
                        7 -> {
                            val revTarget = cashExpIds.firstOrNull { id ->
                                val e = db.transactionDao().getById(id)
                                e != null && e.status == TxStatus.POSTED.name &&
                                    db.transactionDao().getAll().none { it.refundOfTxId == id && it.status == TxStatus.POSTED.name }
                            }
                            if (revTarget != null) {
                                history += "s$step:rev_cash($revTarget)"
                                repo.reverseTransaction(revTarget, "fuzz_rev", now = now)
                                validOpsExecuted++
                            }
                        }
                        // 8: 固定支出新增、支付与撤销
                        8 -> {
                            val unpaidFc = fixedIds.firstOrNull { id ->
                                db.fixedCostDao().getById(id)?.let { it.paidAt == null && it.status == FixedCostStatus.PLANNED.name } == true
                            }
                            if (unpaidFc == null) {
                                val cycleId = db.cycleDao().latestActive()?.id
                                if (cycleId != null) {
                                    val planAmt = rng.nextLong(1000L, 15_000L)
                                    history += "s$step:fc_add($planAmt)"
                                    fixedIds += db.fixedCostDao().insert(
                                        FixedCostEntity(cycleId = cycleId, name = "F$step", plannedCents = planAmt, dueAt = now + 86_400_000L)
                                    )
                                    validOpsExecuted++
                                }
                            } else {
                                val fc = db.fixedCostDao().getById(unpaidFc)!!
                                val payAmt = rng.nextLong(500L, fc.plannedCents + 2000L)
                                history += "s$step:fc_pay($unpaidFc,$payAmt)"
                                val payTx = repo.payFixedCost(unpaidFc, payAmt, c1, now = now)
                                validOpsExecuted++
                                if (rng.nextBoolean()) {
                                    history += "s$step:fc_rev($payTx)"
                                    repo.reverseTransaction(payTx, "fuzz_fc_rev", now = now)
                                    validOpsExecuted++
                                }
                            }
                        }
                        // 9..10: 合法信用消费（必成功）
                        9, 10 -> {
                            val cr = creditIds.random(rng)
                            val amt = rng.nextLong(100L, 20_000L)
                            history += "s$step:exp_credit($cr,$amt)"
                            creditExpIds += repo.recordCreditExpense(cr, amt, occurredAt = now, now = now)
                            validOpsExecuted++
                        }
                        // 11: 合法分期消费（必成功）
                        11 -> {
                            val cr = creditIds.random(rng)
                            val periods = listOf(2, 3, 6).random(rng)
                            val principal = rng.nextLong(periods * 100L, 24_000L)
                            val fee = if (rng.nextBoolean()) 0L else rng.nextLong(100L, 1200L)
                            history += "s$step:installment($cr,$principal,$fee,$periods)"
                            creditExpIds += repo.recordCreditExpenseWithPlan(
                                cr, principal, fee, periods, today + rng.nextLong(5L, 30L), occurredAt = now, now = now
                            )
                            validOpsExecuted++
                        }
                        // 12: 合法出账单
                        12 -> {
                            val cr = creditIds.random(rng)
                            repo.refresh(now)
                            val unbilled = repo.dashboard.value.credit?.products
                                ?.firstOrNull { it.accountId == cr }?.unbilled
                                ?.filter { it.remainingCents > 0L }
                                ?.map { it.tx.id }.orEmpty()
                            if (unbilled.isNotEmpty()) {
                                val pick = unbilled.take(minOf(2, unbilled.size))
                                history += "s$step:bill($cr,$pick)"
                                repo.createBill(cr, dueDate = today + rng.nextLong(5L, 25L), linkTxIds = pick, now = now)
                                validOpsExecuted++
                            }
                        }
                        // 13: 合法信用还款（必成功）
                        13 -> {
                            val cr = creditIds.random(rng)
                            val amt = rng.nextLong(100L, 25_000L)
                            history += "s$step:repay($cr,$amt)"
                            repayIds += repo.recordCreditRepayment(cr, cashIds.random(rng), amt, occurredAt = now, includeFuture = rng.nextInt(4) == 0, now = now)
                            validOpsExecuted++
                        }
                        // 14: 信用部分退款（按真实剩余可退额构造合法退款；必成功）
                        14 -> {
                            val orig = creditExpIds.firstOrNull { id ->
                                val e = db.transactionDao().getById(id)
                                if (e == null || e.status != TxStatus.POSTED.name) false
                                else {
                                    val prior = db.transactionDao().getAll()
                                        .filter { it.refundOfTxId == id && it.status == TxStatus.POSTED.name }
                                        .sumOf { it.amountCents }
                                    e.amountCents - prior > 10L
                                }
                            }
                            if (orig != null) {
                                val e = db.transactionDao().getById(orig)!!
                                val prior = db.transactionDao().getAll()
                                    .filter { it.refundOfTxId == orig && it.status == TxStatus.POSTED.name }
                                    .sumOf { it.amountCents }
                                val rem = e.amountCents - prior
                                val take = rng.nextLong(1L, rem + 1L)
                                history += "s$step:refund_credit($orig,$take)"
                                repo.recordCreditRefund(orig, take, occurredAt = now, now = now)
                                validOpsExecuted++
                            }
                        }
                        // 15: 还款撤销（按 C19 精确前置条件分别测试合法撤销 & 非法撤销零写入！）
                        15 -> {
                            val repId = repayIds.firstOrNull { id ->
                                db.creditAllocationDao().getByTx(id).any { it.status == CreditRecordStatus.ACTIVE.name }
                            }
                            if (repId != null) {
                                val active = db.creditAllocationDao().getByTx(repId).filter { it.status == CreditRecordStatus.ACTIVE.name }
                                val crId = db.transactionDao().postingsFor(repId).first { it.role == PostingRole.CREDIT_LEG.name }.accountId
                                repo.refresh(now)
                                val prod = repo.dashboard.value.credit!!.products.single { it.accountId == crId }
                                val extra = active.filter { it.kind == RepaymentAllocationKind.EXTRA.name }.sumOf { it.amountCents }
                                val debtPart = active.filter { it.kind != RepaymentAllocationKind.EXTRA.name }.sumOf { it.amountCents }
                                val targetsOk = active.all { row ->
                                    when (row.kind) {
                                        RepaymentAllocationKind.BILL.name -> {
                                            val b = db.creditBillDao().getById(row.billId!!)!!
                                            b.status != CreditBillStatus.VOIDED.name && b.paidCents >= row.amountCents
                                        }
                                        RepaymentAllocationKind.PERIOD.name -> {
                                            val p = db.creditPeriodDao().getById(row.periodId!!)!!
                                            p.includedInBillId == null && p.paidCents >= row.amountCents
                                        }
                                        else -> true
                                    }
                                }
                                val shouldAllow = targetsOk &&
                                    (if (debtPart == 0L) prod.prepaidCents >= extra else prod.prepaidCents == extra)
                                if (shouldAllow) {
                                    history += "s$step:rev_repay($repId)"
                                    repo.reverseRepayment(repId, "fuzz_rev_rep", now = now)
                                    validOpsExecuted++
                                    // 撤销后立即测试非法 reallocateRepayment -> 必拒且零写入！
                                    val before = dbStateFingerprint(db)
                                    try {
                                        repo.reallocateRepayment(
                                            repId,
                                            listOf(RepaymentAllocationRequest(kind = RepaymentAllocationKind.UNALLOCATED, amountCents = db.transactionDao().getById(repId)!!.amountCents)),
                                            now = now
                                        )
                                        fail("seed=$seed step=$step 已撤销还款不得允许重分配！")
                                    } catch (_: IllegalArgumentException) {
                                        assertEquals("非法重分配不得产生部分写入！", before, dbStateFingerprint(db))
                                        invalidOpsRejectedCleanly++
                                    }
                                } else {
                                    val before = dbStateFingerprint(db)
                                    history += "s$step:INVALID_rev_repay($repId)"
                                    try {
                                        repo.reverseRepayment(repId, "fuzz_invalid_rev", now = now)
                                        fail("seed=$seed step=$step 违反 C19 的还款撤销必须被拒绝！history=$history")
                                    } catch (_: IllegalArgumentException) {
                                        assertEquals("被拒绝的还款撤销不得产生部分写入！", before, dbStateFingerprint(db))
                                        invalidOpsRejectedCleanly++
                                    }
                                }
                            }
                        }
                        // 16: 跨周期结转（startNewCycle）+ 临时预留
                        16 -> {
                            history += "s$step:new_cycle_and_temp"
                            repo.startNewCycle(NewCycleOptions(days = 45, carryFixed = true, emergencyTopUpCents = 0L, now = now))
                            repo.addTempReserve(rng.nextLong(500L, 5000L), note = "tmp$step", creditAccountId = creditIds.random(rng), now = now)
                            validOpsExecuted += 2
                        }
                        // 17: 并发交错写入 + 周期性加密备份恢复等价性抽查
                        17 -> {
                            history += "s$step:concurrent_and_backup"
                            val jobs = listOf(
                                async(Dispatchers.Default) { repo.addManualExpense(300L, c1, occurredAt = now) },
                                async(Dispatchers.Default) { repo.recordCreditRepayment(cr1, c2, 500L, occurredAt = now + 1L, now = now + 1L) }
                            ).awaitAll()
                            cashExpIds += jobs[0]
                            repayIds += jobs[1]
                            now += 2L
                            validOpsExecuted += 2
                            if (seedOffset < 3 && step > 30) {
                                val pass = "Fuzz-Backup-Pass-2026"
                                val beforeFp = dbStateFingerprint(db)
                                val exported = BackupManager.exportEncrypted(context, db, pass, now = now)
                                val dbFile = context.getDatabasePath(dbName)
                                BackupManager.restoreFromEncrypted(context, db, dbFile, exported.bytes, pass, now = now + 5L)
                                rooms.remove(db)
                                db = openFileDb(dbName)
                                repo = MonertiaRepository(db, zone)
                                assertEquals("备份恢复后全库状态必须与导出前完全一致！seed=$seed step=$step", beforeFp, dbStateFingerprint(db))
                                validOpsExecuted++
                            }
                        }
                    }
                } catch (unexpected: Throwable) {
                    fail("seed=$seed step=$step action=$action 发生未预期异常 (${unexpected::class.simpleName}): ${unexpected.message}\nhistory=${history.takeLast(15)}")
                }

                val health = repo.checkLedgerHealth(now)
                assertTrue(
                    "Room Fuzzer 发现不变量破坏! seed=$seed step=$step findings=${health.findings}\nhistory=${history.takeLast(15)}",
                    health.healthy
                )
            }
            db.close()
            rooms.remove(db)
        }
        println("M814_ROOM_FUZZ_STRICT_PASS: ledgers=15 validOpsExecuted=$validOpsExecuted invalidOpsRejectedCleanly=$invalidOpsRejectedCleanly unexpectedExceptions=0")
        assertTrue("有效操作应至少执行 700 次，实际=$validOpsExecuted", validOpsExecuted >= 700)
        assertTrue("显式非法操作应至少验证 40 次零部分写入，实际=$invalidOpsRejectedCleanly", invalidOpsRejectedCleanly >= 40)
    }
}
