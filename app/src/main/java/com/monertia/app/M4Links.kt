package com.monertia.app

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * M4 通知深链：回执/状态通知点按后由 MainActivity 解析 Intent，把目标交易 id 交给 Compose 根。
 * 仅用于“打开某笔交易详情”，不改变任何账务数据。
 */
object DeepLink {
    const val EXTRA_OPEN_TX = "com.monertia.app.extra.OPEN_TX"
    /** M5: widget/pending notification target page: inbox / runway / credit / today. */
    const val EXTRA_OPEN_PAGE = "com.monertia.app.extra.OPEN_PAGE"

    private val _txId = MutableStateFlow<Long?>(null)
    val txId: StateFlow<Long?> = _txId.asStateFlow()
    private val _page = MutableStateFlow<String?>(null)
    val page: StateFlow<String?> = _page.asStateFlow()

    fun openTx(id: Long) {
        if (id > 0L) _txId.value = id
    }

    fun consume() {
        _txId.value = null
    }

    fun openPage(page: String) {
        if (page.isNotBlank()) _page.value = page
    }

    fun consumePage() {
        _page.value = null
    }
}
