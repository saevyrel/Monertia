package com.tencent.mm;

import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.Intent;
import android.os.Bundle;

/**
 * 仅用于集成验证的“微信支付通知”替身：由真实 NotificationListenerService 接收，
 * 走与系统通知完全相同的投递路径。不是微信客户端，不参与任何交付功能。
 *
 * 默认内容为合成测试通知「微信支付：已支付¥23.45」；可通过 Intent extras 覆盖以模拟各类支付通知：
 *   am start -n com.tencent.mm/.NotifyActivity --es title "微信支付" --es text "..." \
 *       --es bigText "..." --es textLines "line1||line2" --es subText "..." --ei id 2301
 */
public class NotifyActivity extends Activity {
    private static final String CHANNEL = "wechat_pay";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Intent in = getIntent();
        String title = in.getStringExtra("title");
        if (title == null) title = "微信支付";
        String text = in.getStringExtra("text");
        if (text == null) text = "微信支付：已支付¥23.45";
        String bigText = in.getStringExtra("bigText");
        String textLines = in.getStringExtra("textLines");
        String subText = in.getStringExtra("subText");
        int id = in.getIntExtra("id", 2301);

        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(
                new NotificationChannel(CHANNEL, "支付通知", NotificationManager.IMPORTANCE_HIGH));
        Notification.Builder b = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.stat_notify_chat)
                .setContentTitle(title)
                .setContentText(text);
        if (bigText != null) {
            b.setStyle(new Notification.BigTextStyle().bigText(bigText));
        }
        if (textLines != null && !textLines.isEmpty()) {
            Notification.InboxStyle inbox = new Notification.InboxStyle();
            for (String line : textLines.split("\\|\\|")) inbox.addLine(line);
            b.setStyle(inbox);
        }
        if (subText != null) b.setSubText(subText);
        nm.notify(id, b.build());
        finish();
    }
}
