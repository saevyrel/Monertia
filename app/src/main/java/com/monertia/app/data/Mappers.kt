package com.monertia.app.data

import com.monertia.app.data.db.*
import com.monertia.core.model.*
import com.monertia.core.notification.*

fun AccountEntity.toDomain(): Account = Account(
    id = id, name = name,
    kind = enumOrDefault(kind, AccountKind.CASH),
    accountType = accountType,
    includeInAvailable = includeInAvailable,
    currency = currency,
    archived = archived
)

fun BalanceSnapshotEntity.toDomain(): BalanceSnapshot = BalanceSnapshot(
    id = id, accountId = accountId, asOf = asOf, balanceCents = balanceCents,
    reason = enumOrDefault(reason, SnapshotReason.INITIAL), note = note, createdAt = createdAt
)

fun BalanceSnapshot.toEntity(): BalanceSnapshotEntity = BalanceSnapshotEntity(
    id = id, accountId = accountId, asOf = asOf, balanceCents = balanceCents,
    reason = reason.name, note = note, createdAt = createdAt
)

fun TransactionEntity.toDomain(postings: List<PostingEntity>, allocations: List<AllocationEntity>): LedgerTransaction =
    LedgerTransaction(
        id = id,
        type = enumOrDefault(type, TxType.EXPENSE_CASH),
        amountCents = amountCents,
        currency = currency,
        occurredAt = occurredAt,
        createdAt = createdAt,
        merchant = merchant,
        channel = channel,
        category = category,
        note = note,
        status = enumOrDefault(status, TxStatus.POSTED),
        reversedAt = reversedAt,
        reversalOfTxId = reversalOfTxId,
        refundOfTxId = refundOfTxId,
        replacesTxId = replacesTxId,
        source = enumOrDefault(source, TxSource.MANUAL),
        fundingAccountId = fundingAccountId,
        fundingStatus = enumOrDefault(fundingStatus, com.monertia.core.model.FundingStatus.UNKNOWN),
        prepaidAppliedCents = prepaidAppliedCents,
        historicalOnly = historicalOnly,
        editedAt = editedAt,
        revisionCount = revisionCount,
        postings = postings.map { it.toDomain() },
        allocations = allocations.map { it.toDomain() }
    )

fun LedgerTransaction.toEntity(): TransactionEntity = TransactionEntity(
    id = id, type = type.name, amountCents = amountCents, currency = currency,
    occurredAt = occurredAt, createdAt = createdAt, merchant = merchant, channel = channel,
    category = category, note = note, status = status.name, reversedAt = reversedAt,
    reversalOfTxId = reversalOfTxId, refundOfTxId = refundOfTxId,
    replacesTxId = replacesTxId, source = source.name,
    fundingAccountId = fundingAccountId, fundingStatus = fundingStatus.name,
    prepaidAppliedCents = prepaidAppliedCents,
    historicalOnly = historicalOnly, editedAt = editedAt, revisionCount = revisionCount
)

fun PostingEntity.toDomain(): Posting = Posting(
    id = id, txId = txId, accountId = accountId, amountCents = amountCents,
    role = enumOrDefault(role, PostingRole.CASH_LEG)
)

fun Posting.toEntity(): PostingEntity = PostingEntity(
    id = id, txId = txId, accountId = accountId, amountCents = amountCents, role = role.name
)

fun AllocationEntity.toDomain(): Allocation = Allocation(
    id = id, txId = txId, funding = enumOrDefault(funding, Funding.DAILY),
    amountCents = amountCents, fixedCostId = fixedCostId,
    emergencyEventId = emergencyEventId, note = note
)

fun Allocation.toEntity(): AllocationEntity = AllocationEntity(
    id = id, txId = txId, funding = funding.name, amountCents = amountCents,
    fixedCostId = fixedCostId, emergencyEventId = emergencyEventId, note = note
)

fun FixedCostEntity.toDomain(): FixedCost = FixedCost(
    id = id, cycleId = cycleId, name = name, plannedCents = plannedCents,
    dueAt = dueAt, paidAt = paidAt, paidTxId = paidTxId, actualPaidCents = actualPaidCents,
    paidCents = paidCents, status = enumOrDefault(status, FixedCostStatus.PLANNED),
    carriedFromId = carriedFromId, carriedToId = carriedToId, cancelledAt = cancelledAt,
    note = note, updatedAt = updatedAt
)

