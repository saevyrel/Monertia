package com.monertia.app.data.db

import androidx.sqlite.db.SupportSQLiteDatabase

/**
 * v4 -> v5 迁移。
 * - 新表 DDL 来自 Room 导出的 5.json，保证与实体 schema 一致。
 * - 不伪造账单/期次/消费；旧信用账户仅生成 legacy profile。
 * - 旧 day_plans 复制到 day_plan_history 后从 day_plans 移除。
 * - 旧信用完整性按 24 §6.1 映射；不默认无负债。
 * v1 不进入迁移链（见 DatabaseSafetyGuard 运行时阻止）；v2/v3 经既有迁移链到 v4 后执行本迁移。
 */
internal object MigrationsV5 {

    private const val NEG_INF: Long = -9223372036854775807L

    private fun netExpr(): String {
        val asOf = "(SELECT MAX(bs.asOf) FROM balance_snapshots bs WHERE bs.accountId = a.id)"
        val base = "COALESCE((SELECT bs.balanceCents FROM balance_snapshots bs WHERE bs.accountId = a.id AND bs.asOf = $asOf), 0)"
        val postings = "COALESCE((SELECT SUM(p.amountCents) FROM postings p JOIN transactions t ON t.id = p.txId " +
            "WHERE p.accountId = a.id AND t.status = 'POSTED' AND t.occurredAt > COALESCE($asOf, $NEG_INF)), 0)"
        return "($base + $postings)"
    }

    private fun sumExpr(positive: Boolean): String {
        val net = netExpr()
        val case = if (positive) {
            "CASE WHEN ($net) > 0 THEN ($net) ELSE 0 END"
        } else {
            "CASE WHEN ($net) < 0 THEN -($net) ELSE 0 END"
        }
        return "COALESCE((SELECT SUM($case) FROM accounts a WHERE a.kind = 'CREDIT'), 0)"
    }

