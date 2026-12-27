package com.mailguard.android;

import android.app.Notification;
import android.content.ComponentName;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;

/**
 * 桌面图标数字角标兼容层。
 * Android 原生只用 Notification.number，华为/小米/OPPO/vivo/三星/索尼等桌面各自有私有接口，
 * 这里逐一尝试（全部捕获异常，不支持的桌面自动跳过），并返回诊断结果。
 */
public final class BadgeCompat {
    private BadgeCompat() {}

    public static String setBadge(Context ctx, int count) {
        StringBuilder diag = new StringBuilder();
        try {
            String pkg = ctx.getPackageName();
            ComponentName cn = launcherComponent(ctx);
            String cls = cn == null ? "" : cn.getClassName();

            tryHuawei(ctx, pkg, cls, count, diag);
            tryXiaomiBroadcast(ctx, pkg, cls, count, diag);
            tryOppo(ctx, count, diag);
            tryVivo(ctx, pkg, cls, count, diag);
            trySamsung(ctx, pkg, cls, count, diag);

            // 索尼 / Xperia（含部分日系机型）
            Intent sony = new Intent("com.sonyericsson.home.action.UPDATE_BADGE")
                    .putExtra("com.sonyericsson.home.intent.extra.badge.PACKAGE_NAME", pkg)
                    .putExtra("com.sonyericsson.home.intent.extra.badge.ACTIVITY_NAME", cls)
                    .putExtra("com.sonyericsson.home.intent.extra.badge.MESSAGE", String.valueOf(count))
                    .putExtra("com.sonyericsson.home.intent.extra.badge.SHOW_MESSAGE", count > 0);
            if (sendExplicit(ctx, sony)) diag.append("索尼:已发 ");

            // 通用角标广播（AOSP 衍生桌面、三星旧版、部分第三方桌面）
            Intent generic = new Intent("android.intent.action.BADGE_COUNT_UPDATE")
                    .putExtra("badge_count", count)
                    .putExtra("badge_count_package_name", pkg)
                    .putExtra("badge_count_class_name", cls);
            if (sendExplicit(ctx, generic)) diag.append("通用:已发 ");

            Intent oreo = new Intent("me.leolin.shortcutbadger.BADGE_COUNT_UPDATE")
                    .putExtra("badge_count", count)
                    .putExtra("badge_count_package_name", pkg)
                    .putExtra("badge_count_class_name", cls);
            if (sendExplicit(ctx, oreo)) diag.append("Oreo通用:已发 ");
        } catch (Throwable t) {
            diag.append("异常:").append(t.getMessage());
        }
        return diag.toString().trim();
    }

    /** 小米/红米在 Notification.extraNotification 上设置 count，随常驻通知一起生效。 */
    public static void applyMiuiExtras(Notification notification, int count) {
        try {
            Field f = notification.getClass().getDeclaredField("extraNotification");
            f.setAccessible(true);
            Object extra = f.get(notification);
            Method m = extra.getClass().getDeclaredMethod("setMessageCount", int.class);
            m.invoke(extra, count);
        } catch (Throwable ignored) {
        }
    }

    private static void tryHuawei(Context ctx, String pkg, String cls, int count, StringBuilder diag) {
        // 华为官方桌面角标接口（EMUI 4.1+ / HarmonyOS）
        try {
            Bundle b = new Bundle();
            b.putString("package", pkg);
            b.putString("class", cls);
            b.putInt("badgenumber", count);
            ctx.getContentResolver().call(Uri.parse("content://com.huawei.android.launcher.settings/badge/"),
                    "change_badge", null, b);
            diag.append("华为Provider:已调用 ");
        } catch (Throwable ignored) {
        }
        // 荣耀独立后的桌面 + 旧版广播兜底
        try {
            Bundle b = new Bundle();
            b.putString("package", pkg);
            b.putString("class", cls);
            b.putInt("badgenumber", count);
            ctx.getContentResolver().call(Uri.parse("content://com.honor.android.launcher.settings/badge/"),
                    "change_badge", null, b);
            diag.append("荣耀Provider:已调用 ");
        } catch (Throwable ignored) {
        }
        Intent hw = new Intent("com.huawei.android.launcher.action.CHANGE_BADGE")
                .putExtra("package", pkg)
                .putExtra("class", cls)
                .putExtra("badgenumber", count);
        if (sendExplicit(ctx, hw)) diag.append("华为广播:已发 ");
    }