fun FixedCost.toEntity(): FixedCostEntity = FixedCostEntity(
    id = id, cycleId = cycleId, name = name, plannedCents = plannedCents,
    dueAt = dueAt, paidAt = paidAt, paidTxId = paidTxId, actualPaidCents = actualPaidCents,
    paidCents = paidCents, status = status.name, carriedFromId = carriedFromId,
    carriedToId = carriedToId, cancelledAt = cancelledAt, note = note, updatedAt = updatedAt
)

fun BudgetCycleEntity.toDomain(): BudgetCycle = BudgetCycle(
    id = id, startEpochDay = startEpochDay, endEpochDay = endEpochDay,
    status = enumOrDefault(status, BudgetCycleStatus.ACTIVE), createdAt = createdAt,
    closedAt = closedAt, closeReason = closeReason, rolloverFromCycleId = rolloverFromCycleId,
    summaryJson = summaryJson
)

fun BudgetCycle.toEntity(): BudgetCycleEntity = BudgetCycleEntity(
    id = id, startEpochDay = startEpochDay, endEpochDay = endEpochDay,
    status = status.name, createdAt = createdAt, closedAt = closedAt,
    closeReason = closeReason, rolloverFromCycleId = rolloverFromCycleId, summaryJson = summaryJson
)

fun DayPlanEntity.toDomain(): DayPlan = DayPlan(
    id = id, cycleId = cycleId, epochDay = epochDay, baselineAt = baselineAt,
    daysLeft = daysLeft, availableAtBaseline = availableAtBaseline,
    emergencyAtBaseline = emergencyAtBaseline, reserveAtBaseline = reserveAtBaseline,
    freeAtBaseline = freeAtBaseline, planCents = planCents, wasReset = wasReset, createdAt = createdAt
    , budgetPolicy = budgetPolicy, qRawAtBaselineCents = qRawAtBaselineCents,
    unallocatedAtBaselineCents = unallocatedAtBaselineCents, qAtBaselineCents = qAtBaselineCents,
    aPlanAtBaselineCents = aPlanAtBaselineCents, coverageDaysAtBaseline = coverageDaysAtBaseline,
    nextIncomeDateAtBaseline = nextIncomeDateAtBaseline,
    startPlanCents = startPlanCents, recalcCount = recalcCount, lastRecalcAt = lastRecalcAt,
    lastRecalcReason = lastRecalcReason, baselineKind = baselineKind
)

fun DayPlan.toEntity(): DayPlanEntity = DayPlanEntity(
    id = id, cycleId = cycleId, epochDay = epochDay, baselineAt = baselineAt,
    daysLeft = daysLeft, availableAtBaseline = availableAtBaseline,
    emergencyAtBaseline = emergencyAtBaseline, reserveAtBaseline = reserveAtBaseline,
    freeAtBaseline = freeAtBaseline, planCents = planCents, wasReset = wasReset, createdAt = createdAt,
    budgetPolicy = budgetPolicy, qRawAtBaselineCents = qRawAtBaselineCents,
    unallocatedAtBaselineCents = unallocatedAtBaselineCents, qAtBaselineCents = qAtBaselineCents,
    aPlanAtBaselineCents = aPlanAtBaselineCents, coverageDaysAtBaseline = coverageDaysAtBaseline,
    nextIncomeDateAtBaseline = nextIncomeDateAtBaseline,
    startPlanCents = startPlanCents, recalcCount = recalcCount, lastRecalcAt = lastRecalcAt,
    lastRecalcReason = lastRecalcReason, baselineKind = baselineKind
)

fun EmergencyFundEntity.toState(events: List<EmergencyEventEntity>): EmergencyState = EmergencyState(
    targetCents = targetCents,
    initialBalanceCents = initialBalanceCents,
    initialAt = initialAt,
    events = events.map { it.toDomain() }
)

fun EmergencyEventEntity.toDomain(): EmergencyEvent = EmergencyEvent(
    id = id, at = at, type = enumOrDefault(type, EmergencyEventType.ADJUST),
    amountCents = amountCents, txId = txId, note = note
)

fun EmergencyEvent.toEntity(): EmergencyEventEntity = EmergencyEventEntity(
    id = id, at = at, type = type.name, amountCents = amountCents, txId = txId, note = note
)

