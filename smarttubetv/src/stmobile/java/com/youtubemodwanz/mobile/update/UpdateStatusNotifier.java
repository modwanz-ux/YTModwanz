package com.youtubemodwanz.mobile.update;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.Dialog;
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

import org.json.JSONArray;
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
    private static WeakReference<Dialog> sActiveDialog = new WeakReference<>(null);
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private UpdateStatusNotifier() {}

    public static void checkNow(Context context) {
        Context appCtx = context.getApplicationContext();
        Activity activity = findActivity(context);
        new Thread(() -> checkAndNotify(appCtx, new WeakReference<>(activity), true)).start();
    }

    public static void onToggleChanged(Context context, boolean enabled) {
        sEnabled = enabled;
        Context appCtx = context.getApplicationContext();

        if (!enabled) {
            cancelNotification(appCtx);
            dismissPopup();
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

        new Thread(() -> checkAndNotify(appCtx, new WeakReference<>(activity), false)).start();
    }

    private static void checkAndNotify(Context appCtx, WeakReference<Activity> actRef, boolean manual) {
        try {
            long installedCode = getInstalledVersionCode(appCtx);
            int urlsId = appCtx.getResources().getIdentifier(
                    "update_urls", "array", appCtx.getPackageName());
            if (urlsId == 0) {
                if (manual) showToast(appCtx, "Gagal memeriksa pembaruan");
                return;
            }

            String[] urls = appCtx.getResources().getStringArray(urlsId);
            String jsonText = null;
            for (String urlStr : urls) {
                jsonText = fetchUrl(urlStr);
                if (jsonText != null && !jsonText.isEmpty()) break;
            }
            if (jsonText == null) {
                if (manual) showToast(appCtx, "Gagal memeriksa pembaruan. Periksa koneksi internet.");
                return;
            }
            if (!manual && !sEnabled) return;

            JSONObject root = new JSONObject(jsonText);
            long bestCode = root.optLong("versionCode", 0);
            String bestName = root.optString("versionName", "");
            StringBuilder notes = new StringBuilder();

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
                        notes.setLength(0);
                        JSONArray cl = obj.optJSONArray("changelog");
                        if (cl != null) {
                            for (int i = 0; i < cl.length(); i++) {
                                if (i > 0) notes.append("\n");
                                notes.append("• ").append(cl.optString(i));
                            }
                        }
                    }
                }
            }

            if (bestCode <= installedCode) {
                if (manual) showToast(appCtx, "YouTube Modwanz sudah versi terbaru");
                return;
            }
            if (!manual && !sEnabled) return;

            final String versionLabel = bestName.isEmpty() ? String.valueOf(bestCode) : bestName;
            final String changelogText = notes.toString();

            if (!manual || sEnabled) {
                showNotification(appCtx, versionLabel);
            }
            MAIN.post(() -> {
                if (!manual && !sEnabled) {
                    cancelNotification(appCtx);
                    return;
                }
                showPopup(actRef.get(), appCtx, versionLabel, changelogText);
            });
        } catch (Exception e) {
            if (manual) showToast(appCtx, "Gagal memeriksa pembaruan");
        }
    }

    private static void showPopup(Activity activity, Context appCtx, String versionLabel, String changelog) {
        dismissPopup();
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) {
            openModwanzManager(appCtx);
            return;
        }
        String message = "Versi baru " + versionLabel + " tersedia.\nUpdate melalui aplikasi Modwanz.";
        if (changelog != null && !changelog.isEmpty()) {
            message += "\n\n" + changelog;
        }
        AlertDialog dialog = new AlertDialog.Builder(activity)
                .setTitle("Pembaruan tersedia")
                .setMessage(message)
                .setPositiveButton("Perbarui di Modwanz", (d, w) -> {
                    d.dismiss();
                    openModwanzManager(activity);
                })
                .setNegativeButton("Nanti", (d, w) -> d.dismiss())
                .create();
        sActiveDialog = new WeakReference<>(dialog);
        dialog.show();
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
        showToast(ctx.getApplicationContext(), "Aplikasi Modwanz belum terpasang");
        try {
            Intent web = new Intent(Intent.ACTION_VIEW, Uri.parse(MODWANZ_FALLBACK_URL));
            web.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(web);
        } catch (Exception ignored) {
        }
    }

    public static void dismissPopup() {
        MAIN.post(() -> {
            Dialog d = sActiveDialog.get();
            if (d != null && d.isShowing()) {
                try {
                    d.dismiss();
                } catch (Exception ignored) {
                }
            }
            sActiveDialog.clear();
        });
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

    private static void showToast(Context appCtx, String msg) {
        MAIN.post(() -> Toast.makeText(appCtx, msg, Toast.LENGTH_SHORT).show());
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
