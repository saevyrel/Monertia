package com.monertia.app.data.db

import androidx.sqlite.db.SupportSQLiteDatabase

/**
 * v6 -> v7（M6）：普通月付规则与期初本期应还。
 * 只加列，不改旧表数据；旧信用产品默认“暂不设置”，不补造日期/账单。
 */
object MigrationsV7 {
    fun migrate(db: SupportSQLiteDatabase, now: Long) {
        db.execSQL("ALTER TABLE `credit_profiles` ADD COLUMN `repaymentRule` TEXT NOT NULL DEFAULT 'UNSET'")
        db.execSQL("ALTER TABLE `credit_profiles` ADD COLUMN `currentDueCents` INTEGER")
        db.execSQL("ALTER TABLE `credit_profiles` ADD COLUMN `currentDueEpochDay` INTEGER")
    }
}