fun NotificationRecordEntity.toDomain(): NotificationRecord = NotificationRecord(
    id = id,
    fingerprint = fingerprint,
    contentHash = contentHash,
    deliveryKey = deliveryKey,
    notificationKey = notificationKey,
    packageName = packageName,
    title = title,
    text = text,
    postTime = postTime,
    receivedAt = receivedAt,
    parse = ParsedNotification(
        kind = enumOrDefault(parseKind, ParsedKind.UNKNOWN),
        amountCents = parseAmountCents,
        currency = parseCurrency,
        directionHint = enumOrDefault(directionHint, DirectionHint.UNKNOWN),
        txKindHint = enumOrDefault(txKindHint, TxKindHint.NONE),
        channel = parseChannel,
        merchant = parseMerchant,
        counterparty = parseCounterparty,
        creditProduct = parseCreditProduct,
        confidence = confidence,
        reasons = parseReasons.split("；").filter { it.isNotBlank() },
        evidenceType = enumOrDefault(evidenceType, EvidenceType.UNKNOWN),
        externalId = externalId,
        pendingKind = pendingKind?.let { runCatching { PendingKind.valueOf(it) }.getOrNull() }
    ),
    status = enumOrDefault(status, NotificationRecordStatus.UNPROCESSED),
    linkedTxId = linkedTxId,
    deliveryCount = deliveryCount,
    updateVersion = updateVersion,
    createdAt = createdAt,
    updatedAt = updatedAt
)

fun NotificationRecord.toEntity(parserVersion: String = "m1-1"): NotificationRecordEntity = NotificationRecordEntity(
    id = id,
    fingerprint = fingerprint,
    contentHash = contentHash,
    deliveryKey = deliveryKey,
    notificationKey = notificationKey,
    packageName = packageName,
    title = title,
    text = text,
    postTime = postTime,
    receivedAt = receivedAt,
    parseKind = parse.kind.name,
    parseAmountCents = parse.amountCents,
    parseCurrency = parse.currency,
    directionHint = parse.directionHint.name,
    txKindHint = parse.txKindHint.name,
    parseChannel = parse.channel,
    parseMerchant = parse.merchant,
    parseCounterparty = parse.counterparty,
    parseCreditProduct = parse.creditProduct,
    confidence = parse.confidence,
    parseReasons = parse.reasons.joinToString("；"),
    evidenceType = parse.evidenceType.name,
    externalId = parse.externalId,
    pendingKind = parse.pendingKind?.name,
    status = status.name,
    linkedTxId = linkedTxId,
    deliveryCount = deliveryCount,
    updateVersion = updateVersion,
    parserVersion = parserVersion,
    createdAt = createdAt,
    updatedAt = updatedAt
)

fun PendingEventEntity.toDomain(): PendingEvent = PendingEvent(
    id = id, kind = enumOrDefault(kind, PendingKind.AMOUNT_MISSING_PAYMENT),
    status = enumOrDefault(status, PendingStatus.DETECTED),
    directionHint = enumOrDefault(directionHint, DirectionHint.UNKNOWN),
    title = title, text = text, counterparty = counterparty, sourcePackage = sourcePackage,
    notificationId = notificationId, occurredAt = occurredAt, discoveredAt = discoveredAt,
    expiresAt = expiresAt, knownAmountCents = knownAmountCents,
    resolvedTxId = resolvedTxId, lastEvidenceAt = lastEvidenceAt, note = note,
    claimedAt = claimedAt, relatedTxId = relatedTxId, suggestedAccountId = suggestedAccountId
)

fun PendingEvent.toEntity(): PendingEventEntity = PendingEventEntity(
    id = id, kind = kind.name, status = status.name, directionHint = directionHint.name,
    title = title, text = text, counterparty = counterparty, sourcePackage = sourcePackage,
    notificationId = notificationId, occurredAt = occurredAt, discoveredAt = discoveredAt,
    expiresAt = expiresAt, knownAmountCents = knownAmountCents,
    resolvedTxId = resolvedTxId, lastEvidenceAt = lastEvidenceAt, note = note,
    claimedAt = claimedAt, relatedTxId = relatedTxId, suggestedAccountId = suggestedAccountId
)

fun AmountEvidenceEntity.toDomain(): AmountEvidence = AmountEvidence(
    id = id, pendingEventId = pendingEventId,
    source = enumOrDefault(source, AmountEvidenceSource.MANUAL),
    amountCents = amountCents, currency = currency, confidence = confidence,
    rawRef = rawRef, createdAt = createdAt
)

fun AmountEvidence.toEntity(): AmountEvidenceEntity = AmountEvidenceEntity(
    id = id, pendingEventId = pendingEventId, source = source.name,
    amountCents = amountCents, currency = currency, confidence = confidence,
    rawRef = rawRef, createdAt = createdAt
)

fun TxSourceEntity.toDomain(): TxSourceRecord = TxSourceRecord(
    id = id, txId = txId, role = enumOrDefault(role, TxSourceRole.MANUAL),
    notificationId = notificationId, importRowId = importRowId,
    matchConfidence = matchConfidence, linkedAt = linkedAt
)

