package com.icbc;

import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.Intent;
import android.os.Bundle;

/**
 * 仅用于集成验证的“银行 App 动账通知”替身：由真实 NotificationListenerService 接收，
 * 走与系统通知完全相同的投递路径。不进入交付 APK。
 *
 * 默认内容为合成测试通知「【工商银行】尾号1234卡支出23.45元」；可通过 Intent extras 覆盖：
 *   am start -n com.icbc/.NotifyActivity --es title "工商银行" --es text "..." --ei id 2302
 */
public class NotifyActivity extends Activity {
    private static final String CHANNEL = "bank_pay";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Intent in = getIntent();
        String title = in.getStringExtra("title");
        if (title == null) title = "工商银行";
        String text = in.getStringExtra("text");
        if (text == null) text = "【工商银行】尾号1234卡支出23.45元";
        int id = in.getIntExtra("id", 2302);

        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(
                new NotificationChannel(CHANNEL, "银行动账通知", NotificationManager.IMPORTANCE_HIGH));
        Notification n = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.stat_notify_chat)
                .setContentTitle(title)
                .setContentText(text)
                .build();
        nm.notify(id, n);
        finish();
    }
}
