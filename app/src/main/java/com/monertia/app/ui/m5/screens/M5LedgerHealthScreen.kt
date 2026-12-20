package com.monertia.app.ui.m5.screens

import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.room.withTransaction
import com.monertia.app.data.*
import com.monertia.app.ui.m5.*
import com.monertia.app.ui.m5.theme.LocalM5Colors
import com.monertia.core.model.AccountKind
import kotlinx.coroutines.CoroutineScope

private data class CheckGroup(val title: String, val icon: String, val count: String, val checks: Set<String>)

/** Run a single consistent read on entry and after explicit recheck. No automatic corrections. */
@Composable
fun M5LedgerHealthScreen(repo: MonertiaRepository, scope: CoroutineScope, ui: M5Ui) {
    val c = LocalM5Colors.current
    val current by repo.dashboard.collectAsState()
    var report by remember { mutableStateOf<LedgerHealthReport?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var run by remember { mutableIntStateOf(0) }
    val busy = report == null && error == null
    LaunchedEffect(run, repo) {
        try {
            report = repo.db.withTransaction { repo.checkLedgerHealth() }
        } catch (e: Exception) {
            error = e.message ?: "检查失败，请重试"
        }
    }

    fun entityLabel(type: String?, id: Long?): String {
        val typeName = when (type) {
            "account" -> "账户"
            "transaction" -> "交易"
            "emergency" -> "应急金"
            "emergency_event" -> "应急金事件"
            "fixed_cost" -> "固定支出"
            "credit_bill" -> "信用账单"
            "credit_period" -> "分期期次"
            "temp_reserve" -> "临时预留"
            "external_ref" -> "外部导入引用"
            "pending_event" -> "待确认记录"
            "budget_cycle" -> "预算周期"
            "app_meta" -> "元数据"
            else -> type ?: "账本全局"
        }
        return if (id != null) "$typeName #$id" else typeName
    }

    fun destination(finding: HealthFinding): M5Route? {
        val id = finding.entityId
        return when (finding.entityType) {
            "account" -> when (current.accounts.firstOrNull { it.id == id }?.kind) {
                AccountKind.CREDIT -> M5Route.Product(requireNotNull(id))
                AccountKind.CASH -> M5Route.AccountDetail(requireNotNull(id))
                else -> null
            }
            "transaction" -> id?.takeIf { it > 0 }?.let { M5Route.TxDetail(it) }
            "pending_event" -> id?.takeIf { it > 0 }?.let { M5Route.InboxItem(it) }
            "emergency", "emergency_event" -> null
            "temp_reserve" -> M5Route.Temporary
            "fixed_cost" -> M5Route.FixedCosts
            "budget_cycle" -> M5Route.Cycles
            "external_ref" -> M5Route.Import
            "credit_bill" -> current.credit?.bills?.firstOrNull { it.bill.id == id }?.bill?.creditAccountId?.let { M5Route.Product(it) }
            "credit_period" -> current.credit?.periods?.firstOrNull { it.period.id == id }?.period?.creditAccountId?.let { M5Route.Product(it) }
            else -> if (finding.code == "CALENDAR_LINK") M5Route.Calendar else null
        }
    }

    M5DataChildPage("账本健康检查", ui.back, footer = {
        M13Footer {
            M13FooterAction(if (busy) "正在检查…" else "重新检查", !busy, busy) {
                report = null
                error = null
                run++
            }
        }
    }) {
        Spacer(Modifier.height(6.dp))
        val result = report
        if (result == null) {
            M13CheckHeader("本次只读检查", if (busy) "正在检查账本" else "检查未完成",
                error ?: "核对余额、流水、预算和信用记录", alert = error != null)
            return@M5DataChildPage
        }
        val label = when {
            result.criticalCount > 0 -> "发现严重异常"
            result.warningCount > 0 -> "有记录需要核对"
            else -> "所查项目未见异常"
        }
        M13CheckHeader("本次只读检查", label, "${M5Format.dateTimeShort(result.checkedAt)} · $run 次复查", !result.healthy) {
            Spacer(Modifier.height(4.dp))
            M13Fact("严重异常", result.criticalCount.toString(), first = true, minHeight = 40.dp,
                color = if (result.healthy) c.ink else c.danger)
            M13Fact("提示", result.warningCount.toString(), minHeight = 40.dp)
        }
        val groups = listOf(
            CheckGroup("现金余额与快照", "bank", "共 ${result.accountCount} 个账户", setOf("SNAPSHOTS")),
            CheckGroup("退款与流水编号", "refund", "${result.transactionCount} 笔", setOf("TX_STRUCTURE", "CASH_REFUND")),
            CheckGroup("周期与预留", "calendar", current.cycle?.let { "${it.endEpochDay - it.startEpochDay + 1} 天" } ?: "暂无周期",
                setOf("BUDGET", "EMERGENCY", "FIXED_COST", "TEMP_RESERVE")),
            CheckGroup("信用与关联", "credit", "${current.credit?.products?.size ?: 0} 个产品", setOf("CREDIT", "REFERENCES"))
        )
        Spacer(Modifier.height(8.dp))
        M13Section("检查范围")
        M13Group {
            for ((i, group) in groups.withIndex()) {
                val checks = result.categories.filter { it.id in group.checks }
                val issues = checks.sumOf { it.issueCount }
                M13Row(group.icon, group.title, group.count, if (issues > 0) "$issues 项需核对" else "",
                    if (issues == 0) M13Tone.Mint else M13Tone.Amber, first = i == 0, minHeight = 65.dp) {
                    ui.sheet.showPage(group.title) { close ->
                        Spacer(Modifier.height(12.dp))
                        M13Group {
                            checks.forEachIndexed { index, item ->
                                val status = when (item.status) {
                                    HealthCheckStatus.PASSED -> "通过"
                                    HealthCheckStatus.WARNING -> "提示 ${item.issueCount}"
                                    HealthCheckStatus.CRITICAL -> "异常 ${item.issueCount}"
                                }
                                M13Fact(item.title, status, item.description, first = index == 0,
                                    color = if (item.issueCount == 0) c.positive else c.warning)
                            }
                        }
                        M5Button("返回检查结果", close, Modifier.padding(top = 16.dp), kind = M5ButtonKind.SECONDARY)
                    }
                }
            }
        }
        M13Hint("共 ${result.categories.size} 项检查 · 点按分组查看详情", Modifier.padding(top = 13.dp))
        if (result.findings.isNotEmpty()) {
            M13Section("核对建议")
            var limit by remember(result) { mutableIntStateOf(20) }
            for (finding in result.findings.take(limit)) {
                val critical = finding.severity == HealthSeverity.CRITICAL
                M13Panel {
                    Text(if (critical) "严重异常" else "提示", color = if (critical) c.danger else c.warning,
                        fontSize = 14.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 6.dp))
                    Text(finding.summary, color = c.ink, fontSize = 15.sp, lineHeight = 21.sp,
                        modifier = Modifier.padding(vertical = 6.dp))
                    M13Hint(finding.manualAdvice)
                    val route = destination(finding)
                    M13Fact(entityLabel(finding.entityType, finding.entityId), sub = finding.code,
                        first = true, onClick = if (finding.entityType in setOf("emergency", "emergency_event")) ({
                            ui.sheet.showForm("应急金") { done -> EmergencySheet(repo, scope, ui, done) }
                        }) else route?.let { { ui.go(it) } })
                }
            }
            if (limit < result.findings.size) M5Button("加载更多", { limit += 20 }, kind = M5ButtonKind.SECONDARY)
        }
    }
}
