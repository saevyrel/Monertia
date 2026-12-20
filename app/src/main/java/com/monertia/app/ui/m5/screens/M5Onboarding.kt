package com.monertia.app.ui.m5.screens

import androidx.compose.runtime.Composable
import com.monertia.app.data.DashboardState
import com.monertia.app.data.MonertiaRepository
import com.monertia.app.ui.m5.M5Ui
import kotlinx.coroutines.CoroutineScope

/** Permission choices, first budget and the shared credit editor use the same root stack. */
@Composable
fun M5OnboardingScreen(
    state: DashboardState, repo: MonertiaRepository, scope: CoroutineScope, ui: M5Ui,
    onBack: () -> Unit
) {
    M6StartForm(state, repo, scope, ui, first = true, onBack = onBack)
}