fun TxSourceRecord.toEntity(): TxSourceEntity = TxSourceEntity(
    id = id, txId = txId, role = role.name, notificationId = notificationId,
    importRowId = importRowId, matchConfidence = matchConfidence, linkedAt = linkedAt
)

fun AuditEventEntity.toDomain(): AuditEvent = AuditEvent(
    id = id, at = at, action = enumOrDefault(action, AuditAction.CONFIG_CHANGE),
    entityType = entityType, entityId = entityId, detail = detail, actor = actor
)

fun AuditEvent.toEntity(): AuditEventEntity = AuditEventEntity(
    id = id, at = at, action = action.name, entityType = entityType,
    entityId = entityId, detail = detail, actor = actor
)

// ------------------------------------------------------------- M2 信用表映射

fun CreditProfileEntity.toDomain(): CreditProfile = CreditProfile(
    id = id, accountId = accountId,
    productType = enumOrDefault(productType, CreditProductType.CUSTOM),
    displayName = displayName, statementDay = statementDay, repaymentDay = repaymentDay,
    repaymentRule = repaymentRule,
    currentDueCents = currentDueCents,
    currentDueEpochDay = currentDueEpochDay,
    legacy = legacy, note = note, createdAt = createdAt, updatedAt = updatedAt
)

fun CreditProfile.toEntity(): CreditProfileEntity = CreditProfileEntity(
    id = id, accountId = accountId, productType = productType.name, displayName = displayName,
    statementDay = statementDay, repaymentDay = repaymentDay, legacy = legacy, note = note,
    repaymentRule = repaymentRule,
    currentDueCents = currentDueCents,
    currentDueEpochDay = currentDueEpochDay,
    createdAt = createdAt, updatedAt = updatedAt
)

fun CreditBillEntity.toDomain(): CreditBill = CreditBill(
    id = id, creditAccountId = creditAccountId, billDate = billDate, dueDate = dueDate,
    billAmountCents = billAmountCents, paidCents = paidCents, paidAt = paidAt,
    status = enumOrDefault(status, CreditBillStatus.OPEN), voidedAt = voidedAt,
    voidReason = voidReason, note = note, createdAt = createdAt, updatedAt = updatedAt
)

fun CreditBill.toEntity(): CreditBillEntity = CreditBillEntity(
    id = id, creditAccountId = creditAccountId, billDate = billDate, dueDate = dueDate,
    billAmountCents = billAmountCents, paidCents = paidCents, paidAt = paidAt,
    status = status.name, voidedAt = voidedAt, voidReason = voidReason, note = note,
    createdAt = createdAt, updatedAt = updatedAt
)

fun CreditInstallmentPlanEntity.toDomain(): CreditInstallmentPlan = CreditInstallmentPlan(
    id = id, creditAccountId = creditAccountId, purchaseTxId = purchaseTxId, title = title,
    principalCents = principalCents, feeTotalCents = feeTotalCents,
    prepaidAppliedCents = prepaidAppliedCents, totalDueCents = totalDueCents,
    totalPeriods = totalPeriods, startEpochDay = startEpochDay, legacy = legacy,
    status = enumOrDefault(status, InstallmentPlanStatus.ACTIVE), voidedAt = voidedAt,
    voidReason = voidReason, note = note, createdAt = createdAt, updatedAt = updatedAt
)

fun CreditInstallmentPlan.toEntity(): CreditInstallmentPlanEntity = CreditInstallmentPlanEntity(
    id = id, creditAccountId = creditAccountId, purchaseTxId = purchaseTxId, title = title,
    principalCents = principalCents, feeTotalCents = feeTotalCents,
    prepaidAppliedCents = prepaidAppliedCents, totalDueCents = totalDueCents,
    totalPeriods = totalPeriods, startEpochDay = startEpochDay, legacy = legacy,
    status = status.name, voidedAt = voidedAt, voidReason = voidReason, note = note,
    createdAt = createdAt, updatedAt = updatedAt
)

fun CreditInstallmentPeriodEntity.toDomain(): CreditInstallmentPeriod = CreditInstallmentPeriod(
    id = id, planId = planId, creditAccountId = creditAccountId, periodIndex = periodIndex,
    dueDate = dueDate, totalDueCents = totalDueCents, paidCents = paidCents, paidAt = paidAt,
    includedInBillId = includedInBillId,
    status = enumOrDefault(status, InstallmentPeriodStatus.PENDING),
    voidedAt = voidedAt, createdAt = createdAt, updatedAt = updatedAt
)

