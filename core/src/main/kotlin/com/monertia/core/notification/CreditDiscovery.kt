package com.monertia.core.notification

import java.net.URLDecoder
import java.net.URLEncoder

/**
 * 信用产品线索、账户匹配与“自动发现”待确认元数据（纯函数，无 Android / 数据库依赖）。
 *
 * 设计目标（M6 自动发现）：
 * 1) 解析器只负责从通知/短信文本里提取“产品线索”（如 京东白条 / 白条 / 花呗 / 美团月付），
 *    不猜测用户到底有几个信用账户；
 * 2) 账户匹配在这里按“产品线索 + 已确认映射 + 现有信用账户名”做保守匹配：
 *    - 已确认映射（用户点过一次“关联/添加并记账”）优先复用；
 *    - 否则列出所有相似账户（精确/别名/包含），只有一个候选才算唯一匹配；
 *    - 多个相似账户（如“京东白条”和“白条”同时存在）返回 [CreditAccountMatch.Ambiguous]，
 *      绝不取第一个，由待确认界面列出候选让用户确认；
 *    - 没有产品线索时不做任何自动匹配（即使只有一个信用账户也不盲配）。
 * 3) 自动发现待确认的附加信息（产品、候选账户、已合并来源、角色）编码进 PendingEvent.note
 *    的 `M6CREDIT:` 前缀字段，避免新增数据库列与迁移；旧格式 note（“信用产品：X”）仍兼容读取。
 */
object CreditProductCatalog {

    /** 已知信用产品：key 为归一化后的产品键；aliases 为文本/账户名里可能出现的写法。 */
    private data class Spec(val key: String, val aliases: List<String>)

    private val SPECS = listOf(
        Spec("美团月付", listOf("美团月付")),
        Spec("抖音月付", listOf("抖音月付")),
        Spec("京东白条", listOf("京东白条", "白条")),
        Spec("花呗", listOf("花呗", "支付宝花呗")),
        Spec("微信分付", listOf("微信分付", "分付")),
        Spec("京东金条", listOf("京东金条", "金条")),
        Spec("信用购", listOf("信用购")),
        Spec("分期乐", listOf("分期乐")),
        Spec("先用后付", listOf("先用后付")),
        Spec("月付", listOf("月付"))
    )

    /** 文本里可按出现顺序直接命中的写法（具体产品在前，泛称“月付”在后）。 */
    private val RAW_HINTS = listOf(
        "京东白条", "美团月付", "抖音月付", "花呗", "微信分付", "京东金条",
        "白条", "分付", "金条", "信用购", "分期乐", "先用后付", "月付"
    )

    private val WHITESPACE = Regex("[\\s\\u3000\\u00A0]+")

    fun normalize(input: String): String = input.replace(WHITESPACE, "").lowercase()

    /**
     * 从通知/短信文本中提取产品线索（展示名）。
     * 支持“京东白条”“白条”“花呗”“美团月付”“抖音月付”“微信分付”“分付”“京东金条”
     * “信用购”“分期乐”“先用后付”，以及品牌与“月付/白条/金条”分开写的文本。
     * 没有品牌、只说“月付”时返回泛称“月付”，由账户匹配层结合已有账户判断，不猜测品牌。
     */
    fun detect(raw: String): String? {
        if (raw.isEmpty()) return null
        if (raw.contains("京东") && raw.contains("白条")) return "京东白条"
        if (raw.contains("京东") && raw.contains("金条")) return "京东金条"
        if (raw.contains("美团") && raw.contains("月付")) return "美团月付"
        if (raw.contains("抖音") && raw.contains("月付")) return "抖音月付"
        return RAW_HINTS.firstOrNull { raw.contains(it) }
    }

