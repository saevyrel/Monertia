package com.monertia.core.notification

import com.monertia.core.model.TxType

enum class CaptureSource { NOTIFICATION, SMS, IMPORT, MANUAL_SIMULATION }

/**
 * MessagingStyle 通知里的一条消息（仅用于提取文本，不参与身份哈希的独立字段）。
 * sender 可能为空（部分样式只给文本）；time 为系统消息时间（毫秒，可能为 0/null）。
 */
data class CapturedMessage(
    val sender: String? = null,
    val text: String,
    val time: Long? = null
) {
    fun displayText(): String =
        if (sender.isNullOrBlank()) text else "$sender：$text"
}

/**
 * 一次通知采集的原始输入。
 * notificationKey 是 Android StatusBarNotification.key（同一通知身份的稳定标识）；
 * SMS/导入/模拟没有系统 key，可使用合成 key，但必须与 source 一起参与身份判断。
 *
 * title/text 是主字段（采集端可传入已合并后的有效文本）；titleBig/bigText/summaryText/
 * textLines/messages 保存通知 extras 中的其余文本字段。解析器与身份层统一通过
 * [NotificationPayload] 合并去重，因此即使只填了 bigText/textLines 也能被正确解析；
 * 同一 notificationKey 下这些字段变化会改变 contentHash，从而触发 CONTENT_UPDATE。
 */
data class CapturedNotification(
    val packageName: String,
    val notificationKey: String?,
    val postTime: Long,
    val receivedAt: Long,
    val title: String,
    val text: String,
    val subText: String? = null,
    val channelHint: String? = null,
    val source: CaptureSource = CaptureSource.NOTIFICATION,
    /** Notification.EXTRA_TITLE_BIG（大标题/会话名）。 */
    val titleBig: String? = null,
    /** Notification.EXTRA_BIG_TEXT（BigTextStyle 展开正文）。 */
    val bigText: String? = null,
    /** Notification.EXTRA_SUMMARY_TEXT（摘要文本）。 */
    val summaryText: String? = null,
    /** Notification.EXTRA_TEXT_LINES（InboxStyle 多行文本）。 */
    val textLines: List<String> = emptyList(),
    /** Notification.EXTRA_MESSAGES（MessagingStyle 消息列表）。 */
    val messages: List<CapturedMessage> = emptyList()
)

enum class ParsedKind {
    /** 可产生/关联正式交易的支付、退款、还款、收入。 */
    TRANSACTION,
    /** 运营商充值确认等中性证据：可以佐证交易，但绝不独立产生收入/支出。 */
    NEUTRAL_EVIDENCE,
    /** 无金额的转账/红包/支付提示：必须进入待确认。 */
    PENDING_NO_AMOUNT,
    /**
     * 还款/账单提醒（如“本期应还 ¥1,000，将于 X 日自动扣款”“还款提醒”）。
     * 不是已完成还款，绝不入账；与 [IGNORED] 的营销、与 TRANSACTION 的还款成功严格区分。
     */
    REPAYMENT_REMINDER,
    /** 营销、反诈、聊天、物流等非交易通知。 */
    IGNORED,
    UNKNOWN
}

enum class DirectionHint { EXPENSE, INCOME, REFUND, REPAYMENT, TRANSFER, UNKNOWN }

enum class TxKindHint {
    CASH_EXPENSE,
    CREDIT_EXPENSE,
    INCOME,
    REFUND,
    REPAYMENT,
    TRANSFER,
    NONE
}

enum class EvidenceType {
    PAYMENT_CONFIRMATION,
    WALLET_DEBIT,
    BANK_DEBIT,
    BANK_SMS,
    CARRIER_TOPUP_CONFIRMATION,
    REFUND_CONFIRMATION,
    REPAYMENT_CONFIRMATION,
    /** 还款/账单提醒：只说明“将来要还”，不是已完成的还款。 */
    REPAYMENT_REMINDER,
    TRANSFER_PENDING,
    RED_PACKET,
    /** 零钱充值/提现/余额充值等本人账户间划转提示：只进入待确认，绝不产生收入/支出。 */
    SELF_TRANSFER_NOTICE,
    UNKNOWN
}