fun CreditInstallmentPeriod.toEntity(): CreditInstallmentPeriodEntity = CreditInstallmentPeriodEntity(
    id = id, planId = planId, creditAccountId = creditAccountId, periodIndex = periodIndex,
    dueDate = dueDate, totalDueCents = totalDueCents, paidCents = paidCents, paidAt = paidAt,
    includedInBillId = includedInBillId, status = status.name, voidedAt = voidedAt,
    createdAt = createdAt, updatedAt = updatedAt
)

fun CreditRepaymentAllocationEntity.toDomain(): CreditRepaymentAllocation = CreditRepaymentAllocation(
    id = id, txId = txId, billId = billId, periodId = periodId, amountCents = amountCents,
    kind = enumOrDefault(kind, RepaymentAllocationKind.UNALLOCATED),
    status = enumOrDefault(status, CreditRecordStatus.ACTIVE),
    reversedAt = reversedAt, allocatedAt = allocatedAt, createdAt = createdAt
)

fun CreditRepaymentAllocation.toEntity(): CreditRepaymentAllocationEntity = CreditRepaymentAllocationEntity(
    id = id, txId = txId, billId = billId, periodId = periodId, amountCents = amountCents,
    kind = kind.name, status = status.name, reversedAt = reversedAt,
    allocatedAt = allocatedAt, createdAt = createdAt
)

fun CreditBillItemEntity.toDomain(): CreditBillItem = CreditBillItem(
    id = id, billId = billId, txId = txId, amountCents = amountCents,
    status = enumOrDefault(status, CreditRecordStatus.ACTIVE),
    removedAt = removedAt, createdAt = createdAt
)

fun CreditBillItem.toEntity(): CreditBillItemEntity = CreditBillItemEntity(
    id = id, billId = billId, txId = txId, amountCents = amountCents,
    status = status.name, removedAt = removedAt, createdAt = createdAt
)

fun CreditPlanFeeLinkEntity.toDomain(): CreditPlanFeeLink = CreditPlanFeeLink(
    id = id, planId = planId, txId = txId, amountCents = amountCents,
    status = enumOrDefault(status, CreditRecordStatus.ACTIVE), createdAt = createdAt
)

fun CreditPlanFeeLink.toEntity(): CreditPlanFeeLinkEntity = CreditPlanFeeLinkEntity(
    id = id, planId = planId, txId = txId, amountCents = amountCents,
    status = status.name, createdAt = createdAt
)

fun CreditObligationAdjustmentEntity.toDomain(): CreditObligationAdjustment = CreditObligationAdjustment(
    id = id, creditAccountId = creditAccountId, planId = planId, billId = billId,
    periodId = periodId, kind = enumOrDefault(kind, ObligationAdjustmentKind.UNALLOCATED_REFUND),
    amountCents = amountCents, refundTxId = refundTxId,
    status = enumOrDefault(status, CreditRecordStatus.ACTIVE),
    reversedAt = reversedAt, note = note, createdAt = createdAt
)

fun CreditObligationAdjustment.toEntity(): CreditObligationAdjustmentEntity = CreditObligationAdjustmentEntity(
    id = id, creditAccountId = creditAccountId, planId = planId, billId = billId,
    periodId = periodId, kind = kind.name, amountCents = amountCents, refundTxId = refundTxId,
    status = status.name, reversedAt = reversedAt, note = note, createdAt = createdAt
)

fun DayPlanHistoryEntity.toDomain(): DayPlan = DayPlan(
    id = originalPlanId, cycleId = cycleId, epochDay = epochDay, baselineAt = baselineAt,
    daysLeft = daysLeft, availableAtBaseline = availableAtBaseline,
    emergencyAtBaseline = emergencyAtBaseline, reserveAtBaseline = reserveAtBaseline,
    freeAtBaseline = freeAtBaseline, planCents = planCents, wasReset = wasReset,
    budgetPolicy = budgetPolicy, qRawAtBaselineCents = qRawAtBaselineCents,
    unallocatedAtBaselineCents = unallocatedAtBaselineCents, qAtBaselineCents = qAtBaselineCents,
    aPlanAtBaselineCents = aPlanAtBaselineCents,
    coverageDaysAtBaseline = coverageDaysAtBaseline,
    nextIncomeDateAtBaseline = nextIncomeDateAtBaseline, createdAt = archivedAt
)

private inline fun <reified T : Enum<T>> enumOrDefault(name: String?, default: T): T =
    if (name == null) default else runCatching { enumValueOf<T>(name) }.getOrDefault(default)