    /** 产品键：把“白条/京东白条”“分付/微信分付”等归到同一键，供持久化映射与匹配使用。 */
    fun productKey(hint: String?): String? {
        val raw = hint?.trim().orEmpty()
        if (raw.isEmpty()) return null
        val n = normalize(raw)
        // 精确命中 key 或别名优先（避免泛称“月付”被“美团月付”的包含关系吞掉）
        SPECS.firstOrNull { spec ->
            normalize(spec.key) == n || spec.aliases.any { normalize(it) == n }
        }?.let { return it.key }
        // 其次按包含关系命中具体产品（泛称“月付”不参与包含，避免把任意“xx月付”都归到月付）
        SPECS.firstOrNull { spec ->
            spec.key != "月付" && (n.contains(normalize(spec.key)) || normalize(spec.key).contains(n))
        }?.let { return it.key }
        return n
    }

    fun aliases(hint: String?): List<String> {
        val key = productKey(hint) ?: return emptyList()
        val spec = SPECS.firstOrNull { it.key == key }
        val out = mutableListOf(key)
        spec?.aliases?.forEach { if (it !in out) out.add(it) }
        return out
    }

    /** 用于新建账户的默认展示名：保留文本里的原始写法（如“白条”），未知线索原样返回。 */
    fun displayName(hint: String?): String? = hint?.trim()?.takeIf { it.isNotEmpty() }

    fun isKnown(hint: String?): Boolean {
        val key = productKey(hint) ?: return false
        return SPECS.any { it.key == key }
    }
}

/** 匹配所需的信用账户最小信息（只传信用且未归档的账户）。 */
data class CreditAccountRef(val id: Long, val name: String)

sealed interface CreditAccountMatch {
    /** 唯一匹配；basis 说明依据（已确认映射 / 唯一匹配）。 */
    data class Unique(val accountId: Long, val basis: String) : CreditAccountMatch

    /** 多个相似账户：调用方必须转待确认并带候选，绝不能取第一个。 */
    data class Ambiguous(override val candidateIds: List<Long>) : CreditAccountMatch

    /** 没有产品线索或没有任何相似账户：自动发现时建议新建产品。 */
    data object None : CreditAccountMatch

    val uniqueAccountId: Long? get() = (this as? Unique)?.accountId
    val candidateIds: List<Long>
        get() = when (this) {
            is Unique -> listOf(accountId)
            is Ambiguous -> candidateIds
            None -> emptyList()
        }
}

/**
 * 按产品线索匹配已有信用账户。
 *
 * 规则（全部基于账户名与产品线索，保守优先）：
 * 1) 产品线索为空 → [CreditAccountMatch.None]（不盲配，即使只有一个信用账户）；
 * 2) 若产品键有已确认映射且映射账户仍在信用账户中 → 直接复用；
 * 3) 列出“相似”账户：账户名与线索精确相等、账户名命中任一别名、账户名包含别名/线索
 *    （或线索包含账户名）；只保留信息非空账户；
 * 4) 唯一候选 → Unique；多个 → Ambiguous（含精确同名 + 别名账户同时存在的情形，
 *    例如同时有“京东白条”和“白条”两个产品时不会悄悄取第一个，用户确认一次后写入映射复用）。
 */
fun matchCreditAccount(
    productHint: String?,
    accounts: List<CreditAccountRef>,
    mapping: Map<String, Long> = emptyMap()
): CreditAccountMatch {
    val hint = productHint?.trim().orEmpty()
    if (hint.isEmpty()) return CreditAccountMatch.None
    val key = CreditProductCatalog.productKey(hint) ?: return CreditAccountMatch.None
    mapping[key]?.let { mapped ->
        if (accounts.any { it.id == mapped }) return CreditAccountMatch.Unique(mapped, "已确认映射")
    }
    val nh = CreditProductCatalog.normalize(hint)
    val aliasNorm = CreditProductCatalog.aliases(hint).map { CreditProductCatalog.normalize(it) }.filter { it.isNotEmpty() }
    val matched = accounts.filter { account ->
        val an = CreditProductCatalog.normalize(account.name)
        if (an.isEmpty()) return@filter false
        if (an == nh) return@filter true
        aliasNorm.any { a -> an == a || an.contains(a) || a.contains(an) }
    }.distinctBy { it.id }
    return when (matched.size) {
        0 -> CreditAccountMatch.None
        1 -> CreditAccountMatch.Unique(matched.single().id, "唯一匹配：${matched.single().name}")
        else -> CreditAccountMatch.Ambiguous(matched.map { it.id }.sorted())
    }
}