data class ParsedNotification(
    val kind: ParsedKind,
    val amountCents: Long? = null,
    val currency: String = "CNY",
    val directionHint: DirectionHint = DirectionHint.UNKNOWN,
    val txKindHint: TxKindHint = TxKindHint.NONE,
    val channel: String? = null,
    val merchant: String? = null,
    val counterparty: String? = null,
    val creditProduct: String? = null,
    val confidence: Int = 0,
    val reasons: List<String> = emptyList(),
    val evidenceType: EvidenceType = EvidenceType.UNKNOWN,
    val externalId: String? = null,
    val pendingKind: PendingKind? = null,
    /** 转账/红包是否已有明确的“已收款/已领取/已到账”语义；null=通知未说明，不能当作已到账。 */
    val claimed: Boolean? = null
) {
    val hasAmount: Boolean get() = amountCents != null && amountCents > 0
}

enum class NotificationRecordStatus {
    UNPROCESSED,
    LINKED,
    EVIDENCE_ONLY,
    PENDING,
    IGNORED,
    AMBIGUOUS,
    DUPLICATE
}

data class NotificationRecord(
    val id: Long = 0,
    val fingerprint: String,
    val contentHash: String,
    val deliveryKey: String,
    val notificationKey: String?,
    val packageName: String,
    val title: String,
    val text: String,
    val postTime: Long,
    val receivedAt: Long,
    val parse: ParsedNotification,
    val status: NotificationRecordStatus,
    val linkedTxId: Long? = null,
    val deliveryCount: Int = 1,
    val updateVersion: Int = 1,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis()
)

enum class TxSourceRole {
    WALLET,
    BANK_APP,
    BANK_SMS,
    CARRIER_CONFIRMATION,
    IMPORT_ROW,
    MANUAL,
    DUPLICATE_DELIVERY,
    CONTENT_UPDATE
}

data class TxSourceRecord(
    val id: Long = 0,
    val txId: Long,
    val role: TxSourceRole,
    val notificationId: Long? = null,
    val importRowId: String? = null,
    val matchConfidence: Int = 0,
    val linkedAt: Long = System.currentTimeMillis()
)

enum class IdentityDecision { DUPLICATE_DELIVERY, CONTENT_UPDATE, NEW_NOTIFICATION }

enum class IngestAction {
    LINK_TO_TX,
    CREATE_TRANSACTION,
    CREATE_PENDING,
    /** 把银行/钱包通知作为佐证附加到已有待确认（例如零钱充值对应的银行快捷支付通知）。 */
    ATTACH_EVIDENCE,
    /**
     * 把同一笔信用消费/还款的新来源（通知 ↔ 短信）作为佐证合并进已有的信用待确认
     * （自动发现、还款待确认、缺金额信用待确认），不新建第二笔待确认/交易。
     */
    ATTACH_CREDIT_EVIDENCE,
    IGNORE,
    AMBIGUOUS_PENDING
}

/**
 * 供匹配算法使用的交易快照。只包含匹配需要的字段，避免 core 依赖持久化结构。
 */
data class TxCandidate(
    val txId: Long,
    val amountCents: Long,
    val direction: DirectionHint,
    val type: TxType?,
    val merchant: String?,
    val occurredAt: Long,
    val channels: Set<String> = emptySet(),
    val roles: Set<String> = emptySet(),
    val hasBankSource: Boolean = false,
    val hasWalletSource: Boolean = false,
    val hasCarrierSource: Boolean = false,
    val sourceCount: Int = 0,
    /**
     * 该交易没有任何来源记录（tx_sources 为空）：手动记账 / 手动确认入账等。
     * 通知或短信在较短时间内到达时，按金额+方向+时间窗+商户兼容与它关联为佐证，避免重复入账。
     */
    val isManualEntry: Boolean = false,
    /** 信用消费/退款交易对应的信用账户（来自 fundingAccountId，供人工补录与信用产品匹配核对）。 */
    val creditAccountId: Long? = null
)

data class DecisionContext(
    val existingByDeliveryKey: NotificationRecord? = null,
    val existingByNotificationKey: NotificationRecord? = null,
    /**
     * 同一包名 + 相同内容 + 相同 postTime、但 notificationKey 不同的一条已存通知：
     * 属于同一条通知被系统/应用以不同 key 重发（两笔真实交易不可能同一毫秒 postTime 且内容完全相同），
     * 决策层按重复投递忽略。不同 postTime 的同内容通知仍按既有规则视为独立通知。
     */
    val existingSameContentSamePostTime: NotificationRecord? = null,
    val candidates: List<TxCandidate> = emptyList(),
    val existingPending: List<PendingEvent> = emptyList(),
    val now: Long
)

