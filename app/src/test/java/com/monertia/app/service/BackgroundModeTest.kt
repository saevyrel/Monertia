package com.monertia.app.service

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import com.monertia.app.data.DashboardState
import com.monertia.app.ui.m5.theme.M5Prefs
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class BackgroundModeTest {
    private val app: Context get() = RuntimeEnvironment.getApplication()

    @Test fun defaultRetainsForegroundAndChoiceSurvivesNewContext() {
        assertTrue(StatusService.enabled(app))
        StatusService.setEnabled(app, false)
        assertFalse(StatusService.enabled(app.applicationContext))
        StatusService.start(app)
        assertNull(org.robolectric.Shadows.shadowOf(RuntimeEnvironment.getApplication()).nextStartedService)
        StatusService.setEnabled(app, true)
        assertTrue(StatusService.enabled(app))
    }

    @Test fun ordinaryUpdatesReplaceOnePrivateNotification() {
        M5Prefs.init(app)
        StatusService.setEnabled(app, false)
        repeat(2) { NotificationCenter.updateStatus(app, DashboardState()) }
        val nm = app.getSystemService(NotificationManager::class.java)!!
        val posted = nm.activeNotifications.single { it.id == NotificationCenter.ID_STATUS }.notification
        assertEquals(Notification.VISIBILITY_PRIVATE, posted.visibility)
        assertNotNull(posted.publicVersion)
        assertEquals(0, posted.flags and Notification.FLAG_FOREGROUND_SERVICE)
        assertTrue(posted.flags and Notification.FLAG_ONGOING_EVENT != 0)
    }
}
