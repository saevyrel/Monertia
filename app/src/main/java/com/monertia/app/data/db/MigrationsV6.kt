package com.monertia.app.data.db

import androidx.sqlite.db.SupportSQLiteDatabase

/**
 * v5 -> v6（M3）：
 * - 交易修订历史 transaction_revisions；历史导入标记 historicalOnly；编辑元数据。
 * - 周期关闭/结算摘要；固定支出部分支付/取消/结转；日计划日初额度与重算信息。
 * - 导入批次元数据（文件、渠道、锚点、跳过/历史计数）；账户归档时间；查询索引。
 * 只加列/加表/加索引；不重建旧表，不删除历史数据。
 */
object MigrationsV6 {
    fun migrate(db: SupportSQLiteDatabase, now: Long) {
        db.execSQL("ALTER TABLE `accounts` ADD COLUMN `archivedAt` INTEGER")

        db.execSQL("ALTER TABLE `transactions` ADD COLUMN `historicalOnly` INTEGER NOT NULL DEFAULT 0")
        db.execSQL("ALTER TABLE `transactions` ADD COLUMN `editedAt` INTEGER")
        db.execSQL("ALTER TABLE `transactions` ADD COLUMN `revisionCount` INTEGER NOT NULL DEFAULT 0")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_transactions_status_occurredAt_id` ON `transactions` (`status`, `occurredAt`, `id`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_transactions_historicalOnly_occurredAt` ON `transactions` (`historicalOnly`, `occurredAt`)")

        db.execSQL("ALTER TABLE `fixed_costs` ADD COLUMN `paidCents` INTEGER NOT NULL DEFAULT 0")
        db.execSQL("ALTER TABLE `fixed_costs` ADD COLUMN `status` TEXT NOT NULL DEFAULT 'PLANNED'")
        db.execSQL("ALTER TABLE `fixed_costs` ADD COLUMN `carriedFromId` INTEGER")
        db.execSQL("ALTER TABLE `fixed_costs` ADD COLUMN `carriedToId` INTEGER")
        db.execSQL("ALTER TABLE `fixed_costs` ADD COLUMN `cancelledAt` INTEGER")
        db.execSQL("ALTER TABLE `fixed_costs` ADD COLUMN `note` TEXT NOT NULL DEFAULT ''")
        db.execSQL("ALTER TABLE `fixed_costs` ADD COLUMN `updatedAt` INTEGER NOT NULL DEFAULT 0")
        db.execSQL(
            "UPDATE `fixed_costs` SET `paidCents` = COALESCE(`actualPaidCents`, 0), " +
                "`status` = CASE WHEN `paidAt` IS NOT NULL THEN 'PAID' ELSE 'PLANNED' END, " +
                "`updatedAt` = COALESCE(`paidAt`, 0)"
        )

        db.execSQL("ALTER TABLE `budget_cycles` ADD COLUMN `closedAt` INTEGER")
        db.execSQL("ALTER TABLE `budget_cycles` ADD COLUMN `closeReason` TEXT NOT NULL DEFAULT ''")
        db.execSQL("ALTER TABLE `budget_cycles` ADD COLUMN `rolloverFromCycleId` INTEGER")
        db.execSQL("ALTER TABLE `budget_cycles` ADD COLUMN `summaryJson` TEXT NOT NULL DEFAULT ''")

        db.execSQL("ALTER TABLE `day_plans` ADD COLUMN `startPlanCents` INTEGER NOT NULL DEFAULT 0")
        db.execSQL("ALTER TABLE `day_plans` ADD COLUMN `recalcCount` INTEGER NOT NULL DEFAULT 0")
        db.execSQL("ALTER TABLE `day_plans` ADD COLUMN `lastRecalcAt` INTEGER")
        db.execSQL("ALTER TABLE `day_plans` ADD COLUMN `lastRecalcReason` TEXT NOT NULL DEFAULT ''")
        db.execSQL("ALTER TABLE `day_plans` ADD COLUMN `baselineKind` TEXT NOT NULL DEFAULT 'DAY_START'")
        db.execSQL("UPDATE `day_plans` SET `startPlanCents` = `planCents`")

        db.execSQL("ALTER TABLE `import_batches` ADD COLUMN `fileName` TEXT NOT NULL DEFAULT ''")
        db.execSQL("ALTER TABLE `import_batches` ADD COLUMN `channel` TEXT NOT NULL DEFAULT ''")
        db.execSQL("ALTER TABLE `import_batches` ADD COLUMN `anchorAt` INTEGER")
        db.execSQL("ALTER TABLE `import_batches` ADD COLUMN `anchorBalanceCents` INTEGER")
        db.execSQL("ALTER TABLE `import_batches` ADD COLUMN `skippedCount` INTEGER NOT NULL DEFAULT 0")
        db.execSQL("ALTER TABLE `import_batches` ADD COLUMN `historicalCount` INTEGER NOT NULL DEFAULT 0")
        db.execSQL("ALTER TABLE `import_batches` ADD COLUMN `status` TEXT NOT NULL DEFAULT 'DONE'")
        db.execSQL("ALTER TABLE `import_batches` ADD COLUMN `appVersion` TEXT NOT NULL DEFAULT ''")

        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `transaction_revisions` (" +
                "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                "`txId` INTEGER NOT NULL, `seq` INTEGER NOT NULL, `at` INTEGER NOT NULL, " +
                "`kind` TEXT NOT NULL, `reason` TEXT NOT NULL, `beforeJson` TEXT NOT NULL, " +
                "`afterJson` TEXT NOT NULL, `impactJson` TEXT NOT NULL, `actor` TEXT NOT NULL)"
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_transaction_revisions_txId` ON `transaction_revisions` (`txId`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_transaction_revisions_txId_seq` ON `transaction_revisions` (`txId`, `seq`)")
    }
}
