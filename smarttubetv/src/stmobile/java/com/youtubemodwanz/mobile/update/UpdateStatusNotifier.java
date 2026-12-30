package com.youtubemodwanz.mobile.update;

import android.app.Activity;
import android.app.Application;
import android.app.Dialog;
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
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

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

    private static final String[] UPDATE_URLS = new String[] {
            "https://github.com/modwanz-ux/ytmodwanz/releases/latest/download/ytmodwanz.json",
            "https://github.com/modwanz-ux/ytmodwanz/releases/download/latest/ytmodwanz.json"
    };

    private static final long RETRY_COOLDOWN_MS = 60_000L;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final ExecutorService EXECUTOR = Executors.newSingleThreadExecutor();

    private static boolean sRegistered = false;
    private static volatile boolean sChecking = false;
    private static volatile boolean sCheckedSuccessThisSession = false;
    private static volatile long sLastAttemptMs = 0L;
    private static volatile long sShownVersionCode = -1L;
    private static volatile UpdateData sPendingUpdate = null;

    private static WeakReference<Activity> sCurrentActivity = null;
    private static WeakReference<Activity> sDialogActivity = null;
    private static Dialog sActiveDialog = null;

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

                UpdateData pending = sPendingUpdate;
                if (pending != null && pending.versionCode != sShownVersionCode) {
                    scheduleShowDialog(activity, pending);
                    return;
                }

                triggerAutoCheckIfNeeded(app.getApplicationContext());
            }

            @Override
            public void onActivityPaused(Activity activity) {}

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

    private static boolean isIgnoredActivity(Activity activity) {
        if (activity == null) {
            return true;
        }
        String name = activity.getClass().getSimpleName();
        return name.contains("MobileUpdateActivity");
    }

    private static void triggerAutoCheckIfNeeded(Context appContext) {
        if (sCheckedSuccessThisSession || sChecking) {
            return;
        }
        long now = System.currentTimeMillis();
        if (sLastAttemptMs > 0 && (now - sLastAttemptMs) < RETRY_COOLDOWN_MS) {
            return;
        }

        sChecking = true;
        sLastAttemptMs = now;

        EXECUTOR.execute(() -> {
            try {
                long installedCode = getInstalledVersionCode(appContext);
                String json = fetchFirstValidJson();
                if (json == null || json.trim().isEmpty()) {
                    return;
                }

                sCheckedSuccessThisSession = true;
                UpdateData update = parseLatestUpdate(json, installedCode);
                if (update == null || update.versionCode <= installedCode) {
                    return;
                }
                if (update.versionCode == sShownVersionCode) {
                    return;
                }

                sPendingUpdate = update;
                MAIN.post(() -> {
                    Activity act = sCurrentActivity != null ? sCurrentActivity.get() : null;
                    if (act != null && !act.isFinishing() && !act.isDestroyed()) {
                        scheduleShowDialog(act, update);
                    }
                });
            } catch (Exception e) {
                Log.w(TAG, "Auto update check failed: " + e.getMessage());
            } finally {
                sChecking = false;
            }
        });
    }

    private static void scheduleShowDialog(Activity activity, UpdateData data) {
        if (activity == null || data == null) {
            return;
        }
        MAIN.postDelayed(() -> {
            Activity current = sCurrentActivity != null ? sCurrentActivity.get() : null;
            if (current != activity || activity.isFinishing() || activity.isDestroyed()) {
                return;
            }
            if (data.versionCode == sShownVersionCode) {
                return;
            }
            showRocketPopup(activity, data);
        }, 350L);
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

        // Format 1: Flat JSON ({ "versionCode": ..., "versionName": ..., "changelog": [...] })
        if (root.has("versionCode")) {
            long vc = root.optLong("versionCode", -1L);
            if (vc > bestCode) {
                bestCode = vc;
                bestName = root.optString("versionName",
                        root.optString("version", root.optString("tag_name", String.valueOf(vc))));
                bestNotes = extractNotes(root);
            }
        }

        // Format 2: Version-keyed JSON ({ "1.0.1 - modwanz": { "versionCode": ..., "changelog": [...] } })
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
        if (sActiveDialog != null) {
            try {
                if (sActiveDialog.isShowing()) {
                    sActiveDialog.dismiss();
                }
            } catch (Exception ignored) {}
            sActiveDialog = null;
        }
        sDialogActivity = null;
    }

    private static void showRocketPopup(Activity activity, UpdateData data) {
        dismissPopupNow();

        Dialog dialog = new Dialog(activity);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        dialog.setCancelable(true);
        dialog.setCanceledOnTouchOutside(true);

        int dp16 = dp(activity, 16);
        int dp20 = dp(activity, 20);
        int dp24 = dp(activity, 24);
        int dp28 = dp(activity, 28);
        int rocketTopOverlap = dp(activity, 22);

        FrameLayout outer = new FrameLayout(activity);
        outer.setClipChildren(false);
        outer.setClipToPadding(false);
        outer.setPadding(dp24, rocketTopOverlap, dp24, dp20);

        // Card container
        LinearLayout card = new LinearLayout(activity);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setClipChildren(true);
        GradientDrawable cardBg = new GradientDrawable();
        cardBg.setColor(Color.WHITE);
        cardBg.setCornerRadius(dp(activity, 22));
        card.setBackground(cardBg);
        card.setElevation(dp(activity, 12));

        FrameLayout.LayoutParams cardLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        );
        cardLp.topMargin = dp(activity, 14);
        card.setLayoutParams(cardLp);

        // Yellow wavy header
        RocketHeaderView header = new RocketHeaderView(activity);
        header.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(activity, 118)
        ));
        card.addView(header);

        // Body content
        LinearLayout body = new LinearLayout(activity);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(dp24, dp(activity, 14), dp24, dp24);

        // Title + Version row
        LinearLayout titleRow = new LinearLayout(activity);
        titleRow.setOrientation(LinearLayout.HORIZONTAL);
        titleRow.setGravity(Gravity.CENTER_VERTICAL);

        TextView titleTv = new TextView(activity);
        titleTv.setText("ABOUT UPDATE");
        titleTv.setTextColor(Color.parseColor("#1A1A1A"));
        titleTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        titleTv.setTypeface(Typeface.DEFAULT_BOLD);
        LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
        );
        titleTv.setLayoutParams(titleLp);

        String cleanVersion = data.versionName == null ? "" : data.versionName.replaceFirst("^[vV]\\s*", "");
        TextView versionTv = new TextView(activity);
        versionTv.setText("V" + cleanVersion);
        versionTv.setTextColor(Color.parseColor("#E53935"));
        versionTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        versionTv.setTypeface(Typeface.DEFAULT_BOLD);

        titleRow.addView(titleTv);
        titleRow.addView(versionTv);
        body.addView(titleRow);

        // Scrollable numbered changelog
        ScrollView scroll = new ScrollView(activity);
        LinearLayout.LayoutParams scrollLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        );
        scrollLp.topMargin = dp(activity, 12);
        scroll.setLayoutParams(scrollLp);

        LinearLayout notesBox = new LinearLayout(activity);
        notesBox.setOrientation(LinearLayout.VERTICAL);

        for (int i = 0; i < data.changelog.size(); i++) {
            String item = data.changelog.get(i).replaceFirst("^\\d+\\.\\s*", "");
            TextView lineTv = new TextView(activity);
            lineTv.setText((i + 1) + ". " + item);
            lineTv.setTextColor(Color.parseColor("#757575"));
            lineTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
            lineTv.setLineSpacing(dp(activity, 3), 1f);
            LinearLayout.LayoutParams lineLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
            );
            lineLp.bottomMargin = dp(activity, 6);
            lineTv.setLayoutParams(lineLp);
            notesBox.addView(lineTv);
        }

        scroll.addView(notesBox);
        body.addView(scroll);

        // Red pill Update button
        TextView updateBtn = new TextView(activity);
        updateBtn.setText("Update");
        updateBtn.setTextColor(Color.WHITE);
        updateBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f);
        updateBtn.setTypeface(Typeface.DEFAULT_BOLD);
        updateBtn.setGravity(Gravity.CENTER);
        updateBtn.setPadding(dp28, dp(activity, 12), dp28, dp(activity, 12));

        GradientDrawable btnBg = new GradientDrawable();
        btnBg.setColor(Color.parseColor("#F0544F"));
        btnBg.setCornerRadius(dp(activity, 28));
        updateBtn.setBackground(btnBg);
        updateBtn.setElevation(dp(activity, 4));

        LinearLayout.LayoutParams btnLp = new LinearLayout.LayoutParams(
                dp(activity, 170),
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

        // Rocket icon overlapping top of card
        RocketIconView rocket = new RocketIconView(activity);
        FrameLayout.LayoutParams rocketLp = new FrameLayout.LayoutParams(
                dp(activity, 64),
                dp(activity, 78)
        );
        rocketLp.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
        rocket.setLayoutParams(rocketLp);
        rocket.setElevation(dp(activity, 14));
        outer.addView(rocket);

        dialog.setContentView(outer);
        Window window = dialog.getWindow();
        if (window != null) {
            window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            window.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            window.setGravity(Gravity.CENTER);
        }

        sShownVersionCode = data.versionCode;
        sPendingUpdate = null;
        sActiveDialog = dialog;
        sDialogActivity = new WeakReference<>(activity);
        dialog.show();
    }

    public static void openModwanzManager(Context context) {
        if (context == null) {
            return;
        }
        try {
            PackageManager pm = context.getPackageManager();
            Intent launch = pm.getLaunchIntentForPackage(MANAGER_PACKAGE);
            if (launch != null) {
                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                context.startActivity(launch);
                return;
            }
        } catch (Exception ignored) {}

        try {
            Intent fallback = new Intent(Intent.ACTION_VIEW, Uri.parse(MANAGER_FALLBACK_URL));
            fallback.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(fallback);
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
            cloudPaint.setColor(Color.argb(45, 255, 255, 255));
            streakPaint.setColor(Color.argb(120, 255, 255, 255));
            streakPaint.setStrokeWidth(dp(context, 2));
            streakPaint.setStrokeCap(Paint.Cap.ROUND);
            wavePaint.setColor(Color.WHITE);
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
                    0, 0, 0, h,
                    Color.parseColor("#FFD94A"),
                    Color.parseColor("#FFCA28"),
                    Shader.TileMode.CLAMP
            ));
            canvas.drawRect(0, 0, w, h, bgPaint);

            canvas.drawCircle(w * 0.22f, h * 0.68f, h * 0.36f, cloudPaint);
            canvas.drawCircle(w * 0.50f, h * 0.72f, h * 0.42f, cloudPaint);
            canvas.drawCircle(w * 0.78f, h * 0.68f, h * 0.34f, cloudPaint);

            canvas.drawLine(w * 0.20f, h * 0.55f, w * 0.32f, h * 0.28f, streakPaint);
            canvas.drawLine(w * 0.68f, h * 0.58f, w * 0.79f, h * 0.32f, streakPaint);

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
        private final Paint flamePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path path = new Path();

        RocketIconView(Context context) {
            super(context);
            bodyPaint.setColor(Color.WHITE);
            wingPaint.setColor(Color.parseColor("#FFF8E1"));
            windowOuterPaint.setColor(Color.parseColor("#3B82F6"));
            windowInnerPaint.setColor(Color.parseColor("#93C5FD"));
            flamePaint.setColor(Color.parseColor("#FFF176"));
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            float w = getWidth();
            float h = getHeight();
            float cx = w * 0.5f;

            // Left & right fins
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

            // Rocket body
            path.reset();
            path.moveTo(cx, h * 0.04f);
            path.cubicTo(cx + w * 0.24f, h * 0.22f, cx + w * 0.24f, h * 0.54f, cx + w * 0.16f, h * 0.68f);
            path.lineTo(cx - w * 0.16f, h * 0.68f);
            path.cubicTo(cx - w * 0.24f, h * 0.54f, cx - w * 0.24f, h * 0.22f, cx, h * 0.04f);
            path.close();
            canvas.drawPath(path, bodyPaint);

            // Window
            canvas.drawCircle(cx, h * 0.36f, w * 0.11f, windowOuterPaint);
            canvas.drawCircle(cx - w * 0.02f, h * 0.34f, w * 0.05f, windowInnerPaint);

            // Flame
            path.reset();
            path.moveTo(cx - w * 0.10f, h * 0.72f);
            path.quadTo(cx, h * 0.98f, cx + w * 0.10f, h * 0.72f);
            path.close();
            canvas.drawPath(path, flamePaint);
        }
    }
}