    fun migrate(db: SupportSQLiteDatabase, now: Long = System.currentTimeMillis()) {
        // 1) 新表与索引（由 5.json createSql 生成，无 CASCADE）
        CreditSchemaV5.CREATE_STATEMENTS.forEach { db.execSQL(it) }

        // 2) 既有表新增列
        db.execSQL("ALTER TABLE `transactions` ADD COLUMN `fundingAccountId` INTEGER")
        db.execSQL("ALTER TABLE `transactions` ADD COLUMN `fundingStatus` TEXT NOT NULL DEFAULT 'UNKNOWN'")
        db.execSQL("ALTER TABLE `transactions` ADD COLUMN `prepaidAppliedCents` INTEGER NOT NULL DEFAULT 0")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_transactions_fundingAccountId` ON `transactions` (`fundingAccountId`)")

        db.execSQL("ALTER TABLE `pending_events` ADD COLUMN `claimedAt` INTEGER")
        db.execSQL("ALTER TABLE `pending_events` ADD COLUMN `relatedTxId` INTEGER")
        db.execSQL("ALTER TABLE `pending_events` ADD COLUMN `suggestedAccountId` INTEGER")

        db.execSQL("ALTER TABLE `day_plans` ADD COLUMN `budgetPolicy` TEXT NOT NULL DEFAULT 'C'")
        db.execSQL("ALTER TABLE `day_plans` ADD COLUMN `qRawAtBaselineCents` INTEGER NOT NULL DEFAULT 0")
        db.execSQL("ALTER TABLE `day_plans` ADD COLUMN `unallocatedAtBaselineCents` INTEGER NOT NULL DEFAULT 0")
        db.execSQL("ALTER TABLE `day_plans` ADD COLUMN `qAtBaselineCents` INTEGER NOT NULL DEFAULT 0")
        db.execSQL("ALTER TABLE `day_plans` ADD COLUMN `aPlanAtBaselineCents` INTEGER NOT NULL DEFAULT 0")
        db.execSQL("ALTER TABLE `day_plans` ADD COLUMN `coverageDaysAtBaseline` INTEGER NOT NULL DEFAULT 30")
        db.execSQL("ALTER TABLE `day_plans` ADD COLUMN `nextIncomeDateAtBaseline` INTEGER")

        // 3) 旧 day_plans 归档（不伪造新列；旧字段原值保留）
        db.execSQL(
            "INSERT INTO `day_plan_history` (`originalPlanId`,`cycleId`,`epochDay`,`baselineAt`,`daysLeft`," +
                "`availableAtBaseline`,`emergencyAtBaseline`,`reserveAtBaseline`,`freeAtBaseline`,`planCents`," +
                "`wasReset`,`budgetPolicy`,`qRawAtBaselineCents`,`unallocatedAtBaselineCents`,`qAtBaselineCents`," +
                "`aPlanAtBaselineCents`,`coverageDaysAtBaseline`,`nextIncomeDateAtBaseline`,`archivedAt`,`reason`) " +
                "SELECT `id`,`cycleId`,`epochDay`,`baselineAt`,`daysLeft`,`availableAtBaseline`," +
                "`emergencyAtBaseline`,`reserveAtBaseline`,`freeAtBaseline`,`planCents`,`wasReset`,'M1_LEGACY'," +
                "0,0,0,0,30,NULL,$now,'v5_migration' FROM `day_plans`"
        )
        db.execSQL("DELETE FROM `day_plans`")

        // 4) 旧信用账户 -> legacy profile（不伪造账单/期次）
        db.execSQL(
            "INSERT INTO `credit_profiles` (`accountId`,`productType`,`displayName`,`statementDay`," +
                "`repaymentDay`,`legacy`,`note`,`createdAt`,`updatedAt`) " +
                "SELECT `id`, CASE " +
                "WHEN `name` = '花呗' THEN 'HUABEI' " +
                "WHEN `name` = '白条' THEN 'BAITIAO' " +
                "WHEN `name` = '美团月付' THEN 'MEITUAN' " +
                "ELSE 'LEGACY' END, `name`, NULL, NULL, 1, '', `createdAt`, `createdAt` " +
                "FROM `accounts` WHERE `kind` = 'CREDIT'"
        )

        // 5) funding 回填：信用->信用账户/CONFIRMED；现金->对应账户（手动/导入/银行确认 CONFIRMED；钱包 AUTO PROVISIONAL）；转账/还款 NOT_APPLICABLE。
        db.execSQL("UPDATE `transactions` SET `fundingAccountId` = NULL, `fundingStatus` = 'NOT_APPLICABLE' " +
            "WHERE `type` IN ('REPAYMENT','TRANSFER')")
        db.execSQL(
            "UPDATE `transactions` SET " +
                "`fundingAccountId` = (SELECT p.`accountId` FROM `postings` p JOIN `accounts` a ON a.`id` = p.`accountId` " +
                "WHERE p.`txId` = `transactions`.`id` AND a.`kind` = 'CREDIT' LIMIT 1), " +
                "`fundingStatus` = 'CONFIRMED' " +
                "WHERE `type` IN ('EXPENSE_CREDIT','REFUND_CREDIT')"
        )
        db.execSQL(
            "UPDATE `transactions` SET " +
                "`fundingAccountId` = (SELECT p.`accountId` FROM `postings` p JOIN `accounts` a ON a.`id` = p.`accountId` " +
                "WHERE p.`txId` = `transactions`.`id` AND a.`kind` = 'CASH' LIMIT 1), " +
                "`fundingStatus` = CASE " +
                "WHEN `source` IN ('MANUAL','IMPORT','PENDING_CONFIRM') THEN 'CONFIRMED' " +
                "WHEN `source` = 'AUTO' AND EXISTS(SELECT 1 FROM `tx_sources` s WHERE s.`txId` = `transactions`.`id` " +
                "AND s.`role` IN ('BANK_APP','BANK_SMS','CARRIER_CONFIRMATION')) THEN 'CONFIRMED' " +
                "WHEN `source` = 'AUTO' THEN 'PROVISIONAL' " +
                "ELSE 'UNKNOWN' END " +
                "WHERE `type` IN ('EXPENSE_CASH','INCOME','REFUND_CASH')"
        )

        // 6) app_meta 预算与信用完整性映射（按 24 §6.1；不默认无负债）
        val oldState = "COALESCE((SELECT `value` FROM `app_meta` WHERE `key` = 'credit_completeness'), 'UNKNOWN')"
        val hasCredit = "EXISTS(SELECT 1 FROM `accounts` WHERE `kind` = 'CREDIT')"
        val debt = sumExpr(false)
        val prepaid = sumExpr(true)
        db.execSQL(
            "INSERT OR REPLACE INTO `app_meta` (`key`,`value`) SELECT 'credit_completeness', CASE " +
                "WHEN $oldState = 'ESTIMATED' AND $debt > 0 THEN 'ESTIMATED' " +
                "WHEN $hasCredit AND $debt = 0 AND $oldState = 'CONFIRMED_NONE' AND $prepaid > 0 THEN 'COMPLETE' " +
                "WHEN $hasCredit AND $debt = 0 AND $oldState = 'CONFIRMED_NONE' THEN 'CONFIRMED_NONE' " +
                "WHEN $hasCredit THEN 'LEGACY' " +
                "WHEN $oldState = 'CONFIRMED_NONE' THEN 'CONFIRMED_NONE' " +
                "ELSE 'UNKNOWN' END"
        )
        db.execSQL(
            "INSERT OR REPLACE INTO `app_meta` (`key`,`value`) SELECT 'credit_overview_confirmed', CASE " +
                "WHEN (($hasCredit AND $debt = 0 AND $oldState = 'CONFIRMED_NONE') OR " +
                "(NOT $hasCredit AND $oldState = 'CONFIRMED_NONE')) THEN 'true' ELSE 'false' END"
        )
        db.execSQL("INSERT OR REPLACE INTO `app_meta` (`key`,`value`) VALUES ('budget_policy','C')")
        db.execSQL("INSERT OR REPLACE INTO `app_meta` (`key`,`value`) VALUES ('coverage_days','30')")
    }
}
