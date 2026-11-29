package kr.stonecold.removeemergencycall;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Application;
import android.content.BroadcastReceiver;
import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.core.content.FileProvider;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModuleInterface.PackageReadyParam;

public final class AppUpdater {
    public static final String DEFAULT_GITHUB_REPO = "forumi0721/RemoveEmergencyCall-Xposed";
    private static final Pattern SEMVER_PATTERN = Pattern.compile("^v?(\\d+)\\.(\\d+)\\.(\\d+)(?:[-+].*)?$", Pattern.CASE_INSENSITIVE);
    private static final String PREFS_NAME = "app_updater";
    private static final String KEY_LAST_CHECK_MS = "last_check_ms";
    private static final String KEY_DISMISSED_VERSION = "dismissed_version_code";
    private static final String KEY_DISMISSED_AT_MS = "dismissed_at_ms";
    private static final long CHECK_INTERVAL_MS = 15L * 60L * 1000L;
    private static final long SNOOZE_INTERVAL_MS = 12L * 60L * 60L * 1000L;

    private static final ExecutorService EXECUTOR = Executors.newSingleThreadExecutor();
    private static final Handler MAIN_HANDLER = new Handler(Looper.getMainLooper());
    private static final AtomicLong LAST_HOOK_CHECK_MS = new AtomicLong(0L);
    private static File pendingInstallFile = null;
    private static boolean pendingFinishOnResume = false;

    private AppUpdater() {}

    private static boolean isSslCertError(Throwable t) {
        Throwable cur = t;
        while (cur != null) {
            if (cur instanceof javax.net.ssl.SSLHandshakeException || cur instanceof java.security.cert.CertPathValidatorException) {
                return true;
            }
            cur = cur.getCause();
        }
        return false;
    }

    public static final class ReleaseInfo {
        public final String tagName;
        public final String versionName;
        public final int versionCode;
        public final String notes;
        public final String htmlUrl;
        public final String apkDownloadUrl;
        public final String apkApiAssetUrl;
        public final String apkFileName;
        public final long apkSizeBytes;

        ReleaseInfo(String tagName, String versionName, int versionCode, String notes,
                    String htmlUrl, String apkDownloadUrl, String apkApiAssetUrl,
                    String apkFileName, long apkSizeBytes) {
            this.tagName = tagName;
            this.versionName = versionName;
            this.versionCode = versionCode;
            this.notes = notes;
            this.htmlUrl = htmlUrl;
            this.apkDownloadUrl = apkDownloadUrl;
            this.apkApiAssetUrl = apkApiAssetUrl;
            this.apkFileName = apkFileName;
            this.apkSizeBytes = apkSizeBytes;
        }
    }

    public static final class UpdateProvider extends ContentProvider {
        @Override public boolean onCreate() { return true; }
        @Override public Cursor query(Uri uri, String[] p, String s, String[] sa, String so) { return null; }
        @Override public String getType(Uri uri) { return null; }
        @Override public Uri insert(Uri uri, ContentValues values) { return null; }
        @Override public int delete(Uri uri, String s, String[] sa) { return 0; }
        @Override public int update(Uri uri, ContentValues v, String s, String[] sa) { return 0; }

        @Override
        public Bundle call(String method, String arg, Bundle extras) {
            if (!"check".equals(method)) return null;
            Context context = getContext();
            if (context == null) return null;
            SharedPreferences prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            long now = System.currentTimeMillis();
            if (now - prefs.getLong(KEY_LAST_CHECK_MS, 0L) < CHECK_INTERVAL_MS) {
                return new Bundle();
            }
            prefs.edit().putLong(KEY_LAST_CHECK_MS, now).apply();
            try {
                ReleaseInfo release = fetchLatestRelease(BuildConfig.GITHUB_TOKEN.trim());
                if (release == null) return new Bundle();
                Integer current = parseVersionCode(BuildConfig.VERSION_NAME);
                int currentCode = current != null ? current : BuildConfig.VERSION_CODE;
                if (release.versionCode <= currentCode) return new Bundle();
                int dismissedVersion = prefs.getInt(KEY_DISMISSED_VERSION, -1);
                long dismissedAt = prefs.getLong(KEY_DISMISSED_AT_MS, 0L);
                if (dismissedVersion == release.versionCode && now - dismissedAt < SNOOZE_INTERVAL_MS) {
                    return new Bundle();
                }
                Bundle result = new Bundle();
                result.putBoolean("update_available", true);
                return result;
            } catch (Exception ignored) {
                return new Bundle();
            }
        }
    }

