package com.youtubemodwanz.mobile.update;

import android.Manifest;
import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.widget.Toast;

import com.youtubemodwanz.mobile.ui.update.MobileUpdateActivity;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.lang.ref.WeakReference;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Iterator;

public final class UpdateStatusNotifier {
    private static final String CHANNEL_ID = "ytmodwanz_updates";
    private static final int NOTIFICATION_ID = 9017;
    private static final int REQ_NOTIF_PERM = 9018;
    private static final String MODWANZ_PACKAGE = "com.modwanz.manager";
    private static final String MODWANZ_FALLBACK_URL = "https://github.com/modwanz-ux/manager/releases/latest";

    private static volatile boolean sEnabled = false;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private UpdateStatusNotifier() {}

    public static void onToggleChanged(Context context, boolean enabled) {
        sEnabled = enabled;
        Context appCtx = context.getApplicationContext();

        if (!enabled) {
            cancelNotification(appCtx);
            return;
        }

        Activity activity = findActivity(context);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                && activity != null
                && activity.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            activity.requestPermissions(
                    new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQ_NOTIF_PERM);
        }

        new Thread(() -> checkAndNotify(appCtx, new WeakReference<>(activity))).start();
    }

    private static void checkAndNotify(Context appCtx, WeakReference<Activity> actRef) {
        try {
            long installedCode = getInstalledVersionCode(appCtx);
            int urlsId = appCtx.getResources().getIdentifier(
                    "update_urls", "array", appCtx.getPackageName());
            if (urlsId == 0) return;

            String[] urls = appCtx.getResources().getStringArray(urlsId);
            String jsonText = null;
            for (String urlStr : urls) {
                jsonText = fetchUrl(urlStr);
                if (jsonText != null && !jsonText.isEmpty()) break;
            }
            if (jsonText == null || !sEnabled) return;

            JSONObject root = new JSONObject(jsonText);
            long bestCode = root.optLong("versionCode", 0);
            String bestName = root.optString("versionName", "");

            Iterator<String> keys = root.keys();
            while (keys.hasNext()) {
                String key = keys.next();
                if ("package".equals(key)) continue;
                Object val = root.opt(key);
                if (val instanceof JSONObject) {
                    JSONObject obj = (JSONObject) val;
                    long code = obj.optLong("versionCode", 0);
                    if (code > bestCode) {
                        bestCode = code;
                        bestName = key;
                    }
                }
            }

            if (!sEnabled || bestCode <= installedCode) return;

            final String versionLabel = bestName.isEmpty() ? String.valueOf(bestCode) : bestName;
            showNotification(appCtx, versionLabel);

            MAIN.post(() -> {
                if (!sEnabled) {
                    cancelNotification(appCtx);
                    return;
                }
                Activity act = actRef.get();
                Context target = (act != null && !act.isFinishing() && !act.isDestroyed()) ? act : appCtx;
                target.startActivity(MobileUpdateActivity.showIntent(target));
            });
        } catch (Exception ignored) {
        }
    }

    public static void openModwanzManager(Context ctx) {
        try {
            Intent launch = ctx.getPackageManager().getLaunchIntentForPackage(MODWANZ_PACKAGE);
            if (launch != null) {
                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
                ctx.startActivity(launch);
                return;
            }
        } catch (Exception ignored) {
        }
        MAIN.post(() -> Toast.makeText(
                ctx.getApplicationContext(), "Aplikasi Modwanz belum terpasang", Toast.LENGTH_SHORT).show());
        try {
            Intent web = new Intent(Intent.ACTION_VIEW, Uri.parse(MODWANZ_FALLBACK_URL));
            web.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(web);
        } catch (Exception ignored) {
        }
    }

    private static void showNotification(Context appCtx, String versionLabel) {
        NotificationManager nm = (NotificationManager) appCtx.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel ch = new NotificationChannel(
                    CHANNEL_ID, "Pembaruan Aplikasi", NotificationManager.IMPORTANCE_HIGH);
            nm.createNotificationChannel(ch);
        }

        int iconId = appCtx.getResources().getIdentifier("app_icon", "mipmap", appCtx.getPackageName());
        if (iconId == 0) iconId = appCtx.getApplicationInfo().icon;

        Intent launch = appCtx.getPackageManager().getLaunchIntentForPackage(MODWANZ_PACKAGE);
        if (launch == null) {
            launch = new Intent(Intent.ACTION_VIEW, Uri.parse(MODWANZ_FALLBACK_URL));
        }
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT
                | (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M ? PendingIntent.FLAG_IMMUTABLE : 0);
        PendingIntent pi = PendingIntent.getActivity(appCtx, NOTIFICATION_ID, launch, flags);

        Notification.Builder builder = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? new Notification.Builder(appCtx, CHANNEL_ID)
                : new Notification.Builder(appCtx);

        builder.setSmallIcon(iconId)
                .setContentTitle("Pembaruan YouTube Modwanz tersedia")
                .setContentText("Versi " + versionLabel + " — Ketuk untuk buka Modwanz")
                .setAutoCancel(true)
                .setContentIntent(pi);

        try {
            nm.notify(NOTIFICATION_ID, builder.build());
        } catch (SecurityException ignored) {
        }
    }

    public static void cancelNotification(Context appCtx) {
        NotificationManager nm = (NotificationManager) appCtx.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) {
            nm.cancel(NOTIFICATION_ID);
        }
    }

    private static long getInstalledVersionCode(Context ctx) throws PackageManager.NameNotFoundException {
        PackageInfo pi = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0);
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.P ? pi.getLongVersionCode() : pi.versionCode;
    }

    private static String fetchUrl(String urlStr) {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(urlStr).openConnection();
            conn.setConnectTimeout(10000);
            conn.setReadTimeout(10000);
            conn.setInstanceFollowRedirects(true);
            if (conn.getResponseCode() != 200) return null;
            BufferedReader reader = new BufferedReader(new InputStreamReader(conn.getInputStream()));
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = reader.readLine()) != null) sb.append(line);
            reader.close();
            return sb.toString();
        } catch (Exception e) {
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static Activity findActivity(Context ctx) {
        while (ctx instanceof ContextWrapper) {
            if (ctx instanceof Activity) return (Activity) ctx;
            ctx = ((ContextWrapper) ctx).getBaseContext();
        }
        return null;
    }
}
