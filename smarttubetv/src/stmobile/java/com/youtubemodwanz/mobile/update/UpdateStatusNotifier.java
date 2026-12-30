package com.youtubemodwanz.mobile.update;

import android.Manifest;
import android.app.Activity;
import android.app.Application;
import android.app.Dialog;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import com.liskovsoft.appupdatechecker2.AppUpdateChecker;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.lang.ref.WeakReference;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class UpdateStatusNotifier {
    private static final String TAG = "ModwanzAutoUpdate";
    private static final String MANAGER_PACKAGE = "com.modwanz.manager";
    private static final String MANAGER_FALLBACK_URL = "https://github.com/modwanz-ux/manager/releases/latest";

    private static final String CHANNEL_ID = "modwanz_update_channel";
    private static final int NOTIFICATION_ID = 90210;
    private static final int REQ_POST_NOTIF = 90211;

    private static final long REPEAT_INTERVAL_MS = 15_000L;
    private static final long FETCH_COOLDOWN_MS = 60_000L;

    private static final String[] UPDATE_URLS = new String[] {
            "https://github.com/modwanz-ux/ytmodwanz/releases/latest/download/ytmodwanz.json",
            "https://github.com/modwanz-ux/ytmodwanz/releases/download/latest/ytmodwanz.json"
    };

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final ExecutorService EXECUTOR = Executors.newSingleThreadExecutor();

    private static Context sAppContext = null;
    private static boolean sRegistered = false;
    private static volatile boolean sChecking = false;
    private static volatile long sLastFetchMs = 0L;
    private static volatile UpdateData sCachedUpdate = null;

    private static WeakReference<Activity> sCurrentActivity = null;
    private static WeakReference<Activity> sDialogActivity = null;
    private static Dialog sActiveDialog = null;
    private static boolean sSuppressRepeatOnDismiss = false;

    private static final Runnable sRepeatRunnable = new Runnable() {
        @Override
        public void run() {
            if (sAppContext == null || !isToggleEnabled(sAppContext)) {
                cancelAllOutputs();
                return;
            }
            UpdateData data = sCachedUpdate;
            if (data == null) {
                triggerCheck(sAppContext, false);
                return;
            }
            Activity act = sCurrentActivity != null ? sCurrentActivity.get() : null;
            if (act == null || act.isFinishing() || act.isDestroyed() || isIgnoredActivity(act)) {
                return;
            }
            showStatusNotification(sAppContext, data);
            if (sActiveDialog == null || !sActiveDialog.isShowing()) {
                showUpdatePopup(act, data);
            }
        }
    };

    private UpdateStatusNotifier() {}

    private static final class UpdateData {
        final long versionCode;
        final String versionName;
        final List<String> changelog;

        UpdateData(long versionCode, String versionName, List<String> changelog) {
            this.versionCode = versionCode;
            this.versionName = versionName;
            this.changelog = changelog;
        }
    }

    public static void registerAutoUpdatePopup(Application app) {
        if (app == null || sRegistered) {
            return;
        }
        sRegistered = true;
        sAppContext = app.getApplicationContext();

        app.registerActivityLifecycleCallbacks(new Application.ActivityLifecycleCallbacks() {
            @Override
            public void onActivityCreated(Activity activity, Bundle savedInstanceState) {}

            @Override
            public void onActivityStarted(Activity activity) {}

            @Override
            public void onActivityResumed(Activity activity) {
                if (isIgnoredActivity(activity)) {
                    return;
                }
                sCurrentActivity = new WeakReference<>(activity);

                if (!isToggleEnabled(sAppContext)) {
                    cancelAllOutputs();
                    return;
                }

                if (sCachedUpdate != null) {
                    showStatusNotification(sAppContext, sCachedUpdate);
                    if (sActiveDialog == null || !sActiveDialog.isShowing()) {
                        scheduleNextPopup(350L);
                    }
                } else {
                    triggerCheck(sAppContext, false);
                }
            }

            @Override
            public void onActivityPaused(Activity activity) {
                Activity cur = sCurrentActivity != null ? sCurrentActivity.get() : null;
                if (cur == activity) {
                    MAIN.removeCallbacks(sRepeatRunnable);
                }
            }

            @Override
            public void onActivityStopped(Activity activity) {}

            @Override
            public void onActivitySaveInstanceState(Activity activity, Bundle outState) {}

            @Override
            public void onActivityDestroyed(Activity activity) {
                Activity dialogHost = sDialogActivity != null ? sDialogActivity.get() : null;
                if (dialogHost == activity) {
                    dismissPopupNow();
                }
            }
        });
    }

    public static void onToggleChanged(boolean enabled) {
        MAIN.post(() -> {
            if (!enabled) {
                cancelAllOutputs();
                return;
            }
            if (sAppContext == null) {
                return;
            }
            requestNotificationPermissionIfNeeded();
            if (sCachedUpdate != null) {
                showStatusNotification(sAppContext, sCachedUpdate);
                Activity act = sCurrentActivity != null ? sCurrentActivity.get() : null;
                if (act != null && !act.isFinishing() && !act.isDestroyed() && !isIgnoredActivity(act)) {
                    showUpdatePopup(act, sCachedUpdate);
                }
            } else {
                triggerCheck(sAppContext, true);
            }
        });
    }

    private static boolean isToggleEnabled(Context context) {
        if (context == null) {
            return false;
        }
        try {
            return new AppUpdateChecker(context.getApplicationContext(), null).isUpdateCheckEnabled();
        } catch (Exception e) {
            return false;
        }
    }

    private static void cancelAllOutputs() {
        MAIN.removeCallbacks(sRepeatRunnable);
        dismissPopupNow();
        if (sAppContext != null) {
            cancelStatusNotification(sAppContext);
        }
    }

    private static void scheduleNextPopup(long delayMs) {
        MAIN.removeCallbacks(sRepeatRunnable);
        if (sAppContext != null && isToggleEnabled(sAppContext)) {
            MAIN.postDelayed(sRepeatRunnable, delayMs);
        }
    }

    private static boolean isIgnoredActivity(Activity activity) {
        if (activity == null) {
            return true;
        }
        return activity.getClass().getSimpleName().contains("MobileUpdateActivity");
    }

    private static void requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT < 33 || sAppContext == null) {
            return;
        }
        if (sAppContext.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                == PackageManager.PERMISSION_GRANTED) {
            return;
        }
        Activity act = sCurrentActivity != null ? sCurrentActivity.get() : null;
        if (act != null && !act.isFinishing() && !act.isDestroyed()) {
            try {
                act.requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQ_POST_NOTIF);
            } catch (Exception ignored) {}
        }
    }

    private static void triggerCheck(Context appContext, boolean force) {
        if (appContext == null || sChecking) {
            return;
        }
        long now = System.currentTimeMillis();
        if (!force && sLastFetchMs > 0 && (now - sLastFetchMs) < FETCH_COOLDOWN_MS) {
            return;
        }
        sChecking = true;
        sLastFetchMs = now;

        EXECUTOR.execute(() -> {
            try {
                long installedCode = getInstalledVersionCode(appContext);
                String json = fetchFirstValidJson();
                if (json == null || json.trim().isEmpty()) {
                    return;
                }

                UpdateData update = parseLatestUpdate(json, installedCode);
                sCachedUpdate = update;

                MAIN.post(() -> {
                    if (!isToggleEnabled(appContext)) {
                        cancelAllOutputs();
                        return;
                    }
                    if (update == null) {
                        cancelStatusNotification(appContext);
                        return;
                    }
                    showStatusNotification(appContext, update);
                    Activity act = sCurrentActivity != null ? sCurrentActivity.get() : null;
                    if (act != null && !act.isFinishing() && !act.isDestroyed() && !isIgnoredActivity(act)) {
                        if (sActiveDialog == null || !sActiveDialog.isShowing()) {
                            showUpdatePopup(act, update);
                        }
                    }
                });
            } catch (Exception e) {
                Log.w(TAG, "Update check failed: " + e.getMessage());
            } finally {
                sChecking = false;
            }
        });
    }

    private static void showStatusNotification(Context context, UpdateData data) {
        if (context == null || data == null) {
            return;
        }
        if (Build.VERSION.SDK_INT >= 33
                && context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            return;
        }
        try {
            NotificationManager nm = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) {
                return;
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                NotificationChannel ch = new NotificationChannel(
                        CHANNEL_ID,
                        "Pembaruan Aplikasi",
                        NotificationManager.IMPORTANCE_HIGH
                );
                ch.setDescription("Notifikasi pembaruan YouTube Modwanz");
                nm.createNotificationChannel(ch);
            }

            Intent clickIntent = buildModwanzManagerIntent(context);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                flags |= PendingIntent.FLAG_IMMUTABLE;
            }
            PendingIntent pi = PendingIntent.getActivity(context, NOTIFICATION_ID, clickIntent, flags);

            String cleanVer = data.versionName == null ? "" : data.versionName.replaceFirst("^[vV]\s*", "");
            Notification.Builder builder = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                    ? new Notification.Builder(context, CHANNEL_ID)
                    : new Notification.Builder(context);

            builder.setSmallIcon(android.R.drawable.stat_sys_download_done)
                    .setContentTitle("Pembaruan YouTube Modwanz Tersedia")
                    .setContentText("Versi V" + cleanVer + " tersedia. Ketuk untuk update di Modwanz.")
                    .setContentIntent(pi)
                    .setOnlyAlertOnce(true)
                    .setAutoCancel(false);

            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
                builder.setPriority(Notification.PRIORITY_HIGH);
            }

            nm.notify(NOTIFICATION_ID, builder.build());
        } catch (Exception e) {
            Log.w(TAG, "Failed to post status notification: " + e.getMessage());
        }
    }

    private static void cancelStatusNotification(Context context) {
        if (context == null) {
            return;
        }
        try {
            NotificationManager nm = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) {
                nm.cancel(NOTIFICATION_ID);
            }
        } catch (Exception ignored) {}
    }

    private static String fetchFirstValidJson() {
        for (String url : UPDATE_URLS) {
            try {
                String body = fetchUrlFollowingRedirects(url);
                if (body != null && body.trim().startsWith("{")) {
                    return body;
                }
            } catch (Exception e) {
                Log.w(TAG, "Failed fetching " + url + ": " + e.getMessage());
            }
        }
        return null;
    }

    private static String fetchUrlFollowingRedirects(String startUrl) throws Exception {
        String current = startUrl;
        for (int hops = 0; hops < 6; hops++) {
            HttpURLConnection conn = (HttpURLConnection) new URL(current).openConnection();
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(10_000);
            conn.setReadTimeout(10_000);
            conn.setRequestProperty("User-Agent", "YouTube-Modwanz-Updater/1.0");
            conn.setRequestProperty("Accept", "application/json");
            conn.setRequestProperty("Cache-Control", "no-cache");

            int code = conn.getResponseCode();
            if (code == HttpURLConnection.HTTP_MOVED_PERM
                    || code == HttpURLConnection.HTTP_MOVED_TEMP
                    || code == HttpURLConnection.HTTP_SEE_OTHER
                    || code == 307
                    || code == 308) {
                String location = conn.getHeaderField("Location");
                conn.disconnect();
                if (location == null || location.isEmpty()) {
                    return null;
                }
                current = new URL(new URL(current), location).toString();
                continue;
            }

            if (code != HttpURLConnection.HTTP_OK) {
                conn.disconnect();
                return null;
            }

            try (InputStream is = conn.getInputStream();
                 BufferedReader reader = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
                StringBuilder sb = new StringBuilder();
                String line;
                while ((line = reader.readLine()) != null) {
                    sb.append(line).append('\n');
                }
                return sb.toString();
            } finally {
                conn.disconnect();
            }
        }
        return null;
    }

    private static UpdateData parseLatestUpdate(String jsonText, long installedCode) throws Exception {
        JSONObject root = new JSONObject(jsonText);
        long bestCode = -1L;
        String bestName = "";
        List<String> bestNotes = new ArrayList<>();

        if (root.has("versionCode")) {
            long vc = root.optLong("versionCode", -1L);
            if (vc > bestCode) {
                bestCode = vc;
                bestName = root.optString("versionName",
                        root.optString("version", root.optString("tag_name", String.valueOf(vc))));
                bestNotes = extractNotes(root);
            }
        }

        Iterator<String> keys = root.keys();
        while (keys.hasNext()) {
            String key = keys.next();
            if ("package".equalsIgnoreCase(key)) {
                continue;
            }
            JSONObject obj = root.optJSONObject(key);
            if (obj == null || !obj.has("versionCode")) {
                continue;
            }
            long vc = obj.optLong("versionCode", -1L);
            if (vc > bestCode) {
                bestCode = vc;
                bestName = key;
                bestNotes = extractNotes(obj);
            }
        }

        if (bestCode <= installedCode) {
            return null;
        }
        if (bestNotes.isEmpty()) {
            bestNotes.add("Perbaikan bug dan peningkatan performa");
        }
        return new UpdateData(bestCode, bestName, bestNotes);
    }

    private static List<String> extractNotes(JSONObject obj) {
        List<String> notes = new ArrayList<>();
        Object raw = obj.opt("changelog");
        if (raw == null) {
            raw = obj.opt("notes");
        }
        if (raw == null) {
            raw = obj.opt("releaseNotes");
        }

        if (raw instanceof JSONArray) {
            JSONArray arr = (JSONArray) raw;
            for (int i = 0; i < arr.length(); i++) {
                String line = arr.optString(i, "").trim();
                if (!line.isEmpty()) {
                    notes.add(line);
                }
            }
        } else if (raw instanceof String) {
            String[] lines = ((String) raw).split("\\r?\\n");
            for (String line : lines) {
                String trimmed = line.trim();
                if (!trimmed.isEmpty()) {
                    notes.add(trimmed);
                }
            }
        }
        return notes;
    }

    @SuppressWarnings("deprecation")
    private static long getInstalledVersionCode(Context context) {
        try {
            PackageInfo pi = context.getPackageManager().getPackageInfo(context.getPackageName(), 0);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                return pi.getLongVersionCode();
            }
            return pi.versionCode;
        } catch (Exception e) {
            return 0L;
        }
    }

    private static void dismissPopupNow() {
        sSuppressRepeatOnDismiss = true;
        if (sActiveDialog != null) {
            try {
                if (sActiveDialog.isShowing()) {
                    sActiveDialog.dismiss();
                }
            } catch (Exception ignored) {}
            sActiveDialog = null;
        }
        sDialogActivity = null;
        sSuppressRepeatOnDismiss = false;
    }

    private static void showUpdatePopup(Activity activity, UpdateData data) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) {
            return;
        }
        dismissPopupNow();

        Dialog dialog = new Dialog(activity);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        dialog.setCancelable(true);
        dialog.setCanceledOnTouchOutside(true);

        int dp20 = dp(activity, 20);
        int dp24 = dp(activity, 24);
        int dp28 = dp(activity, 28);
        int rocketTopOverlap = dp(activity, 22);

        FrameLayout outer = new FrameLayout(activity);
        outer.setClipChildren(false);
        outer.setClipToPadding(false);
        outer.setPadding(dp24, rocketTopOverlap, dp24, dp20);

        // Dark charcoal card matching YouTube Modwanz
        LinearLayout card = new LinearLayout(activity);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setClipChildren(true);
        GradientDrawable cardBg = new GradientDrawable();
        cardBg.setColor(Color.parseColor("#18181B"));
        cardBg.setStroke(dp(activity, 1), Color.parseColor("#2E2E36"));
        cardBg.setCornerRadius(dp(activity, 22));
        card.setBackground(cardBg);
        card.setElevation(dp(activity, 16));

        FrameLayout.LayoutParams cardLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        );
        cardLp.topMargin = dp(activity, 14);
        card.setLayoutParams(cardLp);

        // Dark crimson wavy header
        RocketHeaderView header = new RocketHeaderView(activity);
        header.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(activity, 114)
        ));
        card.addView(header);

        // Body
        LinearLayout body = new LinearLayout(activity);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(dp24, dp(activity, 14), dp24, dp24);

        // Title + Version pill row
        LinearLayout titleRow = new LinearLayout(activity);
        titleRow.setOrientation(LinearLayout.HORIZONTAL);
        titleRow.setGravity(Gravity.CENTER_VERTICAL);

        TextView titleTv = new TextView(activity);
        titleTv.setText("ABOUT UPDATE");
        titleTv.setTextColor(Color.parseColor("#F8FAFC"));
        titleTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        titleTv.setTypeface(Typeface.DEFAULT_BOLD);
        titleTv.setLetterSpacing(0.04f);
        titleTv.setLayoutParams(new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
        ));

        String cleanVersion = data.versionName == null ? "" : data.versionName.replaceFirst("^[vV]\s*", "");
        TextView versionTv = new TextView(activity);
        versionTv.setText("V" + cleanVersion);
        versionTv.setTextColor(Color.parseColor("#FF5252"));
        versionTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        versionTv.setTypeface(Typeface.DEFAULT_BOLD);
        versionTv.setPadding(dp(activity, 10), dp(activity, 4), dp(activity, 10), dp(activity, 4));
        GradientDrawable badgeBg = new GradientDrawable();
        badgeBg.setColor(Color.parseColor("#2BFF3B30"));
        badgeBg.setStroke(dp(activity, 1), Color.parseColor("#4DFF5252"));
        badgeBg.setCornerRadius(dp(activity, 12));
        versionTv.setBackground(badgeBg);

        titleRow.addView(titleTv);
        titleRow.addView(versionTv);
        body.addView(titleRow);

        // Subtle divider
        View divider = new View(activity);
        divider.setBackgroundColor(Color.parseColor("#27272E"));
        LinearLayout.LayoutParams divLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(activity, 1)
        );
        divLp.topMargin = dp(activity, 14);
        divLp.bottomMargin = dp(activity, 12);
        divider.setLayoutParams(divLp);
        body.addView(divider);

        // Scrollable numbered changelog
        ScrollView scroll = new ScrollView(activity);
        scroll.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        ));

        LinearLayout notesBox = new LinearLayout(activity);
        notesBox.setOrientation(LinearLayout.VERTICAL);

        for (int i = 0; i < data.changelog.size(); i++) {
            String item = data.changelog.get(i).replaceFirst("^\\d+\\.\\s*", "");
            TextView lineTv = new TextView(activity);
            lineTv.setText((i + 1) + ". " + item);
            lineTv.setTextColor(Color.parseColor("#C8C8D2"));
            lineTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
            lineTv.setLineSpacing(dp(activity, 3), 1f);
            LinearLayout.LayoutParams lineLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
            );
            lineLp.bottomMargin = dp(activity, 7);
            lineTv.setLayoutParams(lineLp);
            notesBox.addView(lineTv);
        }

        scroll.addView(notesBox);
        body.addView(scroll);

        // YouTube Red gradient pill Update button
        TextView updateBtn = new TextView(activity);
        updateBtn.setText("Update");
        updateBtn.setTextColor(Color.WHITE);
        updateBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f);
        updateBtn.setTypeface(Typeface.DEFAULT_BOLD);
        updateBtn.setGravity(Gravity.CENTER);
        updateBtn.setPadding(dp28, dp(activity, 12), dp28, dp(activity, 12));

        GradientDrawable btnBg = new GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT,
                new int[]{Color.parseColor("#FF1744"), Color.parseColor("#D50000")}
        );
        btnBg.setCornerRadius(dp(activity, 26));
        updateBtn.setBackground(btnBg);
        updateBtn.setElevation(dp(activity, 6));

        LinearLayout.LayoutParams btnLp = new LinearLayout.LayoutParams(
                dp(activity, 180),
                ViewGroup.LayoutParams.WRAP_CONTENT
        );
        btnLp.gravity = Gravity.CENTER_HORIZONTAL;
        btnLp.topMargin = dp20;
        updateBtn.setLayoutParams(btnLp);

        updateBtn.setOnClickListener(v -> {
            dismissPopupNow();
            openModwanzManager(activity);
        });

        body.addView(updateBtn);
        card.addView(body);
        outer.addView(card);

        // Rocket icon overlapping top edge
        RocketIconView rocket = new RocketIconView(activity);
        FrameLayout.LayoutParams rocketLp = new FrameLayout.LayoutParams(
                dp(activity, 64),
                dp(activity, 78)
        );
        rocketLp.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
        rocket.setLayoutParams(rocketLp);
        rocket.setElevation(dp(activity, 18));
        outer.addView(rocket);

        dialog.setContentView(outer);
        dialog.setOnDismissListener(d -> {
            sActiveDialog = null;
            sDialogActivity = null;
            if (!sSuppressRepeatOnDismiss && sAppContext != null && isToggleEnabled(sAppContext)) {
                scheduleNextPopup(REPEAT_INTERVAL_MS);
            }
        });

        Window window = dialog.getWindow();
        if (window != null) {
            window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            window.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            window.setGravity(Gravity.CENTER);
            window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            window.setDimAmount(0.68f);
        }

        sActiveDialog = dialog;
        sDialogActivity = new WeakReference<>(activity);
        dialog.show();
    }

    private static Intent buildModwanzManagerIntent(Context context) {
        try {
            PackageManager pm = context.getPackageManager();
            Intent launch = pm.getLaunchIntentForPackage(MANAGER_PACKAGE);
            if (launch != null) {
                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                return launch;
            }
        } catch (Exception ignored) {}
        Intent fallback = new Intent(Intent.ACTION_VIEW, Uri.parse(MANAGER_FALLBACK_URL));
        fallback.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        return fallback;
    }

    public static void openModwanzManager(Context context) {
        if (context == null) {
            return;
        }
        try {
            context.startActivity(buildModwanzManagerIntent(context));
        } catch (Exception ignored) {}
    }

    private static int dp(Context ctx, int value) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, value, ctx.getResources().getDisplayMetrics()));
    }

    private static final class RocketHeaderView extends View {
        private final Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint cloudPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint streakPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint wavePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path clipPath = new Path();
        private final Path wavePath = new Path();

        RocketHeaderView(Context context) {
            super(context);
            cloudPaint.setColor(Color.argb(26, 255, 255, 255));
            streakPaint.setColor(Color.argb(72, 255, 255, 255));
            streakPaint.setStrokeWidth(dp(context, 2));
            streakPaint.setStrokeCap(Paint.Cap.ROUND);
            wavePaint.setColor(Color.parseColor("#18181B"));
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            float w = getWidth();
            float h = getHeight();
            float r = dp(getContext(), 22);

            clipPath.reset();
            clipPath.addRoundRect(0, 0, w, h, new float[]{r, r, r, r, 0, 0, 0, 0}, Path.Direction.CW);
            canvas.save();
            canvas.clipPath(clipPath);

            bgPaint.setShader(new LinearGradient(
                    0, 0, w, h,
                    new int[]{
                            Color.parseColor("#C62828"),
                            Color.parseColor("#991B1B"),
                            Color.parseColor("#4C0B16")
                    },
                    new float[]{0f, 0.55f, 1f},
                    Shader.TileMode.CLAMP
            ));
            canvas.drawRect(0, 0, w, h, bgPaint);

            canvas.drawCircle(w * 0.22f, h * 0.68f, h * 0.36f, cloudPaint);
            canvas.drawCircle(w * 0.50f, h * 0.72f, h * 0.42f, cloudPaint);
            canvas.drawCircle(w * 0.78f, h * 0.68f, h * 0.34f, cloudPaint);

            canvas.drawLine(w * 0.20f, h * 0.54f, w * 0.31f, h * 0.28f, streakPaint);
            canvas.drawLine(w * 0.68f, h * 0.56f, w * 0.79f, h * 0.30f, streakPaint);

            wavePath.reset();
            wavePath.moveTo(0, h * 0.84f);
            wavePath.cubicTo(w * 0.28f, h * 0.70f, w * 0.68f, h * 0.98f, w, h * 0.80f);
            wavePath.lineTo(w, h);
            wavePath.lineTo(0, h);
            wavePath.close();
            canvas.drawPath(wavePath, wavePaint);

            canvas.restore();
        }
    }

    private static final class RocketIconView extends View {
        private final Paint bodyPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint wingPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint windowOuterPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint windowInnerPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint flameOuterPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint flameInnerPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path path = new Path();

        RocketIconView(Context context) {
            super(context);
            bodyPaint.setColor(Color.parseColor("#F8FAFC"));
            wingPaint.setColor(Color.parseColor("#CBD5E1"));
            windowOuterPaint.setColor(Color.parseColor("#18181B"));
            windowInnerPaint.setColor(Color.parseColor("#38BDF8"));
            flameOuterPaint.setColor(Color.parseColor("#FF6D00"));
            flameInnerPaint.setColor(Color.parseColor("#FFE082"));
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            float w = getWidth();
            float h = getHeight();
            float cx = w * 0.5f;

            path.reset();
            path.moveTo(cx - w * 0.18f, h * 0.48f);
            path.lineTo(cx - w * 0.36f, h * 0.68f);
            path.lineTo(cx - w * 0.16f, h * 0.64f);
            path.close();
            canvas.drawPath(path, wingPaint);

            path.reset();
            path.moveTo(cx + w * 0.18f, h * 0.48f);
            path.lineTo(cx + w * 0.36f, h * 0.68f);
            path.lineTo(cx + w * 0.16f, h * 0.64f);
            path.close();
            canvas.drawPath(path, wingPaint);

            path.reset();
            path.moveTo(cx, h * 0.04f);
            path.cubicTo(cx + w * 0.24f, h * 0.22f, cx + w * 0.24f, h * 0.54f, cx + w * 0.16f, h * 0.68f);
            path.lineTo(cx - w * 0.16f, h * 0.68f);
            path.cubicTo(cx - w * 0.24f, h * 0.54f, cx - w * 0.24f, h * 0.22f, cx, h * 0.04f);
            path.close();
            canvas.drawPath(path, bodyPaint);

            canvas.drawCircle(cx, h * 0.36f, w * 0.11f, windowOuterPaint);
            canvas.drawCircle(cx, h * 0.36f, w * 0.07f, windowInnerPaint);

            path.reset();
            path.moveTo(cx - w * 0.11f, h * 0.71f);
            path.quadTo(cx, h * 0.99f, cx + w * 0.11f, h * 0.71f);
            path.close();
            canvas.drawPath(path, flameOuterPaint);

            path.reset();
            path.moveTo(cx - w * 0.06f, h * 0.72f);
            path.quadTo(cx, h * 0.90f, cx + w * 0.06f, h * 0.72f);
            path.close();
            canvas.drawPath(path, flameInnerPaint);
        }
    }
}