    public static void installXposedHook(XposedInterface xposed, PackageReadyParam param) {
        try {
            xposed.hook(Activity.class.getDeclaredMethod("onResume")).intercept(chain -> {
                Object result = chain.proceed();
                if (chain.getThisObject() instanceof Activity) {
                    triggerCheckFromHook(((Activity) chain.getThisObject()).getApplicationContext());
                }
                return result;
            });
        } catch (Throwable ignored) {}

        try {
            final boolean isSystemUi = "com.android.systemui".equals(param.getPackageName());
            xposed.hook(Application.class.getDeclaredMethod("onCreate")).intercept(chain -> {
                Object result = chain.proceed();
                if (chain.getThisObject() instanceof Application) {
                    final Application app = (Application) chain.getThisObject();
                    triggerCheckFromHook(app);
                    if (isSystemUi) {
                        IntentFilter filter = new IntentFilter(Intent.ACTION_USER_PRESENT);
                        BroadcastReceiver receiver = new BroadcastReceiver() {
                            @Override
                            public void onReceive(Context context, Intent intent) {
                                triggerCheckFromHook(context.getApplicationContext());
                            }
                        };
                        if (Build.VERSION.SDK_INT >= 33) {
                            app.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED);
                        } else {
                            app.registerReceiver(receiver, filter);
                        }
                    }
                }
                return result;
            });
        } catch (Throwable ignored) {}
    }

    private static void triggerCheckFromHook(Context context) {
        if (context == null) return;
        long now = System.currentTimeMillis();
        long prev = LAST_HOOK_CHECK_MS.get();
        if (now - prev < CHECK_INTERVAL_MS || !LAST_HOOK_CHECK_MS.compareAndSet(prev, now)) {
            return;
        }
        EXECUTOR.execute(() -> {
            try {
                Uri uri = Uri.parse("content://" + BuildConfig.APPLICATION_ID + ".updater");
                Bundle res = context.getContentResolver().call(uri, "check", null, null);
                if (res != null && res.getBoolean("update_available", false)) {
                    Intent intent = new Intent();
                    intent.setClassName(BuildConfig.APPLICATION_ID, UpdateActivity.class.getName());
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    intent.putExtra("auto_prompt", true);
                    context.startActivity(intent);
                }
            } catch (Throwable ignored) {}
        });
    }

    public static Integer parseVersionCode(String versionOrTag) {
        if (versionOrTag == null) return null;
        Matcher m = SEMVER_PATTERN.matcher(versionOrTag.trim());
        if (!m.matches()) return null;
        int major = Integer.parseInt(m.group(1));
        int minor = Integer.parseInt(m.group(2));
        int patch = Integer.parseInt(m.group(3));
        return major * 1_000_000 + minor * 1_000 + patch;
    }

    public static void checkAndPrompt(Activity activity, boolean showUpToDateToast) {
        checkAndPrompt(activity, showUpToDateToast, false);
    }

    public static void checkAndPrompt(Activity activity, boolean showUpToDateToast, boolean finishOnDismiss) {
        String token = BuildConfig.GITHUB_TOKEN.trim();
        EXECUTOR.execute(() -> {
            try {
                ReleaseInfo release = fetchLatestRelease(token);
                if (release == null) {
                    MAIN_HANDLER.post(() -> {
                        if (showUpToDateToast) {
                            Toast.makeText(activity, "게시된 릴리즈가 없습니다.", Toast.LENGTH_SHORT).show();
                        }
                        if (finishOnDismiss) activity.finish();
                    });
                    return;
                }
                Integer current = parseVersionCode(BuildConfig.VERSION_NAME);
                int currentCode = current != null ? current : BuildConfig.VERSION_CODE;
                if (release.versionCode > currentCode) {
                    MAIN_HANDLER.post(() -> showUpdateDialog(activity, release, token, finishOnDismiss));
                } else {
                    MAIN_HANDLER.post(() -> {
                        if (showUpToDateToast) {
                            Toast.makeText(activity, "현재 최신 버전입니다 (v" + release.versionName + ")", Toast.LENGTH_SHORT).show();
                        }
                        if (finishOnDismiss) activity.finish();
                    });
                }
            } catch (Exception e) {
                MAIN_HANDLER.post(() -> {
                    if (showUpToDateToast) {
                        Toast.makeText(activity, "업데이트 확인 실패: " + e.getMessage(), Toast.LENGTH_SHORT).show();
                    }
                    if (finishOnDismiss) activity.finish();
                });
            }
        });
    }

    public static void onResume(Activity activity) {
        if (pendingInstallFile != null && pendingInstallFile.exists() && activity.getPackageManager().canRequestPackageInstalls()) {
            File file = pendingInstallFile;
            pendingInstallFile = null;
            boolean finishAfter = pendingFinishOnResume;
            pendingFinishOnResume = false;
            launchInstall(activity, file);
            if (finishAfter) activity.finish();
        }
    }

    private static ReleaseInfo fetchLatestRelease(String token) throws Exception {
        boolean shared = !BuildConfig.RELEASE_REPOSITORY.isEmpty();
        String repository = shared ? BuildConfig.RELEASE_REPOSITORY : DEFAULT_GITHUB_REPO;
        String prefix = shared ? DEFAULT_GITHUB_REPO.substring(DEFAULT_GITHUB_REPO.indexOf('/') + 1) + "/" : "";
        ReleaseInfo latest = null;
        int page = 1;
        int count;
        do {
            String endpoint = shared ? "releases?per_page=100&page=" + page : "releases/latest";
            StringBuilder sb = new StringBuilder();
            for (int attempt = 0; attempt < 6; attempt++) {
                HttpURLConnection conn = (HttpURLConnection) new URL("https://api.github.com/repos/" + repository + "/" + endpoint).openConnection();
                conn.setRequestMethod("GET");
                conn.setConnectTimeout(15_000);
                conn.setReadTimeout(30_000);
                conn.setRequestProperty("Accept", "application/vnd.github+json");
                conn.setRequestProperty("User-Agent", BuildConfig.APPLICATION_ID + "/" + BuildConfig.VERSION_NAME);
                if (token != null && !token.isEmpty()) conn.setRequestProperty("Authorization", "Bearer " + token);
                try {
                    int code = conn.getResponseCode();
                    if (code == 404) return null;
                    if (code < 200 || code >= 300) throw new IllegalStateException("HTTP " + code);
                    sb.setLength(0);
                    try (BufferedReader reader = new BufferedReader(new InputStreamReader(conn.getInputStream()))) {
                        String line;
                        while ((line = reader.readLine()) != null) sb.append(line);
                    }
                    break;
                } catch (Exception e) {
                    if (attempt == 5 || !isSslCertError(e)) throw e;
                } finally {
                    conn.disconnect();
                }
            }
            JSONArray items = shared ? new JSONArray(sb.toString()) : new JSONArray().put(new JSONObject(sb.toString()));
            count = items.length();
            for (int i = 0; i < count; i++) {
                ReleaseInfo candidate = parseRelease(items.getJSONObject(i), prefix);
                if (candidate != null && candidate.apkDownloadUrl != null && (latest == null || candidate.versionCode > latest.versionCode)) latest = candidate;
            }
            page++;
        } while (shared && count == 100);
        return latest;
    }

    private static ReleaseInfo parseRelease(JSONObject obj, String prefix) {
        if (obj.optBoolean("draft", false) || obj.optBoolean("prerelease", false)) return null;
        String tagName = obj.optString("tag_name", "").trim();
        if (!tagName.startsWith(prefix)) return null;
        String versionTag = tagName.substring(prefix.length());
        Integer versionCode = parseVersionCode(versionTag);
        if (versionCode == null) return null;
        String versionName = versionTag.toLowerCase(Locale.US).startsWith("v") ? versionTag.substring(1) : versionTag;
        String notes = obj.isNull("body") ? "" : obj.optString("body", "").trim();
        String htmlUrl = obj.optString("html_url", "").trim();
        String apkUrl = null;
        String apkApiUrl = null;
        String apkName = null;
        long apkSize = 0L;
        JSONArray assets = obj.optJSONArray("assets");
        if (assets != null) {
            for (int i = 0; i < assets.length(); i++) {
                JSONObject asset = assets.optJSONObject(i);
                if (asset == null) continue;
                String name = asset.optString("name", "").trim();
                String type = asset.optString("content_type", "").trim();
                String dl = asset.optString("browser_download_url", "").trim();
                String api = asset.optString("url", "").trim();
                if (name.toLowerCase(Locale.US).endsWith(".apk") || "application/vnd.android.package-archive".equalsIgnoreCase(type)) {
                    apkUrl = !dl.isEmpty() ? dl : api;
                    apkApiUrl = api.isEmpty() ? null : api;
                    apkName = name.isEmpty() ? "update-" + tagName + ".apk" : name;
                    apkSize = asset.optLong("size", 0L);
                    break;
                }
            }
        }
        return new ReleaseInfo(tagName, versionName, versionCode, notes, htmlUrl, apkUrl, apkApiUrl, apkName, apkSize);
    }

    private static int dp(Activity activity, int value) {
        return Math.round(value * activity.getResources().getDisplayMetrics().density);
    }

    private static boolean isDarkMode(Activity activity) {
        return (activity.getResources().getConfiguration().uiMode
                & android.content.res.Configuration.UI_MODE_NIGHT_MASK)
                == android.content.res.Configuration.UI_MODE_NIGHT_YES;
    }

    private static android.graphics.drawable.GradientDrawable roundedBox(int color, int radiusPx) {
        android.graphics.drawable.GradientDrawable gd = new android.graphics.drawable.GradientDrawable();
        gd.setColor(color);
        gd.setCornerRadius(radiusPx);
        return gd;
    }

    private static void showUpdateDialog(Activity activity, ReleaseInfo release, String token, boolean finishOnDismiss) {
        if (activity.isFinishing() || activity.isDestroyed()) return;
        boolean dark = isDarkMode(activity);
        int bgColor = dark ? 0xFF1E1F22 : 0xFFF8F9FF;
        int titleColor = dark ? 0xFFE3E3E8 : 0xFF1A1C1E;
        int bodyColor = dark ? 0xFFC4C7C5 : 0xFF444746;
        int accentColor = dark ? 0xFFA8C7FA : 0xFF0B57D0;
        int pillBgColor = dark ? 0xFF282A2F : 0xFFE8F0FE;
        int btnTextColor = dark ? 0xFF062E6F : 0xFFFFFFFF;

        android.widget.LinearLayout root = new android.widget.LinearLayout(activity);
        root.setOrientation(android.widget.LinearLayout.VERTICAL);
        root.setBackground(roundedBox(bgColor, dp(activity, 28)));
        root.setPadding(dp(activity, 24), dp(activity, 24), dp(activity, 24), dp(activity, 20));

        TextView titleView = new TextView(activity);
        titleView.setText(activity.getString(R.string.app_name) + " 업데이트");
        titleView.setTextSize(20f);
        titleView.setTypeface(null, android.graphics.Typeface.BOLD);
        titleView.setTextColor(titleColor);
        root.addView(titleView);

        TextView msgView = new TextView(activity);
        msgView.setText("새로운 버전이 출시되었습니다.\n업데이트를 진행하시겠습니까?");
        msgView.setTextSize(14f);
        msgView.setTextColor(bodyColor);
        msgView.setLineSpacing(dp(activity, 3), 1f);
        android.widget.LinearLayout.LayoutParams msgLp = new android.widget.LinearLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT);
        msgLp.topMargin = dp(activity, 12);
        root.addView(msgView, msgLp);

        TextView verView = new TextView(activity);
        verView.setText("v" + BuildConfig.VERSION_NAME + "  →  v" + release.versionName);
        verView.setTextSize(14f);
        verView.setTypeface(null, android.graphics.Typeface.BOLD);
        verView.setTextColor(accentColor);
        verView.setGravity(android.view.Gravity.CENTER);
        verView.setBackground(roundedBox(pillBgColor, dp(activity, 12)));
        verView.setPadding(dp(activity, 14), dp(activity, 10), dp(activity, 14), dp(activity, 10));
        android.widget.LinearLayout.LayoutParams verLp = new android.widget.LinearLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT);
        verLp.topMargin = dp(activity, 16);
        root.addView(verView, verLp);

        android.widget.LinearLayout btnRow = new android.widget.LinearLayout(activity);
        btnRow.setOrientation(android.widget.LinearLayout.HORIZONTAL);
        btnRow.setGravity(android.view.Gravity.END);
        android.widget.LinearLayout.LayoutParams rowLp = new android.widget.LinearLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT);
        rowLp.topMargin = dp(activity, 20);

        android.widget.Button laterBtn = new android.widget.Button(activity, null, android.R.attr.borderlessButtonStyle);
        laterBtn.setText("나중에");
        laterBtn.setAllCaps(false);
        laterBtn.setTextSize(14f);
        laterBtn.setTextColor(accentColor);
        btnRow.addView(laterBtn);

        android.widget.Button installBtn = new android.widget.Button(activity);
        installBtn.setText("다운로드 및 설치");
        installBtn.setAllCaps(false);
        installBtn.setTextSize(14f);
        installBtn.setTypeface(null, android.graphics.Typeface.BOLD);
        installBtn.setTextColor(btnTextColor);
        installBtn.setBackground(roundedBox(accentColor, dp(activity, 20)));
        installBtn.setPadding(dp(activity, 18), dp(activity, 8), dp(activity, 18), dp(activity, 8));
        android.widget.LinearLayout.LayoutParams instLp = new android.widget.LinearLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT);
        instLp.leftMargin = dp(activity, 8);
        btnRow.addView(installBtn, instLp);

        root.addView(btnRow, rowLp);

        final boolean[] accepted = {false};
        AlertDialog dialog = new AlertDialog.Builder(activity)
                .setView(root)
                .setOnDismissListener(d -> {
                    if (!accepted[0]) {
                        activity.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
                                .putInt(KEY_DISMISSED_VERSION, release.versionCode)
                                .putLong(KEY_DISMISSED_AT_MS, System.currentTimeMillis())
                                .apply();
                        if (finishOnDismiss) activity.finish();
                    }
                })
                .create();
        laterBtn.setOnClickListener(v -> dialog.dismiss());
        installBtn.setOnClickListener(v -> {
            accepted[0] = true;
            dialog.dismiss();
            downloadAndInstall(activity, release, token, finishOnDismiss);
        });
        if (dialog.getWindow() != null) {
            dialog.getWindow().setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT));
        }
        dialog.show();
    }

    private static void downloadAndInstall(Activity activity, ReleaseInfo release, String token, boolean finishOnComplete) {
        boolean dark = isDarkMode(activity);
        int bgColor = dark ? 0xFF1E1F22 : 0xFFF8F9FF;
        int titleColor = dark ? 0xFFE3E3E8 : 0xFF1A1C1E;
        android.widget.LinearLayout progRoot = new android.widget.LinearLayout(activity);
        progRoot.setOrientation(android.widget.LinearLayout.VERTICAL);
        progRoot.setBackground(roundedBox(bgColor, dp(activity, 28)));
        progRoot.setPadding(dp(activity, 24), dp(activity, 24), dp(activity, 24), dp(activity, 24));
        TextView progTitle = new TextView(activity);
        progTitle.setText("업데이트 다운로드 중…");
        progTitle.setTextSize(18f);
        progTitle.setTypeface(null, android.graphics.Typeface.BOLD);
        progTitle.setTextColor(titleColor);
        progRoot.addView(progTitle);
        ProgressBar bar = new ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal);
        bar.setMax(100);
        android.widget.LinearLayout.LayoutParams barLp = new android.widget.LinearLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT);
        barLp.topMargin = dp(activity, 16);
        progRoot.addView(bar, barLp);
        AlertDialog progressDialog = new AlertDialog.Builder(activity)
                .setView(progRoot)
                .setCancelable(false)
                .create();
        if (progressDialog.getWindow() != null) {
            progressDialog.getWindow().setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT));
        }
        progressDialog.show();

        EXECUTOR.execute(() -> {
            try {
                boolean useApi = token != null && !token.isEmpty() && release.apkApiAssetUrl != null;
                String currentUrl = useApi ? release.apkApiAssetUrl : release.apkDownloadUrl;
                if (currentUrl == null || currentUrl.isEmpty()) {
                    throw new IllegalStateException("다운로드 가능한 APK가 없습니다.");
                }
                File updatesDir = new File(activity.getCacheDir(), "updates");
                if (!updatesDir.exists()) updatesDir.mkdirs();
                File[] oldFiles = updatesDir.listFiles();
                if (oldFiles != null) {
                    for (File f : oldFiles) {
                        if (f.isFile()) f.delete();
                    }
                }
                File targetFile = new File(updatesDir, release.apkFileName != null ? release.apkFileName.replaceAll("[^A-Za-z0-9._-]", "_") : "update.apk");

                HttpURLConnection conn = null;
                int sslRetries = 0;
                for (int i = 0; i < 12; i++) {
                    URL url = new URL(currentUrl);
                    if (!"https".equalsIgnoreCase(url.getProtocol())) throw new IllegalStateException("안전하지 않은 다운로드 주소");
                    HttpURLConnection next = (HttpURLConnection) url.openConnection();
                    next.setInstanceFollowRedirects(false);
                    next.setRequestMethod("GET");
                    next.setConnectTimeout(15_000);
                    next.setReadTimeout(60_000);
                    next.setRequestProperty("Accept", "application/octet-stream");
                    next.setRequestProperty("User-Agent", BuildConfig.APPLICATION_ID + "/" + BuildConfig.VERSION_NAME);
                    if (useApi && "api.github.com".equalsIgnoreCase(url.getHost())) {
                        next.setRequestProperty("Authorization", "Bearer " + token);
                    }
                    int code;
                    try {
                        code = next.getResponseCode();
                    } catch (Exception e) {
                        next.disconnect();
                        if (sslRetries < 6 && isSslCertError(e)) {
                            sslRetries++;
                            continue;
                        }
                        throw e;
                    }
                    if (code >= 300 && code < 400) {
                        String loc = next.getHeaderField("Location");
                        next.disconnect();
                        if (loc == null || loc.isEmpty()) throw new IllegalStateException("리다이렉트 위치 없음");
                        currentUrl = new URL(url, loc).toString();
                    } else {
                        conn = next;
                        break;
                    }
                }
                if (conn == null) throw new IllegalStateException("리다이렉트 횟수 초과");
                try {
                    if (conn.getResponseCode() < 200 || conn.getResponseCode() >= 300) {
                        throw new IllegalStateException("HTTP " + conn.getResponseCode());
                    }
                    long total = conn.getContentLengthLong() > 0 ? conn.getContentLengthLong() : release.apkSizeBytes;
                    long downloaded = 0L;
                    byte[] buf = new byte[16 * 1024];
                    try (InputStream in = conn.getInputStream(); FileOutputStream out = new FileOutputStream(targetFile)) {
                        int read;
                        while ((read = in.read(buf)) > 0) {
                            out.write(buf, 0, read);
                            downloaded += read;
                            if (total > 0) {
                                int pct = (int) Math.min(100, (downloaded * 100L) / total);
                                MAIN_HANDLER.post(() -> bar.setProgress(pct));
                            }
                        }
                        out.flush();
                    }
                } finally {
                    conn.disconnect();
                }

                MAIN_HANDLER.post(() -> {
                    progressDialog.dismiss();
                    if (!activity.getPackageManager().canRequestPackageInstalls()) {
                        pendingInstallFile = targetFile;
                        pendingFinishOnResume = finishOnComplete;
                        Toast.makeText(activity, "앱 설치 권한을 허용해 주세요.", Toast.LENGTH_LONG).show();
                        activity.startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                Uri.parse("package:" + activity.getPackageName())).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                    } else {
                        launchInstall(activity, targetFile);
                        if (finishOnComplete) activity.finish();
                    }
                });
            } catch (Exception e) {
                MAIN_HANDLER.post(() -> {
                    progressDialog.dismiss();
                    Toast.makeText(activity, "다운로드 실패: " + e.getMessage(), Toast.LENGTH_LONG).show();
                    if (finishOnComplete) activity.finish();
                });
            }
        });
    }

    private static void launchInstall(Activity activity, File apkFile) {
        Uri uri = FileProvider.getUriForFile(activity, activity.getPackageName() + ".fileprovider", apkFile);
        Intent intent = new Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
        activity.startActivity(intent);
    }
}
