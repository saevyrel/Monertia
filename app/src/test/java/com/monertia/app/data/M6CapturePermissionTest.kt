package com.monertia.app.data

import android.Manifest
import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.monertia.app.service.CaptureAuthState
import com.monertia.app.service.SmsPermissionStatus
import com.monertia.app.service.buildSmsCaptured
import com.monertia.app.service.captureCollectionNote
import com.monertia.app.service.isSmsCapturePackage
import com.monertia.core.notification.CaptureSource
import com.monertia.core.notification.NotificationIdentity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * M6 短信授权与采集状态（Robolectric，无真实设备）：
 * - 通知监听（系统设置）与短信接收权限（运行时）相互独立，分别展示；
 * - 短信授权明确区分：已授权 / 已拒绝 / 未授权（待申请）/ 本机不可用（未声明 RECEIVE_SMS）；
 * - 不得把“有解析规则”当作“实际已收到”：规则就绪与最近实际收到通知/短信分开说明；
 * - 短信广播身份用短信自身时间戳：同一短信重发 → 相同 deliveryKey（可去重）；不同短信时间戳 → 独立身份。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class M6CapturePermissionTest {

    @Test
    fun smsAuthStatesDistinguishNotRequestedDeniedGrantedAndUnavailable() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val shadow = shadowOf(app)
        shadow.denyPermissions(Manifest.permission.RECEIVE_SMS)
        SmsPermissionStatus.markGranted(app) // 清除此前的拒绝记录

        // Manifest 已声明 RECEIVE_SMS（本机可用）；未申请/未授权时显示“未授权”，而不是“已授权”
        assertTrue("Manifest 应声明 RECEIVE_SMS", SmsPermissionStatus.isDeclared(app))
        assertEquals(CaptureAuthState.NOT_REQUESTED, SmsPermissionStatus.state(app))
        assertEquals("未授权", SmsPermissionStatus.label(CaptureAuthState.NOT_REQUESTED))
        assertTrue(SmsPermissionStatus.detail(CaptureAuthState.NOT_REQUESTED).contains("尚未授权"))

        // 用户拒绝：明确为“已拒绝”，与“未申请”区分
        SmsPermissionStatus.markDenied(app)
        assertEquals(CaptureAuthState.DENIED, SmsPermissionStatus.state(app))
        assertEquals("已拒绝", SmsPermissionStatus.label(CaptureAuthState.DENIED))
        assertTrue(SmsPermissionStatus.detail(CaptureAuthState.DENIED).contains("拒绝"))

        // 系统授予后：已授权（拒绝记录不再影响状态）
        shadow.grantPermissions(Manifest.permission.RECEIVE_SMS)
        assertEquals(CaptureAuthState.GRANTED, SmsPermissionStatus.state(app))
        assertEquals("已授权", SmsPermissionStatus.label(CaptureAuthState.GRANTED))
        assertTrue(SmsPermissionStatus.detail(CaptureAuthState.GRANTED).contains("已获得短信接收权限"))

        // 授权后清除拒绝记录；再次收回权限 → 回到“未授权（待申请）”，不能说成“已拒绝”
        SmsPermissionStatus.markGranted(app)
        shadow.denyPermissions(Manifest.permission.RECEIVE_SMS)
        assertEquals(CaptureAuthState.NOT_REQUESTED, SmsPermissionStatus.state(app))

        // 本机不可用状态单独存在（未声明权限/无短信能力）；所有状态都有明确文案
        assertEquals("本机不可用", SmsPermissionStatus.label(CaptureAuthState.UNAVAILABLE))
        for (state in CaptureAuthState.entries) {
            assertTrue("状态 ${state.name} 应有标签", SmsPermissionStatus.label(state).isNotBlank())
            assertTrue("状态 ${state.name} 应有说明", SmsPermissionStatus.detail(state).isNotBlank())
        }
    }

    @Test
    fun rulesReadyIsNotTheSameAsActuallyCaptured() {
        // 只有解析规则、尚未收到任何真实通知/短信：必须明确“尚未收到”，不能写成已采集成功
        val none = captureCollectionNote(ruleReady = true, lastNotificationAt = null, lastSmsAt = null)
        assertTrue(none.contains("识别规则已就绪"))
        assertTrue(none.contains("尚未收到支付/银行通知"))
        assertTrue(none.contains("尚未收到短信"))
        assertTrue(none.contains("规则就绪不代表实际已收到"))

        // 实际收到通知与短信后，才分别显示已采集
        val both = captureCollectionNote(ruleReady = true, lastNotificationAt = 1_700_000_000_000L, lastSmsAt = 1_700_000_060_000L)
        assertTrue(both.contains("最近收到通知：已采集"))
        assertTrue(both.contains("最近收到短信：已采集"))
        val smsOnly = captureCollectionNote(ruleReady = true, lastNotificationAt = null, lastSmsAt = 1_700_000_060_000L)
        assertTrue(smsOnly.contains("尚未收到支付/银行通知"))
        assertTrue(smsOnly.contains("最近收到短信：已采集"))

        // 短信来源识别：sms / mms / 纯数字发送方号码属于短信；支付/银行 App 包名不属于短信
        assertTrue(isSmsCapturePackage("sms"))
        assertTrue(isSmsCapturePackage("mms"))
        assertTrue(isSmsCapturePackage("95588"))
        assertTrue(isSmsCapturePackage("10086"))
        assertFalse(isSmsCapturePackage("com.sankuai.meituan"))
        assertFalse(isSmsCapturePackage("com.tencent.mm"))
        assertFalse(isSmsCapturePackage(""))
    }

    @Test
    fun smsBroadcastIdentityUsesMessageTimestampSoRebroadcastDeduplicates() {
        val body = "【美团】您已使用美团月付支付¥36.00元"
        val ts = 1_700_000_000_000L
        val first = buildSmsCaptured("美团", body, messageTimestampMillis = ts, now = ts + 200L)
        assertEquals("sms", first.packageName)
        assertEquals(CaptureSource.SMS, first.source)
        assertEquals(ts, first.postTime)
        assertEquals("sms:美团:$ts", first.notificationKey)
        assertTrue(first.title.contains("美团"))
        assertEquals(body, first.text)

        // 同一短信再次广播：短信时间戳相同，即使 receivedAt/now 不同，身份（deliveryKey）也相同 → 可判重
        val rebroadcast = buildSmsCaptured("美团", body, messageTimestampMillis = ts, now = ts + 5_000L)
        assertEquals(first.notificationKey, rebroadcast.notificationKey)
        assertEquals(NotificationIdentity.deliveryKey(first), NotificationIdentity.deliveryKey(rebroadcast))

        // 另一条短信（不同时间戳）：身份不同，不会被误当成同一条
        val another = buildSmsCaptured("美团", body, messageTimestampMillis = ts + 1_000L, now = ts + 1_200L)
        assertNotEquals(first.notificationKey, another.notificationKey)
        assertNotEquals(NotificationIdentity.deliveryKey(first), NotificationIdentity.deliveryKey(another))

        // 缺少短信时间戳：退化为当前时间，仍可采集一次（但无法跨广播去重）
        val noTs = buildSmsCaptured("95588", "【工商银行】您尾号1234账户支出10.00元", messageTimestampMillis = 0L, now = 123_456L)
        assertEquals(123_456L, noTs.postTime)
        assertEquals("sms:95588:123456", noTs.notificationKey)
    }
}
