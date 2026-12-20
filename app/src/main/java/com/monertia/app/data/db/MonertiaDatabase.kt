package com.monertia.app.data.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [
        AccountEntity::class,
        BalanceSnapshotEntity::class,
        TransactionEntity::class,
        PostingEntity::class,
        AllocationEntity::class,
        FixedCostEntity::class,
        BudgetCycleEntity::class,
        DayPlanEntity::class,
        EmergencyFundEntity::class,
        EmergencyEventEntity::class,
        NotificationRecordEntity::class,
        TxSourceEntity::class,
        PendingEventEntity::class,
        AmountEvidenceEntity::class,
        ExternalRefEntity::class,
        AuditEventEntity::class,
        ImportBatchEntity::class,
        AppMetaEntity::class,
        CreditProfileEntity::class,
        CreditBillEntity::class,
        CreditInstallmentPlanEntity::class,
        CreditInstallmentPeriodEntity::class,
        CreditRepaymentAllocationEntity::class,
        CreditBillItemEntity::class,
        CreditPlanFeeLinkEntity::class,
        CreditObligationAdjustmentEntity::class,
        DayPlanHistoryEntity::class,
        TransactionRevisionEntity::class
    ],
    version = 7,
    exportSchema = true
)
abstract class MonertiaDatabase : RoomDatabase() {
    abstract fun accountDao(): AccountDao
    abstract fun snapshotDao(): SnapshotDao
    abstract fun transactionDao(): TransactionDao
    abstract fun fixedCostDao(): FixedCostDao
    abstract fun cycleDao(): CycleDao
    abstract fun dayPlanDao(): DayPlanDao
    abstract fun emergencyDao(): EmergencyDao
    abstract fun notificationDao(): NotificationDao
    abstract fun txSourceDao(): TxSourceDao
    abstract fun pendingDao(): PendingDao
    abstract fun externalRefDao(): ExternalRefDao
    abstract fun auditDao(): AuditDao
    abstract fun importBatchDao(): ImportBatchDao
    abstract fun appMetaDao(): AppMetaDao
    abstract fun creditProfileDao(): CreditProfileDao
    abstract fun creditBillDao(): CreditBillDao
    abstract fun creditPlanDao(): CreditPlanDao
    abstract fun creditPeriodDao(): CreditPeriodDao
    abstract fun creditAllocationDao(): CreditAllocationDao
    abstract fun creditBillItemDao(): CreditBillItemDao
    abstract fun creditFeeLinkDao(): CreditFeeLinkDao
    abstract fun creditAdjustmentDao(): CreditAdjustmentDao
    abstract fun dayPlanHistoryDao(): DayPlanHistoryDao
    abstract fun transactionRevisionDao(): TransactionRevisionDao

    companion object {
        /** 当前 Schema 版本；关于/诊断页从这里读取，不硬编码。 */
        const val SCHEMA_VERSION = 7
        /** v1 -> v2：新增导入批次表；历史数据不删除、余额快照不覆盖。 */
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `import_batches` (" +
                        "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                        "`sourceSystem` TEXT NOT NULL, " +
                        "`batchRef` TEXT NOT NULL, " +
                        "`rowCount` INTEGER NOT NULL, " +
                        "`importedCount` INTEGER NOT NULL, " +
                        "`duplicateCount` INTEGER NOT NULL, " +
                        "`createdAt` INTEGER NOT NULL)"
                )
                db.execSQL(
                    "CREATE UNIQUE INDEX IF NOT EXISTS `index_import_batches_sourceSystem_batchRef` " +
                        "ON `import_batches` (`sourceSystem`, `batchRef`)"
                )
            }
        }

        /** v2 -> v3：待确认事件补充已解析金额（可空）；不重建表，历史待确认事件保留。 */
        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // 开发期 v2 曾以新实体建库，列可能已存在；迁移必须幂等，不能因重复列导致升级失败。
                var hasColumn = false
                db.query("PRAGMA table_info(`pending_events`)").use { cursor ->
                    val nameIndex = cursor.getColumnIndexOrThrow("name")
                    while (cursor.moveToNext()) {
                        if (cursor.getString(nameIndex) == "knownAmountCents") {
                            hasColumn = true
                            break
                        }
                    }
                }
                if (!hasColumn) {
                    db.execSQL("ALTER TABLE `pending_events` ADD COLUMN `knownAmountCents` INTEGER")
                }
            }
        }

        /**
         * v3 -> v4（第一批 C1+C2 专用）：
         * - 新增 app_meta（独立 onboarding / 默认账户 / 信用资料完整性）。
         * - accounts 增加展示类型 accountType，并按既有账户名回填。
         * - 既有账户/交易/快照/计划一律不动；旧信用数据标记 LEGACY，等待用户确认或估算。
         */
        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `app_meta` (" +
                        "`key` TEXT NOT NULL, `value` TEXT NOT NULL, PRIMARY KEY(`key`))"
                )
                db.execSQL(
                    "ALTER TABLE `accounts` ADD COLUMN `accountType` TEXT NOT NULL DEFAULT 'OTHER'"
                )
                db.execSQL(
                    "UPDATE `accounts` SET `accountType` = CASE " +
                        "WHEN `name` = '微信零钱' THEN 'WECHAT' " +
                        "WHEN `name` = '支付宝余额' THEN 'ALIPAY' " +
                        "WHEN `name` = '银行卡' THEN 'BANK' " +
                        "WHEN `name` = '现金' THEN 'CASH' " +
                        "WHEN `kind` = 'CREDIT' THEN 'CREDIT' " +
                        "ELSE 'OTHER' END"
                )
                // 既有数据视为已完成 onboarding；信用资料未知/历史遗留，不能默认无负债。
                db.execSQL(
                    "INSERT OR IGNORE INTO `app_meta`(`key`,`value`) " +
                        "SELECT 'onboarding_completed','true' WHERE " +
                        "EXISTS(SELECT 1 FROM `accounts`) OR EXISTS(SELECT 1 FROM `budget_cycles`)"
                )
                db.execSQL(
                    "INSERT OR IGNORE INTO `app_meta`(`key`,`value`) " +
                        "SELECT 'credit_completeness','LEGACY' WHERE EXISTS(SELECT 1 FROM `accounts` WHERE `kind`='CREDIT')"
                )
                db.execSQL(
                    "INSERT OR IGNORE INTO `app_meta`(`key`,`value`) " +
                        "SELECT 'credit_completeness','UNKNOWN' WHERE NOT EXISTS(" +
                        "SELECT 1 FROM `app_meta` WHERE `key`='credit_completeness')"
                )
            }
        }

        /** v4 -> v5：新增信用表、M2 字段、旧计划归档、信用资料与完整性映射；v1 由运行时 guard 阻止。 */
        val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                MigrationsV5.migrate(db, System.currentTimeMillis())
            }
        }

        /** v5 -> v6：M3 修订/历史导入/周期/固定/日计划/导入批次/归档字段与索引；只加不删。 */
        val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                MigrationsV6.migrate(db, System.currentTimeMillis())
            }
        }

        /** v6 -> v7：M6 普通月付规则与期初本期应还字段；只加列，不改旧数据。 */
        val MIGRATION_6_7 = object : Migration(6, 7) {
            override fun migrate(db: SupportSQLiteDatabase) {
                MigrationsV7.migrate(db, System.currentTimeMillis())
            }
        }

        fun build(context: Context): MonertiaDatabase = Room.databaseBuilder(
            context.applicationContext,
            MonertiaDatabase::class.java,
            "monertia.db"
        )
            .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7)
            .build()
    }
}