data class IngestDecision(
    val identity: IdentityDecision,
    val action: IngestAction,
    val targetTxId: Long? = null,
    /** ATTACH_EVIDENCE 的目标待确认事件 id（自证/银行佐证只附加证据，不新建交易）。 */
    val targetPendingId: Long? = null,
    val pendingKind: PendingKind? = null,
    val pendingStatus: PendingStatus? = null,
    val evidenceType: EvidenceType = EvidenceType.UNKNOWN,
    val sourceRole: TxSourceRole? = null,
    val duplicateOfNotificationId: Long? = null,
    val confidence: Int = 0,
    val reason: String = ""
)

// ---------------------------------------------------------------- Pending

enum class PendingKind {
    WECHAT_TRANSFER_PENDING,
    WECHAT_RED_PACKET,
    AMOUNT_MISSING_PAYMENT,
    AMOUNT_MISSING_INCOME,
    AMBIGUOUS_MATCH,
    SUSPECTED_DUPLICATE,
    /** 银行证据与暂定钱包扣款交易匹配，待用户确认实际扣款账户；不改金额/时间。 */
    FUNDING_RECLASS,
    /**
     * 本人银行卡 ↔ 钱包零钱/余额 的内部划转（零钱充值/提现/余额充值/转入零钱等）。
     * 绝不自动计入收入/支出；银行快捷支付通知只作为佐证附加到本待确认；用户确认后记为内部转账。
     */
    SELF_TRANSFER,
    /**
     * 自动发现：识别到信用产品消费（如“美团月付 ¥36.00”），但没有能唯一匹配的已有信用账户。
     * 用户确认一次（添加产品并记账 / 关联已有产品并记账）后写入产品映射，后续复用；
     * 不推断历史欠款，只记录确认的这一笔。
     */
    CREDIT_PRODUCT_DISCOVERY,
    /**
     * 还款成功，但目标信用账户无法唯一确定（缺少产品名、产品未知或多个相似账户）。
     * 待确认界面列出候选账户，由用户确认目标信用账户后入账；绝不盲配第一个。
     */
    CREDIT_REPAYMENT_PENDING
}

enum class PendingStatus {
    DETECTED,
    /** 收到转账/红包提示，但还不能确认资金已经到账；不改变余额和预算。 */
    WAITING_FOR_CLAIM,
    WAITING_FOR_AMOUNT,
    WAITING_FOR_CLASSIFICATION,
    READY_TO_CONFIRM,
    CONFIRMED,
    DISMISSED,
    EXPIRED
}

/** 待确认入账时用户选择的真实业务性质；与账本 TxType 解耦，避免把资金往来误当收入。 */
enum class PendingClassification {
    INCOME,
    EXPENSE,
    PERSONAL_TRANSFER,
    LOAN_REPAYMENT,
    REPAYMENT,
    INTERNAL_TRANSFER,
    REFUND
}

enum class AmountEvidenceSource { MANUAL, LATER_NOTIFICATION, BILL_IMPORT, ACCESSIBILITY }

data class AmountEvidence(
    val id: Long = 0,
    val pendingEventId: Long,
    val source: AmountEvidenceSource,
    val amountCents: Long? = null,
    val currency: String = "CNY",
    val confidence: Int = 0,
    val rawRef: String? = null,
    val createdAt: Long = System.currentTimeMillis()
)

data class PendingEvent(
    val id: Long = 0,
    val kind: PendingKind,
    val status: PendingStatus,
    val directionHint: DirectionHint = DirectionHint.UNKNOWN,
    val title: String = "",
    val text: String = "",
    val counterparty: String? = null,
    val sourcePackage: String = "",
    val notificationId: Long? = null,
    val occurredAt: Long,
    val discoveredAt: Long,
    val expiresAt: Long? = null,
    val knownAmountCents: Long? = null,
    val resolvedTxId: Long? = null,
    val lastEvidenceAt: Long? = null,
    val note: String = "",
    val claimedAt: Long? = null,
    val relatedTxId: Long? = null,
    val suggestedAccountId: Long? = null
)
