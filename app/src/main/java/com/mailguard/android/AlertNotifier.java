package com.mailguard.android;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.media.Ringtone;
import android.media.RingtoneManager;
import android.net.Uri;
import android.os.Handler;

import java.util.List;

/** 新邮件提醒：系统通知（带提示音/静默）与应用内铃声播放。 */
public class AlertNotifier {
    public static final String CHANNEL_ID = "mail_arrival_high";
    private static final int NOTIF_ID = 1001;
    private static Ringtone currentRingtone;
    private static int soundSeq = 0;

    public static void ensureChannel(Context ctx) {
        try {
            NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "新邮件提醒", NotificationManager.IMPORTANCE_HIGH);
            Uri sound = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION);
            ch.setSound(sound, null);
            ch.enableVibration(true);
            ch.setShowBadge(true);
            ch.setDescription("收到白名单、验证码等新邮件时播放提示音并显示通知");
            nm.createNotificationChannel(ch);
        } catch (Exception ignored) {
        }
    }

    public static boolean notificationsEnabled(Context ctx) {
        try {
            NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            return nm != null && nm.areNotificationsEnabled();
        } catch (Exception e) {
            return false;
        }
    }

    public static String categoryLabel(String panel) {
        if (Store.PANELS[0].equals(panel)) return "码箱";
        if (Store.PANELS[1].equals(panel)) return "白箱";
        return "灰箱";
    }

    public static void playSound(Context ctx, Handler ui) {
        try {
            if (currentRingtone != null && currentRingtone.isPlaying()) currentRingtone.stop();
            Uri uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION);
            Ringtone r = RingtoneManager.getRingtone(ctx, uri);
            currentRingtone = r;
            if (r != null) {
                final int mySeq = ++soundSeq;
                r.play();
                // 兜底：5 秒后若仍在播放则自动停止，避免个别长铃声一直响
                ui.postDelayed(() -> {
                    if (mySeq == soundSeq && r.isPlaying()) {
                        try { r.stop(); } catch (Exception ignored) {}
                    }
                }, 5000L);
            }
        } catch (Exception ignored) {
        }
    }

    public static void playPreview(Context ctx, Handler ui) {
        playSound(ctx, ui);
    }

    public static void postNotification(Context ctx, List<Engine.MailItem> items, boolean withSound) {
        if (items == null || items.isEmpty()) return;
        ensureChannel(ctx);
        try {
            String firstSender = shortSender(items.get(0));
            String title = items.size() == 1
                    ? "新邮件（" + categoryLabel(items.get(0).panel) + "）｜" + firstSender
                    : "收到 " + items.size() + " 封新邮件｜" + firstSender + " 等";

            StringBuilder sb = new StringBuilder();
            int max = Math.min(items.size(), 6);
            for (int i = 0; i < max; i++) {
                Engine.MailItem it = items.get(i);
                sb.append('[').append(categoryLabel(it.panel)).append("] ")
                        .append(shortSender(it)).append("：")
                        .append(subj(it)).append('\n');
            }
            if (items.size() > max) sb.append("…共 ").append(items.size()).append(" 封，点击查看");

            Intent intent = new Intent(ctx, MainActivity.class);
            intent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            PendingIntent pi = PendingIntent.getActivity(ctx, 0, intent,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

            Notification.Builder b = new Notification.Builder(ctx, CHANNEL_ID)
                    .setSmallIcon(android.R.drawable.ic_dialog_email)
                    .setColor(android.graphics.Color.parseColor("#2563EB"))
                    .setContentTitle(title)
                    .setContentText(sb.toString().replace('\n', ' ').trim())
                    .setStyle(new Notification.BigTextStyle().bigText(sb.toString().trim()))
                    .setContentIntent(pi)
                    .setAutoCancel(true);
            if (!withSound) {
                b.setSound(null, 0);
                b.setDefaults(0);
            }
            NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null && nm.areNotificationsEnabled()) {
                nm.notify(NOTIF_ID, b.build());
            }
        } catch (Exception e) {
            // 无通知权限时忽略，由 MainActivity 的 Ringtone 兜底发声
        }
    }

    private static String shortSender(Engine.MailItem it) {
        if (it.senderName != null && !it.senderName.trim().isEmpty()) return it.senderName.trim();
        return it.sender == null ? "未知发件人" : it.sender;
    }

    private static String subj(Engine.MailItem it) {
        return it.subject == null || it.subject.trim().isEmpty() ? "（无主题）" : it.subject.trim();
    }
}