/** 自动发现/信用待确认的场景。 */
object CreditPendingScene {
    /** 信用消费无唯一匹配账户：待确认“添加产品并记账 / 关联已有产品”。 */
    const val DISCOVERY = "DISCOVERY"

    /** 还款成功但目标信用账户无法唯一确定。 */
    const val REPAYMENT = "REPAYMENT"

    /** 其它信用待确认（如缺金额、低置信度，用户确认时选择信用账户）。 */
    const val CREDIT = "CREDIT"
}

/**
 * 信用类 PendingEvent.note 的结构化元数据（`M6CREDIT:` 前缀 + URL 编码键值对）。
 * 不新增数据库列：旧 note（“信用产品：X”）继续由 [creditProductHintFromNote] 兼容读取。
 */
data class CreditPendingMeta(
    val scene: String,
    val product: String? = null,
    val productKey: String? = null,
    val candidateAccountIds: List<Long> = emptyList(),
    val sourceLabels: List<String> = emptyList(),
    val sourceRoles: List<String> = emptyList(),
    val mergedCount: Int = 1,
    val merchant: String? = null,
    val channel: String? = null,
    val linkedExisting: Boolean = false,
    val undone: Boolean = false
) {
    fun encode(): String = PREFIX + encodeFields(
        listOf(
            "scene" to scene,
            "product" to product.orEmpty(),
            "key" to productKey.orEmpty(),
            "candidates" to candidateAccountIds.joinToString(","),
            "labels" to sourceLabels.joinToString("\u001F"),
            "roles" to sourceRoles.joinToString(","),
            "merged" to mergedCount.toString(),
            "merchant" to merchant.orEmpty(),
            "channel" to channel.orEmpty(),
            "linkedExisting" to if (linkedExisting) "1" else "0",
            "undone" to if (undone) "1" else "0"
        )
    )

    /** 合并一条新的来源证据：去重追加标签/角色，合并计数 +1。 */
    fun withSource(label: String, role: String): CreditPendingMeta {
        val labels = if (sourceLabels.any { it == label }) sourceLabels else sourceLabels + label
        val roles = if (sourceRoles.any { it == role }) sourceRoles else sourceRoles + role
        return copy(
            sourceLabels = labels,
            sourceRoles = roles,
            mergedCount = maxOf(mergedCount, labels.size, roles.size)
        )
    }

    companion object {
        const val PREFIX = "M6CREDIT:"

        fun decode(note: String?): CreditPendingMeta? {
            val raw = note?.trim().orEmpty()
            if (!raw.startsWith(PREFIX)) return null
            val body = raw.removePrefix(PREFIX).substringBefore(' ').substringBefore('；').substringBefore(';')
            val fields = decodeFields(body) ?: return null
            val sceneValue = fields["scene"]?.takeIf { it.isNotBlank() } ?: return null
            return CreditPendingMeta(
                scene = sceneValue,
                product = fields["product"]?.takeIf { it.isNotBlank() },
                productKey = fields["key"]?.takeIf { it.isNotBlank() },
                candidateAccountIds = splitInts(fields["candidates"]),
                sourceLabels = splitList(fields["labels"]),
                sourceRoles = splitCsv(fields["roles"]),
                mergedCount = fields["merged"]?.toIntOrNull()?.coerceAtLeast(1) ?: 1,
                merchant = fields["merchant"]?.takeIf { it.isNotBlank() },
                channel = fields["channel"]?.takeIf { it.isNotBlank() },
                linkedExisting = fields["linkedExisting"] == "1",
                undone = fields["undone"] == "1"
            )
        }

        private fun splitList(raw: String?): List<String> {
            if (raw.isNullOrEmpty()) return emptyList()
            return raw.split('\u001F').map { it.trim() }.filter { it.isNotEmpty() }
        }

        private fun splitCsv(raw: String?): List<String> {
            if (raw.isNullOrEmpty()) return emptyList()
            return raw.split(',').map { it.trim() }.filter { it.isNotEmpty() }
        }

        private fun splitInts(raw: String?): List<Long> {
            if (raw.isNullOrEmpty()) return emptyList()
            return raw.split(',').mapNotNull { it.trim().toLongOrNull() }.distinct()
        }

        private fun encodeFields(fields: List<Pair<String, String>>): String = fields.joinToString("&") { (k, v) ->
            k + "=" + enc(v)
        }

        private fun decodeFields(raw: String): Map<String, String>? {
            if (raw.isEmpty()) return null
            val out = LinkedHashMap<String, String>()
            for (part in raw.split('&')) {
                val idx = part.indexOf('=')
                if (idx <= 0) continue
                val key = part.substring(0, idx)
                val value = runCatching { URLDecoder.decode(part.substring(idx + 1), "UTF-8") }.getOrNull() ?: continue
                out[key] = value
            }
            return out.takeIf { it.isNotEmpty() }
        }

        private fun enc(value: String): String = runCatching { URLEncoder.encode(value, "UTF-8") }.getOrDefault("")
    }
}

