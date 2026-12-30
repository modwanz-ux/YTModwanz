package com.youtubemodwanz.mobile.update;

import android.Manifest;
import android.app.Activity;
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
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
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
                                notes.append(i + 1).append(". ").append(cl.optString(i));
                            }
                        }
                    }
                }
            }

            if (!sEnabled || bestCode <= installedCode) return;

            final String versionLabel = bestName.isEmpty() ? String.valueOf(bestCode) : bestName;
            final String changelogText = notes.length() > 0
                    ? notes.toString()
                    : "1. Pembaruan performa dan perbaikan bug.";

            showNotification(appCtx, versionLabel);
            MAIN.post(() -> {
                if (!sEnabled) {
                    cancelNotification(appCtx);
                    return;
                }
                showRocketPopup(actRef.get(), versionLabel, changelogText);
            });
        } catch (Exception ignored) {
        }
    }

    private static void showRocketPopup(Activity activity, String versionLabel, String changelog) {
        dismissPopupNow();
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;

        float dp = activity.getResources().getDisplayMetrics().density;
        int screenW = activity.getResources().getDisplayMetrics().widthPixels;
        int dialogW = Math.min((int) (316 * dp), screenW - (int) (48 * dp));

        Dialog dialog = new Dialog(activity);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        dialog.setCancelable(true);
        dialog.setCanceledOnTouchOutside(true);

        FrameLayout root = new FrameLayout(activity);
        root.setClipChildren(false);
        root.setClipToPadding(false);
        root.setLayoutParams(new ViewGroup.LayoutParams(dialogW, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout card = new LinearLayout(activity);
        card.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable cardBg = new GradientDrawable();
        cardBg.setColor(Color.WHITE);
        cardBg.setCornerRadius(20 * dp);
        card.setBackground(cardBg);
        card.setElevation(12 * dp);
        FrameLayout.LayoutParams cardLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        cardLp.topMargin = (int) (22 * dp);
        card.setLayoutParams(cardLp);

        RocketHeaderView header = new RocketHeaderView(activity, dp);
        header.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, (int) (108 * dp)));
        card.addView(header);

        LinearLayout body = new LinearLayout(activity);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding((int) (22 * dp), (int) (10 * dp), (int) (22 * dp), (int) (24 * dp));

        LinearLayout titleRow = new LinearLayout(activity);
        titleRow.setOrientation(LinearLayout.HORIZONTAL);
        titleRow.setGravity(Gravity.CENTER_VERTICAL);

        TextView tvTitle = new TextView(activity);
        tvTitle.setText("ABOUT UPDATE");
        tvTitle.setTextColor(Color.parseColor("#1A1A1A"));
        tvTitle.setTextSize(14f);
        tvTitle.setTypeface(Typeface.DEFAULT_BOLD);
        LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        titleRow.addView(tvTitle, titleLp);

        String verTag = (versionLabel.startsWith("v") || versionLabel.startsWith("V"))
                ? versionLabel.toUpperCase()
                : "V" + versionLabel;
        TextView tvVersion = new TextView(activity);
        tvVersion.setText(verTag);
        tvVersion.setTextColor(Color.parseColor("#F04E4E"));
        tvVersion.setTextSize(13.5f);
        tvVersion.setTypeface(Typeface.DEFAULT_BOLD);
        titleRow.addView(tvVersion);
        body.addView(titleRow);

        ScrollView scroll = new ScrollView(activity);
        LinearLayout.LayoutParams scrollLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        scrollLp.topMargin = (int) (12 * dp);
        scrollLp.bottomMargin = (int) (22 * dp);
        scroll.setLayoutParams(scrollLp);

        TextView tvNotes = new TextView(activity);
        tvNotes.setText(changelog);
        tvNotes.setTextColor(Color.parseColor("#7A7F8A"));
        tvNotes.setTextSize(13.5f);
        tvNotes.setLineSpacing(4 * dp, 1.15f);
        scroll.addView(tvNotes);
        body.addView(scroll);

        TextView btnUpdate = new TextView(activity);
        btnUpdate.setText("Update");
        btnUpdate.setTextColor(Color.WHITE);
        btnUpdate.setTextSize(15f);
        btnUpdate.setTypeface(Typeface.DEFAULT_BOLD);
        btnUpdate.setGravity(Gravity.CENTER);
        GradientDrawable btnBg = new GradientDrawable();
        btnBg.setColor(Color.parseColor("#F4504E"));
        btnBg.setCornerRadius(999 * dp);
        btnUpdate.setBackground(btnBg);
        btnUpdate.setElevation(6 * dp);
        LinearLayout.LayoutParams btnLp = new LinearLayout.LayoutParams(
                (int) (168 * dp), (int) (44 * dp));
        btnLp.gravity = Gravity.CENTER_HORIZONTAL;
        btnUpdate.setLayoutParams(btnLp);
        btnUpdate.setOnClickListener(v -> {
            dialog.dismiss();
            openModwanzManager(activity);
        });
        body.addView(btnUpdate);

        card.addView(body);
        root.addView(card);

        RocketIconView rocket = new RocketIconView(activity, dp);
        FrameLayout.LayoutParams rocketLp = new FrameLayout.LayoutParams(
                (int) (56 * dp), (int) (74 * dp));
        rocketLp.gravity = Gravity.CENTER_HORIZONTAL | Gravity.TOP;
        rocket.setLayoutParams(rocketLp);
        rocket.setElevation(14 * dp);
        root.addView(rocket);

        dialog.setContentView(root);
        Window win = dialog.getWindow();
        if (win != null) {
            win.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            win.setLayout(dialogW, ViewGroup.LayoutParams.WRAP_CONTENT);
        }

        sActiveDialog = new WeakReference<>(dialog);
        dialog.show();
    }

    private static void dismissPopupNow() {
        Dialog d = sActiveDialog.get();
        if (d != null && d.isShowing()) {
            try {
                d.dismiss();
            } catch (Exception ignored) {
            }
        }
        sActiveDialog.clear();
    }

    public static void dismissPopup() {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            dismissPopupNow();
        } else {
            MAIN.post(UpdateStatusNotifier::dismissPopupNow);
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

    private static final class RocketHeaderView extends View {
        private final float dp;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path clipPath = new Path();
        private final Path wavePath = new Path();

        RocketHeaderView(Context context, float dp) {
            super(context);
            this.dp = dp;
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float w = getWidth();
            float h = getHeight();
            float r = 20 * dp;

            canvas.save();
            clipPath.reset();
            clipPath.addRoundRect(new RectF(0, 0, w, h),
                    new float[]{r, r, r, r, 0, 0, 0, 0}, Path.Direction.CW);
            canvas.clipPath(clipPath);

            paint.setStyle(Paint.Style.FILL);
            paint.setShader(new LinearGradient(0, 0, 0, h,
                    Color.parseColor("#FFDC47"), Color.parseColor("#FFC529"), Shader.TileMode.CLAMP));
            canvas.drawRect(0, 0, w, h, paint);
            paint.setShader(null);

            paint.setColor(Color.parseColor("#2EFFFFFF"));
            canvas.drawCircle(w * 0.14f, h * 0.64f, 36 * dp, paint);
            canvas.drawCircle(w * 0.36f, h * 0.72f, 44 * dp, paint);
            canvas.drawCircle(w * 0.64f, h * 0.68f, 38 * dp, paint);
            canvas.drawCircle(w * 0.88f, h * 0.62f, 32 * dp, paint);

            paint.setColor(Color.parseColor("#88FFFFFF"));
            paint.setStrokeWidth(1.5f * dp);
            paint.setStrokeCap(Paint.Cap.ROUND);
            canvas.drawLine(w * 0.22f, h * 0.56f, w * 0.30f, h * 0.40f, paint);
            canvas.drawLine(w * 0.44f, h * 0.82f, w * 0.52f, h * 0.64f, paint);
            canvas.drawLine(w * 0.74f, h * 0.42f, w * 0.80f, h * 0.30f, paint);

            wavePath.reset();
            wavePath.moveTo(0, h * 0.86f);
            wavePath.cubicTo(w * 0.24f, h * 0.74f, w * 0.52f, h * 1.00f, w * 0.78f, h * 0.84f);
            wavePath.cubicTo(w * 0.89f, h * 0.78f, w * 0.95f, h * 0.82f, w, h * 0.85f);
            wavePath.lineTo(w, h);
            wavePath.lineTo(0, h);
            wavePath.close();
            paint.setColor(Color.WHITE);
            canvas.drawPath(wavePath, paint);

            canvas.restore();
        }
    }

    private static final class RocketIconView extends View {
        private final float dp;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path path = new Path();

        RocketIconView(Context context, float dp) {
            super(context);
            this.dp = dp;
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float cx = getWidth() / 2f;

            paint.setStyle(Paint.Style.FILL);
            paint.setColor(Color.parseColor("#FFF8CC"));
            path.reset();
            path.moveTo(cx, 66 * dp);
            path.quadTo(cx - 8 * dp, 54 * dp, cx, 46 * dp);
            path.quadTo(cx + 8 * dp, 54 * dp, cx, 66 * dp);
            path.close();
            canvas.drawPath(path, paint);

            paint.setColor(Color.parseColor("#E6EAF0"));
            path.reset();
            path.moveTo(cx - 10 * dp, 32 * dp);
            path.lineTo(cx - 18 * dp, 44 * dp);
            path.lineTo(cx - 8 * dp, 42 * dp);
            path.close();
            canvas.drawPath(path, paint);

            path.reset();
            path.moveTo(cx + 10 * dp, 32 * dp);
            path.lineTo(cx + 18 * dp, 44 * dp);
            path.lineTo(cx + 8 * dp, 42 * dp);
            path.close();
            canvas.drawPath(path, paint);

            paint.setColor(Color.WHITE);
            path.reset();
            path.moveTo(cx, 4 * dp);
            path.cubicTo(cx + 14 * dp, 16 * dp, cx + 13 * dp, 34 * dp, cx + 8 * dp, 45 * dp);
            path.lineTo(cx - 8 * dp, 45 * dp);
            path.cubicTo(cx - 13 * dp, 34 * dp, cx - 14 * dp, 16 * dp, cx, 4 * dp);
            path.close();
            canvas.drawPath(path, paint);

            paint.setColor(Color.parseColor("#4B8BF5"));
            canvas.drawCircle(cx, 23 * dp, 5.5f * dp, paint);
            paint.setColor(Color.parseColor("#99CCFF"));
            canvas.drawCircle(cx - 1.5f * dp, 21.5f * dp, 2f * dp, paint);
        }
    }
}