    private static void tryXiaomiBroadcast(Context ctx, String pkg, String cls, int count, StringBuilder diag) {
        Intent mi = new Intent("android.intent.action.APPLICATION_MESSAGE_UPDATE")
                .putExtra("android.intent.extra.update_application_component_name", pkg + "/" + cls)
                .putExtra("android.intent.extra.update_application_message_text", count <= 0 ? "" : String.valueOf(count));
        if (sendExplicit(ctx, mi)) diag.append("小米广播:已发 ");
    }

    private static void tryOppo(Context ctx, int count, StringBuilder diag) {
        try {
            Bundle b = new Bundle();
            b.putInt("app_badge_count", count);
            ctx.getContentResolver().call(Uri.parse("content://com.android.badge/badge"),
                    "setAppBadgeCount", String.valueOf(count), b);
            diag.append("OPPO Provider:已调用 ");
        } catch (Throwable ignored) {
        }
        Intent op = new Intent("com.oppo.launcher.action.UPDATE_BADGE")
                .putExtra("com.oppo.launcher.intent.extra.BADGE_COUNT", count)
                .putExtra("com.oppo.launcher.intent.extra.PACKAGE_NAME", ctx.getPackageName());
        if (sendExplicit(ctx, op)) diag.append("OPPO广播:已发 ");
    }

    private static void tryVivo(Context ctx, String pkg, String cls, int count, StringBuilder diag) {
        Intent vivo = new Intent("launcher.action.CHANGE_APPLICATION_NOTIFICATION_NUM")
                .putExtra("packageName", pkg)
                .putExtra("className", cls)
                .putExtra("notificationNum", count);
        if (sendExplicit(ctx, vivo)) diag.append("vivo:已发 ");
    }

    private static void trySamsung(Context ctx, String pkg, String cls, int count, StringBuilder diag) {
        try {
            Uri uri = Uri.parse("content://com.sec.badge/apps?notify=true");
            ContentValues cv = new ContentValues();
            cv.put("badgecount", count);
            Cursor c = ctx.getContentResolver().query(uri, new String[]{"_id", "class"}, "package=?", new String[]{pkg}, null);
            if (c != null) {
                try {
                    boolean found = false;
                    while (c.moveToNext()) {
                        ctx.getContentResolver().update(uri, cv, "_id=?", new String[]{String.valueOf(c.getInt(0))});
                        if (cls.equals(c.getString(c.getColumnIndex("class")))) found = true;
                    }
                    if (!found) {
                        cv.put("package", pkg);
                        cv.put("class", cls);
                        ctx.getContentResolver().insert(uri, cv);
                    }
                    diag.append("三星:已调用 ");
                } finally {
                    c.close();
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private static ComponentName launcherComponent(Context ctx) {
        try {
            Intent i = ctx.getPackageManager().getLaunchIntentForPackage(ctx.getPackageName());
            return i == null ? null : i.getComponent();
        } catch (Throwable t) {
            return null;
        }
    }

    /** Android 8+ 限制隐式广播，枚举能接收该 action 的接收器逐个显式发送。 */
    private static boolean sendExplicit(Context ctx, Intent intent) {
        try {
            PackageManager pm = ctx.getPackageManager();
            List<ResolveInfo> ris = pm.queryBroadcastReceivers(intent, 0);
            if (ris == null || ris.isEmpty()) return false;
            for (ResolveInfo ri : ris) {
                if (ri.activityInfo == null) continue;
                Intent explicit = new Intent(intent);
                explicit.setComponent(new ComponentName(ri.activityInfo.packageName, ri.activityInfo.name));
                ctx.sendBroadcast(explicit);
            }
            return true;
        } catch (Throwable t) {
            return false;
        }
    }
}
