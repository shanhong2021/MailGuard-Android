package com.mailguard.android;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.media.AudioAttributes;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.Handler;
import android.provider.Settings;

import java.util.ArrayList;
import java.util.List;

/** 新邮件提醒：可靠声音播放（MediaPlayer + 静音自动兜底）与系统通知（高优先级带声 / 低优先级静默双通道）。 */
public class AlertNotifier {
    public static final String CHANNEL_ALERT = "mail_arrival_alert_v2";
    public static final String CHANNEL_SILENT = "mail_arrival_silent_v2";
    public static final String LEGACY_CHANNEL = "mail_arrival_high";
    private static final int NOTIF_ID = 1001;
    private static MediaPlayer currentMp;

    public static void ensureChannel(Context ctx) {
        try {
            NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            Uri sound = android.media.RingtoneManager.getDefaultUri(android.media.RingtoneManager.TYPE_NOTIFICATION);
            NotificationChannel alert = new NotificationChannel(CHANNEL_ALERT, "新邮件提醒（带声音）", NotificationManager.IMPORTANCE_HIGH);
            if (sound != null) alert.setSound(sound, null);
            alert.enableVibration(true);
            alert.setShowBadge(true);
            alert.setDescription("软件在后台时收到新邮件的通知，带铃声和震动");
            nm.createNotificationChannel(alert);

            NotificationChannel silent = new NotificationChannel(CHANNEL_SILENT, "新邮件提醒（仅记录不响铃）", NotificationManager.IMPORTANCE_LOW);
            silent.setSound(null, null);
            silent.enableVibration(false);
            silent.setShowBadge(false);
            silent.setDescription("前台已经播放过声音时的静默通知栏记录");
            nm.createNotificationChannel(silent);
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
        if (Store.PANELS[3].equals(panel)) return "垃圾箱";
        return "灰箱";
    }

    public static String volumeSummary(Context ctx) {
        try {
            AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
            String mode;
            int r = am.getRingerMode();
            if (r == AudioManager.RINGER_MODE_NORMAL) mode = "响铃";
            else if (r == AudioManager.RINGER_MODE_VIBRATE) mode = "震动";
            else mode = "静音";
            return "铃声模式：" + mode
                    + "　通知音量：" + am.getStreamVolume(AudioManager.STREAM_NOTIFICATION) + "/" + am.getStreamMaxVolume(AudioManager.STREAM_NOTIFICATION)
                    + "　闹钟音量：" + am.getStreamVolume(AudioManager.STREAM_ALARM) + "/" + am.getStreamMaxVolume(AudioManager.STREAM_ALARM);
        } catch (Exception e) {
            return "";
        }
    }

    /**
     * 播放提示音。若手机处于静音/震动或通知音量为 0，自动改用闹钟音量通道发声。
     * 返回播放结果说明（用于排查无声问题）。
     */
    public static String playSound(Context ctx, Handler ui) {
        String info = "未播放";
        try {
            AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
            boolean needFallback = false;
            if (am != null) {
                int ringer = am.getRingerMode();
                int nv = am.getStreamVolume(AudioManager.STREAM_NOTIFICATION);
                needFallback = (ringer != AudioManager.RINGER_MODE_NORMAL || nv == 0);
                if (needFallback) {
                    try { am.setStreamVolume(AudioManager.STREAM_ALARM, Math.max(am.getStreamVolume(AudioManager.STREAM_ALARM), 4), 0); } catch (Exception ignored) {}
                }
            }

            List<Uri> uris = new ArrayList<>();
            Uri u1 = android.media.RingtoneManager.getDefaultUri(android.media.RingtoneManager.TYPE_NOTIFICATION);
            Uri u2 = android.media.RingtoneManager.getDefaultUri(android.media.RingtoneManager.TYPE_RINGTONE);
            Uri u3 = android.media.RingtoneManager.getDefaultUri(android.media.RingtoneManager.TYPE_ALARM);
            if (u1 != null) uris.add(u1);
            if (u2 != null && !u2.equals(u1)) uris.add(u2);
            if (u3 != null && !u3.equals(u2) && !u3.equals(u1)) uris.add(u3);

            // 先按目标通道尝试，失败再换另一通道兜底
            int[] modes = needFallback ? new int[]{1, 0} : new int[]{0, 1};
            for (int useAlarm : modes) {
                for (Uri uri : uris) {
                    MediaPlayer mp = new MediaPlayer();
                    try {
                        AudioAttributes attrs = new AudioAttributes.Builder()
                                .setUsage(useAlarm == 1 ? AudioAttributes.USAGE_ALARM : AudioAttributes.USAGE_NOTIFICATION_EVENT)
                                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                                .build();
                        mp.setAudioAttributes(attrs);
                        mp.setDataSource(ctx, uri);
                        mp.setVolume(1.0f, 1.0f);
                        mp.setLooping(false);
                        mp.prepare();
                        if (useAlarm == 1) {
                            info = "已通过闹钟音量通道播放（手机当前静音或通知音量为 0）";
                        } else {
                            info = am != null ? ("已播放通知提示音（通知音量 " + am.getStreamVolume(AudioManager.STREAM_NOTIFICATION) + "/" + am.getStreamMaxVolume(AudioManager.STREAM_NOTIFICATION) + "）") : "已播放";
                        }
                        try { if (currentMp != null) { currentMp.stop(); currentMp.release(); } } catch (Exception ignored) {}
                        currentMp = mp;
                        mp.setOnCompletionListener(p -> {
                            try { p.release(); } catch (Exception ignored) {}
                            if (currentMp == p) currentMp = null;
                        });
                        mp.start();
                        return info;
                    } catch (Exception e) {
                        try { mp.release(); } catch (Exception ignored) {}
                    }
                }
            }
            info = "所有提示音文件均播放失败：" + volumeSummary(ctx);
        } catch (Exception e) {
            info = "播放异常：" + e.getMessage();
        }
        return info;
    }

    public static void playPreview(Context ctx, Handler ui) {
        playSound(ctx, ui);
    }

    public static void postNotification(Context ctx, List<Engine.MailItem> items, boolean withSound) {
        postNotification(ctx, items, withSound, items == null ? 0 : items.size());
    }

    public static void postNotification(Context ctx, List<Engine.MailItem> items, boolean withSound, int unreadCount) {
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

            Notification.Builder b = new Notification.Builder(ctx, withSound ? CHANNEL_ALERT : CHANNEL_SILENT)
                    .setSmallIcon(android.R.drawable.ic_dialog_email)
                    .setColor(android.graphics.Color.parseColor("#2563EB"))
                    .setContentTitle(title)
                    .setContentText(sb.toString().replace('\n', ' ').trim())
                    .setStyle(new Notification.BigTextStyle().bigText(sb.toString().trim()))
                    .setContentIntent(pi)
                    .setAutoCancel(true);
            if (unreadCount > 0) b.setNumber(unreadCount);
            NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null && nm.areNotificationsEnabled()) {
                nm.notify(NOTIF_ID, b.build());
            }
        } catch (Exception ignored) {
        }
    }

    public static void clearNotification(Context ctx) {
        try {
            NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.cancel(NOTIF_ID);
        } catch (Exception ignored) {
        }
    }

    public static void openNotificationSettings(Context ctx) {
        try {
            Intent it = new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS);
            it.putExtra(Settings.EXTRA_APP_PACKAGE, ctx.getPackageName());
            ctx.startActivity(it);
        } catch (Exception ignored) {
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
