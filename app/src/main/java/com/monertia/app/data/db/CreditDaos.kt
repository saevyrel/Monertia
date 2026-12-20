package com.monertia.app.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

@Dao
interface CreditProfileDao {
    @Insert
    suspend fun insert(profile: CreditProfileEntity): Long

    @Update
    suspend fun update(profile: CreditProfileEntity)

    @Query("SELECT * FROM credit_profiles ORDER BY id")
    suspend fun getAll(): List<CreditProfileEntity>

    @Query("SELECT * FROM credit_profiles WHERE accountId = :accountId LIMIT 1")
    suspend fun getByAccount(accountId: Long): CreditProfileEntity?
}

@Dao
interface CreditBillDao {
    @Insert
    suspend fun insert(bill: CreditBillEntity): Long

    @Update
    suspend fun update(bill: CreditBillEntity)

    @Query("SELECT * FROM credit_bills ORDER BY dueDate, id")
    suspend fun getAll(): List<CreditBillEntity>

    @Query("SELECT * FROM credit_bills WHERE id = :id")
    suspend fun getById(id: Long): CreditBillEntity?

    @Query("SELECT * FROM credit_bills WHERE creditAccountId = :accountId ORDER BY dueDate, id")
    suspend fun getByAccount(accountId: Long): List<CreditBillEntity>
}

@Dao
interface CreditPlanDao {
    @Insert
    suspend fun insert(plan: CreditInstallmentPlanEntity): Long

    @Update
    suspend fun update(plan: CreditInstallmentPlanEntity)

    @Query("SELECT * FROM credit_installment_plans ORDER BY id")
    suspend fun getAll(): List<CreditInstallmentPlanEntity>

    @Query("SELECT * FROM credit_installment_plans WHERE id = :id")
    suspend fun getById(id: Long): CreditInstallmentPlanEntity?

    @Query("SELECT * FROM credit_installment_plans WHERE purchaseTxId = :txId LIMIT 1")
    suspend fun getByPurchaseTx(txId: Long): CreditInstallmentPlanEntity?

    @Query("SELECT * FROM credit_installment_plans WHERE creditAccountId = :accountId ORDER BY id DESC")
    suspend fun getByAccount(accountId: Long): List<CreditInstallmentPlanEntity>
}

@Dao
interface CreditPeriodDao {
    @Insert
    suspend fun insert(period: CreditInstallmentPeriodEntity): Long

    @Insert
    suspend fun insertAll(periods: List<CreditInstallmentPeriodEntity>): List<Long>

    @Update
    suspend fun update(period: CreditInstallmentPeriodEntity)

    @Query("SELECT * FROM credit_installment_periods ORDER BY planId, periodIndex")
    suspend fun getAll(): List<CreditInstallmentPeriodEntity>

    @Query("SELECT * FROM credit_installment_periods WHERE id = :id")
    suspend fun getById(id: Long): CreditInstallmentPeriodEntity?

    @Query("SELECT * FROM credit_installment_periods WHERE planId = :planId ORDER BY periodIndex")
    suspend fun getByPlan(planId: Long): List<CreditInstallmentPeriodEntity>

    @Query("SELECT * FROM credit_installment_periods WHERE includedInBillId = :billId ORDER BY planId, periodIndex")
    suspend fun getByBill(billId: Long): List<CreditInstallmentPeriodEntity>
}

@Dao
interface CreditAllocationDao {
    @Insert
    suspend fun insert(allocation: CreditRepaymentAllocationEntity): Long

    @Insert
    suspend fun insertAll(allocations: List<CreditRepaymentAllocationEntity>): List<Long>

    @Update
    suspend fun update(allocation: CreditRepaymentAllocationEntity)

    @Query("SELECT * FROM credit_repayment_allocations ORDER BY id")
    suspend fun getAll(): List<CreditRepaymentAllocationEntity>

    @Query("SELECT * FROM credit_repayment_allocations WHERE txId = :txId ORDER BY id")
    suspend fun getByTx(txId: Long): List<CreditRepaymentAllocationEntity>