/** 来源角色 → 自动发现卡片上的中文来源标签（支付通知 / 短信 / 银行通知 …）。 */
fun creditSourceLabel(roleName: String?): String = when (roleName) {
    TxSourceRole.WALLET.name -> "支付通知"
    TxSourceRole.BANK_SMS.name -> "短信"
    TxSourceRole.BANK_APP.name -> "银行通知"
    TxSourceRole.CARRIER_CONFIRMATION.name -> "运营商通知"
    else -> "通知"
}

/** 来源包名 → 账本来源 role（用于把一条新证据合并进已有信用待确认时判断跨渠道）。 */
fun creditRoleOfPackage(packageName: String, source: CaptureSource? = null): TxSourceRole {
    val pkg = packageName.trim()
    val lower = pkg.lowercase()
    if (source == CaptureSource.SMS) return TxSourceRole.BANK_SMS
    return when {
        lower == "sms" || lower == "mms" || (pkg.isNotEmpty() && pkg.all { it.isDigit() }) -> TxSourceRole.BANK_SMS
        NotificationSourceClassifier.isBankAppPackage(pkg) -> TxSourceRole.BANK_APP
        else -> TxSourceRole.WALLET
    }
}

/** 合并说明：多条来源时给出“支付通知与短信已合并”，单条来源时给出“来自支付通知”。 */
fun creditSourceSummary(labels: List<String>): String {
    val distinct = labels.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
    return when (distinct.size) {
        0 -> "待确认来源"
        1 -> "来自${distinct.first()}"
        2 -> "${distinct[0]}与${distinct[1]}已合并"
        else -> distinct.joinToString("、") + "已合并"
    }
}

/** 兼容旧 note：从“信用产品：X”或新 `M6CREDIT:` 元数据里取产品线索。 */
fun creditProductHintFromNote(note: String?): String? {
    CreditPendingMeta.decode(note)?.product?.let { if (it.isNotBlank()) return it }
    val raw = note.orEmpty()
    val marker = "信用产品："
    val idx = raw.indexOf(marker)
    if (idx < 0) return null
    return raw.substring(idx + marker.length)
        .trim()
        .split(' ', '；', ';', '。', '\n', '\t')
        .firstOrNull { it.isNotBlank() }
}
