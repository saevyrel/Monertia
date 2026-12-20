package com.monertia.app.service

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.RemoteViews
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import com.monertia.app.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SystemSurfaceTest {
    @Test fun remoteViewsCanHideTimeWithoutHidingTheMark() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val host = FrameLayout(context)
        val views = RemoteViews(context.packageName, R.layout.widget_today)
        views.setTextViewText(R.id.brand_time, "08:15")
        val card = views.apply(context, host)
        val mark = card.findViewById<ImageView>(R.id.brand_mark)
        val time = card.findViewById<TextView>(R.id.brand_time)
        assertNotNull(mark.drawable)
        assertEquals("08:15", time.text.toString())
        views.setViewVisibility(R.id.brand_time, View.GONE)
        views.reapply(context, card)
        assertEquals(View.GONE, time.visibility)
        assertEquals(View.VISIBLE, mark.visibility)
        assertEquals(View.VISIBLE, card.findViewById<View>(R.id.row_brand).visibility)
    }

    @Test fun unrelatedBroadcastReturnsBeforeUsingAppContext() {
        val context = object : ContextWrapper(null) {
            override fun getApplicationContext(): Context = error("unexpected initialization")
        }
        BootReceiver().onReceive(context, Intent())
        BootReceiver().onReceive(context, Intent(Intent.ACTION_VIEW))
    }
}