    @Query("SELECT * FROM credit_repayment_allocations WHERE status = 'ACTIVE' ORDER BY id")
    suspend fun getActive(): List<CreditRepaymentAllocationEntity>
}

@Dao
interface CreditBillItemDao {
    @Insert
    suspend fun insert(item: CreditBillItemEntity): Long

    @Insert
    suspend fun insertAll(items: List<CreditBillItemEntity>): List<Long>

    @Update
    suspend fun update(item: CreditBillItemEntity)

    @Query("SELECT * FROM credit_bill_items ORDER BY id")
    suspend fun getAll(): List<CreditBillItemEntity>

    @Query("SELECT * FROM credit_bill_items WHERE id = :id")
    suspend fun getById(id: Long): CreditBillItemEntity?

    @Query("SELECT * FROM credit_bill_items WHERE billId = :billId ORDER BY id")
    suspend fun getByBill(billId: Long): List<CreditBillItemEntity>

    @Query("SELECT * FROM credit_bill_items WHERE txId = :txId AND status = 'ACTIVE' LIMIT 1")
    suspend fun getActiveByTx(txId: Long): CreditBillItemEntity?
}

@Dao
interface CreditFeeLinkDao {
    @Insert
    suspend fun insert(link: CreditPlanFeeLinkEntity): Long

    @Update
    suspend fun update(link: CreditPlanFeeLinkEntity)

    @Query("SELECT * FROM credit_plan_fee_links ORDER BY id")
    suspend fun getAll(): List<CreditPlanFeeLinkEntity>

    @Query("SELECT * FROM credit_plan_fee_links WHERE planId = :planId ORDER BY id")
    suspend fun getByPlan(planId: Long): List<CreditPlanFeeLinkEntity>

    @Query("SELECT * FROM credit_plan_fee_links WHERE txId = :txId LIMIT 1")
    suspend fun getByTx(txId: Long): CreditPlanFeeLinkEntity?
}

@Dao
interface CreditAdjustmentDao {
    @Insert
    suspend fun insert(adjustment: CreditObligationAdjustmentEntity): Long

    @Insert
    suspend fun insertAll(adjustments: List<CreditObligationAdjustmentEntity>): List<Long>

    @Update
    suspend fun update(adjustment: CreditObligationAdjustmentEntity)

    @Query("SELECT * FROM credit_obligation_adjustments ORDER BY id")
    suspend fun getAll(): List<CreditObligationAdjustmentEntity>

    @Query("SELECT * FROM credit_obligation_adjustments WHERE id = :id")
    suspend fun getById(id: Long): CreditObligationAdjustmentEntity?

    @Query("SELECT * FROM credit_obligation_adjustments WHERE status = 'ACTIVE' ORDER BY id")
    suspend fun getActive(): List<CreditObligationAdjustmentEntity>

    @Query("SELECT * FROM credit_obligation_adjustments WHERE refundTxId = :txId ORDER BY id")
    suspend fun getByRefundTx(txId: Long): List<CreditObligationAdjustmentEntity>

    @Query("SELECT * FROM credit_obligation_adjustments WHERE billId = :billId ORDER BY id")
    suspend fun getByBill(billId: Long): List<CreditObligationAdjustmentEntity>

    @Query("SELECT * FROM credit_obligation_adjustments WHERE periodId = :periodId ORDER BY id")
    suspend fun getByPeriod(periodId: Long): List<CreditObligationAdjustmentEntity>

    @Query("SELECT * FROM credit_obligation_adjustments WHERE planId = :planId ORDER BY id")
    suspend fun getByPlan(planId: Long): List<CreditObligationAdjustmentEntity>
}

@Dao
interface DayPlanHistoryDao {
    @Insert
    suspend fun insertAll(history: List<DayPlanHistoryEntity>)

    @Query("SELECT * FROM day_plan_history ORDER BY epochDay DESC, id DESC")
    suspend fun getAll(): List<DayPlanHistoryEntity>

    @Query("SELECT COUNT(*) FROM day_plan_history")
    suspend fun count(): Int
}
