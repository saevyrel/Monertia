package com.monertia.app.service

import android.app.Application
import com.monertia.app.data.CaptureOutcome
import com.monertia.core.notification.NotificationPlatform
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PlatformCaptureTest {
    private val app get() = RuntimeEnvironment.getApplication()

    @org.junit.Before fun resetMemory() {
        ListenerCheck.evidence.reset()
        PlatformCapture.latest.value = emptyMap()
        if (CaptureTrace.current.value != null) CaptureTrace.toggle()
    }

    @Test fun m8105DisabledByDefaultAndClearedWhenSourceChanges() {
        assertFalse(ReconnectReview.enabled(app))
        ReconnectReview.setEnabled(app, true)
        assertTrue(ReconnectReview.enabled(app))
        ReconnectReview.hint.count.value = 3
        PlatformCapture.setEnabled(app, NotificationPlatform.WECHAT, false)
        assertEquals(0, ReconnectReview.hint.count.value)
        PlatformCapture.setEnabled(app, NotificationPlatform.WECHAT, true)
        ReconnectReview.hint.count.value = 2
        ReconnectReview.setEnabled(app, false)
        assertEquals(0, ReconnectReview.hint.count.value)
    }

    @Test fun disabledAndUnknownStopBeforeExtraction() {
        CaptureTrace.toggle()
        try {
            assertNull(PlatformCapture.begin(app, "other.com.tencent.mm", 1))
            assertNull(PlatformCapture.begin(app, "com.jd.jrapp", 2))
            assertNull(PlatformCapture.begin(app, "com.xunmeng.pinduoduo", 3))
            assertTrue(PlatformCapture.latest.value.isEmpty())
            val session = CaptureTrace.current.value!!
            assertEquals(1, session.excluded)
            assertEquals(listOf("拼多多", "京东金融"), session.rows.map { it.source })
            assertTrue(session.rows.all { it.stage.contains("未读取") })
        } finally { CaptureTrace.toggle() }
    }

    @Test fun switchesAreIndependentAndPersistInPreferences() {
        PlatformCapture.setEnabled(app, NotificationPlatform.JD_FINANCE, true)
        assertNotNull(PlatformCapture.begin(app, "com.jd.jrapp", 10))
        PlatformCapture.setEnabled(app, NotificationPlatform.JD, false)
        assertTrue(PlatformCapture.enabled(app.applicationContext, NotificationPlatform.JD_FINANCE))
        assertNull(PlatformCapture.begin(app, "com.jingdong.app.mall", 11))
        PlatformCapture.begin(app, "com.tencent.mm", 12)!!.stage("已回调")
        PlatformCapture.setEnabled(app, NotificationPlatform.WECHAT, false)
        assertNull(PlatformCapture.begin(app, "com.tencent.mm", 13))
        assertEquals(12L, PlatformCapture.latest.value[NotificationPlatform.WECHAT]?.time)
    }

    @Test fun emptySummaryDoesNotMaskPayment() {
        val payment = PlatformCapture.begin(app, "com.tencent.mm", 1)!!
        payment.stage("排队")
        PlatformCapture.begin(app, "com.tencent.mm", 2)!!.noText(true)
        payment.stage("待确认")
        assertEquals("待确认", PlatformCapture.latest.value[NotificationPlatform.WECHAT]?.label)
        PlatformCapture.begin(app, "com.tencent.mm", 3)!!.noText(false)
        assertEquals("无可读文本", PlatformCapture.latest.value[NotificationPlatform.WECHAT]?.label)
    }

    @Test fun olderProcessingCannotOverwriteLaterCallback() {
        val a = PlatformCapture.begin(app, "com.tencent.mm", 101)!!
        a.stage("排队")
        val b = PlatformCapture.begin(app, "com.tencent.mm", 101)!!
        b.stage(CaptureTrace.describe(CaptureOutcome("pending", pendingId = 2)))
        a.stage(CaptureTrace.describe(CaptureOutcome("created", txId = 1)))
        assertTrue(PlatformCapture.latest.value[NotificationPlatform.WECHAT]!!.label.contains("待确认"))
    }

    @Test fun newConnectionRejectsOldResultsAndSummariesDoNotMaskPayment() {
        val evidence = ListenerCheck.evidence
        val old = PlatformCapture.begin(app, "com.tencent.mm", 101)!!
        old.stage("排队", "有正文字段")
        evidence.reset()
        old.stage("旧结果")
        assertEquals(ListenerEvidence.State(), evidence.state.value)
        val first = PlatformCapture.begin(app, "com.tencent.mm", 102)!!
        first.stage("排队", "有正文字段")
        PlatformCapture.begin(app, "com.tencent.mm", 103, summary = true)!!.stage("摘要")
        first.stage("待确认")
        assertEquals("待确认", evidence.state.value.outcome)
        assertEquals("有正文字段", evidence.state.value.fields)
        assertEquals(1, evidence.state.value.summaries)
        PlatformCapture.begin(app, "com.tencent.mm", 104)!!.noText(false)
        first.stage("迟到")
        assertEquals("无可读文本", evidence.state.value.outcome)
        assertEquals(2, evidence.state.value.wechat)
    }

    @Test fun disabledWechatShowsCallbackWithoutReadingFields() {
        PlatformCapture.setEnabled(app, NotificationPlatform.WECHAT, false)
        assertNull(PlatformCapture.begin(app, "com.tencent.mm", 105))
        val sample = ListenerCheck.evidence.state.value
        assertEquals(1, sample.wechat)
        assertEquals("未读取", sample.fields)
        assertTrue(sample.outcome.contains("关闭"))
        assertTrue(PlatformCapture.latest.value.isEmpty())
    }

    @Test fun fieldsAndIgnoredReasonAreFixedLabelsOnly() {
        val n = CaptureListenerService.buildCaptured("com.tencent.mm", "key", 1, 1, android.os.Bundle.EMPTY)
        assertNull(n.readableFields())
        assertEquals("仅标题", n.copy(title = "测试").readableFields())
        assertEquals("仅摘要或副标题", n.copy(subText = "测试").readableFields())
        assertEquals("有正文字段", n.copy(bigText = "测试").readableFields())
        val reason = CaptureTrace.describe(CaptureOutcome("ignored", message = "营销/推广类文案，隐私字符 123456"))
        assertTrue(reason.contains("营销"))
        assertFalse(reason.contains("123456"))
        assertFalse(CaptureTrace.describe(CaptureOutcome("ignored", message = "隐私字符")).contains("隐私"))
    }
}
