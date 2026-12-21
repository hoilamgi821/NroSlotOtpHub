package com.slotpanel.otp;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.ActivityManager;
import android.app.NotificationManager;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.drawable.Drawable;
import android.media.projection.MediaProjectionManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.Base64;
import android.webkit.JavascriptInterface;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends Activity {

    private static final String PREFS_NAME = "nro_slot_hub_prefs";
    private static final String KEY_SLOTS_JSON = "slots_json";

    private static final int REQ_NOTIF_PERMISSION = 2001;
    private static final int REQ_MEDIA_PROJECTION = 2002;

    private WebView webView;
    private SharedPreferences prefs;
    private MediaProjectionManager projectionManager;
    private ExecutorService executor;
    private Handler mainHandler;
    private final Map<String, String> iconCache = new HashMap<>();

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        AlertHelper.createChannels(this);
        prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
        projectionManager = (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
        executor = Executors.newSingleThreadExecutor();
        mainHandler = new Handler(Looper.getMainLooper());

        syncWatchedPackagesFromPrefs();
        requestNotificationPermissionIfNeeded();

        webView = new WebView(this);
        setContentView(webView);

        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setAllowFileAccess(true);
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);

        webView.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageFinished(WebView view, String url) {
                super.onPageFinished(view, url);
                dispatchAlertFromIntent(getIntent());
            }
        });
        webView.addJavascriptInterface(new AndroidBridge(), "AndroidBridge");
        webView.loadUrl("file:///android_asset/index.html");
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        dispatchAlertFromIntent(intent);
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (webView != null) {
            webView.evaluateJavascript("window.syncNativeState && window.syncNativeState();", null);
        }
    }

    private void dispatchAlertFromIntent(Intent intent) {
        if (intent == null || webView == null) return;
        String key = intent.getStringExtra(AlertHelper.EXTRA_ALERT_KEY);
        if (key == null || key.isEmpty()) return;

        String pkg = intent.getStringExtra(AlertHelper.EXTRA_ALERT_PACKAGE);
        String msg = intent.getStringExtra(AlertHelper.EXTRA_ALERT_MESSAGE);
        if (pkg == null) pkg = "";
        if (msg == null) msg = "Game yêu cầu xác thực / nhập mã OTP";

        AlertHelper.recordAlert(pkg, msg, key);
        String js = "window.onNativeOtpAlert && window.onNativeOtpAlert("
                + JSONObject.quote(pkg) + ","
                + JSONObject.quote(msg) + ","
                + JSONObject.quote(key) + ");";
        webView.evaluateJavascript(js, null);
    }

    private void requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= 33) {
            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                    != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(
                        new String[]{Manifest.permission.POST_NOTIFICATIONS},
                        REQ_NOTIF_PERMISSION
                );
            }
        }
    }

    private boolean isNotificationGranted() {
        if (Build.VERSION.SDK_INT >= 33) {
            return checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                    == PackageManager.PERMISSION_GRANTED;
        }
        return true;
    }

    private void syncWatchedPackagesFromPrefs() {
        String raw = prefs.getString(KEY_SLOTS_JSON, "[]");
        Set<String> pkgs = new HashSet<>();
        try {
            JSONArray arr = new JSONArray(raw);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject obj = arr.optJSONObject(i);
                if (obj == null) continue;
                String mode = obj.optString("mode", "local");
                String pkg = obj.optString("packageName", "").trim();
                if ("local".equals(mode) && !pkg.isEmpty()) {
                    pkgs.add(pkg);
                }
            }
        } catch (Exception ignored) {
        }
        AlertHelper.setWatchedPackages(pkgs);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_MEDIA_PROJECTION) {
            if (resultCode == RESULT_OK && data != null) {
                Intent svc = new Intent(this, ScreenWatchService.class);
                svc.setAction(ScreenWatchService.ACTION_START);
                svc.putExtra(ScreenWatchService.EXTRA_RESULT_CODE, resultCode);
                svc.putExtra(ScreenWatchService.EXTRA_RESULT_DATA, data);
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    startForegroundService(svc);
                } else {
                    startService(svc);
                }
                Toast.makeText(this, "Đã bật quét màn hình tìm mã OTP!", Toast.LENGTH_SHORT).show();
            } else {
                Toast.makeText(this, "Bạn đã hủy quyền quay màn hình", Toast.LENGTH_SHORT).show();
            }
            mainHandler.postDelayed(() -> {
                if (webView != null) {
                    webView.evaluateJavascript("window.syncNativeState && window.syncNativeState();", null);
                }
            }, 500L);
        }
    }

    private boolean isNroCandidate(String label, String pkg) {
        String norm = AlertHelper.normalizeText(label + " " + pkg);
        return norm.contains("nro")
                || norm.contains("ngocrong")
                || norm.contains("ngoc rong")
                || norm.contains("ngoc_rong")
                || norm.contains("teamobi")
                || norm.contains("dragonball")
                || norm.contains("dragon ball")
                || norm.contains("chuberong")
                || norm.contains("chu be rong")
                || norm.contains("saiyan")
                || norm.contains("namec")
                || norm.contains("xayda");
    }

    private String loadIconDataUri(String packageName) {
        synchronized (iconCache) {
            if (iconCache.containsKey(packageName)) {
                return iconCache.get(packageName);
            }
        }
        try {
            Drawable d = getPackageManager().getApplicationIcon(packageName);
            Bitmap bmp = Bitmap.createBitmap(72, 72, Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(bmp);
            d.setBounds(0, 0, canvas.getWidth(), canvas.getHeight());
            d.draw(canvas);
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            bmp.compress(Bitmap.CompressFormat.PNG, 90, baos);
            bmp.recycle();
            String uri = "data:image/png;base64,"
                    + Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP);
            synchronized (iconCache) {
                iconCache.put(packageName, uri);
            }
            return uri;
        } catch (Exception e) {
            return "";
        }
    }

    private String readPreviewDataUri(String packageName) {
        File cacheDir = getCacheDir();
        File target = null;

        if (packageName != null && !packageName.isEmpty()) {
            String safeName = packageName.replaceAll("[^a-zA-Z0-9._-]", "_");
            File pkgFile = new File(cacheDir, "preview_" + safeName + ".jpg");
            if (pkgFile.exists()) {
                target = pkgFile;
            } else if (packageName.equals(AlertHelper.getLastPreviewPackage())
                    || packageName.equals(AlertHelper.getLastOpenedPackage())) {
                File latest = new File(cacheDir, "preview_latest.jpg");
                if (latest.exists()) target = latest;
            }
        } else {
            File latest = new File(cacheDir, "preview_latest.jpg");
            if (latest.exists()) target = latest;
        }

        if (target == null) return "";

        try (FileInputStream fis = new FileInputStream(target)) {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int read;
            while ((read = fis.read(buf)) != -1) {
                baos.write(buf, 0, read);
            }
            return "data:image/jpeg;base64,"
                    + Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP);
        } catch (Exception e) {
            return "";
        }
    }

    private void copyToClipboard(String text) {
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText("NRO_OTP", text));
        }
    }

    private void openInstalledApp(String packageName) {
        if (packageName == null || packageName.isEmpty()) {
            Toast.makeText(this, "Chưa chọn app NRO", Toast.LENGTH_SHORT).show();
            return;
        }
        try {
            Intent launch = getPackageManager().getLaunchIntentForPackage(packageName);
            if (launch == null) {
                Toast.makeText(this, "Không tìm thấy app: " + packageName, Toast.LENGTH_SHORT).show();
                return;
            }
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
            AlertHelper.setLastOpenedPackage(packageName);
            startActivity(launch);
        } catch (Exception e) {
            Toast.makeText(this, "Không mở được app: " + packageName, Toast.LENGTH_SHORT).show();
        }
    }

    private void openPackageDetails(String packageName) {
        try {
            Intent intent = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
            intent.setData(Uri.parse("package:" + packageName));
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(intent);
        } catch (Exception e) {
            Toast.makeText(this, "Không mở được trang Thông tin ứng dụng", Toast.LENGTH_SHORT).show();
        }
    }

    @Override
    protected void onDestroy() {
        if (executor != null) {
            executor.shutdownNow();
        }
        super.onDestroy();
    }

    private static class AppEntry {
        final String packageName;
        final String label;
        final boolean isNro;

        AppEntry(String packageName, String label, boolean isNro) {
            this.packageName = packageName;
            this.label = label;
            this.isNro = isNro;
        }
    }

    private class AndroidBridge {

        @JavascriptInterface
        public String getSystemState() {
            try {
                JSONObject obj = new JSONObject();
                obj.put("screenWatchRunning", ScreenWatchService.isRunning());
                obj.put("accessibilityEnabled", NroAccessibilityService.isConnected());
                obj.put("notificationGranted", isNotificationGranted());
                obj.put("activePackage", NroAccessibilityService.getActivePackage());
                obj.put("lastOpenedPackage", AlertHelper.getLastOpenedPackage());
                obj.put("previewPackage", AlertHelper.getLastPreviewPackage());
                obj.put("previewTimeMs", AlertHelper.getLastPreviewTimeMs());

                JSONObject alert = new JSONObject();
                alert.put("packageName", AlertHelper.getLastAlertPackage());
                alert.put("message", AlertHelper.getLastAlertMessage());
                alert.put("key", AlertHelper.getLastAlertKey());
                alert.put("timeMs", AlertHelper.getLastAlertTimeMs());
                obj.put("alert", alert);

                return obj.toString();
            } catch (Exception e) {
                return "{}";
            }
        }

        @JavascriptInterface
        public void scanInstalledAppsAsync() {
            executor.execute(() -> {
                PackageManager pm = getPackageManager();
                Intent mainIntent = new Intent(Intent.ACTION_MAIN, null);
                mainIntent.addCategory(Intent.CATEGORY_LAUNCHER);

                List<ResolveInfo> list = pm.queryIntentActivities(mainIntent, 0);
                Set<String> seen = new HashSet<>();
                List<AppEntry> entries = new ArrayList<>();
                String myPkg = getPackageName();

                for (ResolveInfo ri : list) {
                    if (ri.activityInfo == null) continue;
                    String pkg = ri.activityInfo.packageName;
                    if (pkg == null || pkg.equals(myPkg) || seen.contains(pkg)) continue;
                    seen.add(pkg);
                    CharSequence labelSeq = ri.loadLabel(pm);
                    String label = labelSeq != null ? labelSeq.toString().trim() : pkg;
                    entries.add(new AppEntry(pkg, label, isNroCandidate(label, pkg)));
                }

                Collections.sort(entries, (a, b) -> {
                    if (a.isNro != b.isNro) return a.isNro ? -1 : 1;
                    return a.label.compareToIgnoreCase(b.label);
                });

                JSONArray arr = new JSONArray();
                try {
                    for (AppEntry e : entries) {
                        JSONObject item = new JSONObject();
                        item.put("packageName", e.packageName);
                        item.put("label", e.label);
                        item.put("isNro", e.isNro);
                        if (e.isNro) {
                            item.put("icon", loadIconDataUri(e.packageName));
                        } else {
                            item.put("icon", "");
                        }
                        arr.put(item);
                    }
                } catch (Exception ignored) {
                }

                String jsonStr = arr.toString();
                mainHandler.post(() -> {
                    if (webView != null) {
                        String js = "window.onAppsScanned && window.onAppsScanned(JSON.parse("
                                + JSONObject.quote(jsonStr) + "));";
                        webView.evaluateJavascript(js, null);
                    }
                });
            });
        }

        @JavascriptInterface
        public String getAppIcon(String packageName) {
            if (packageName == null || packageName.isEmpty()) return "";
            return loadIconDataUri(packageName);
        }

        @JavascriptInterface
        public String getSlotsJson() {
            return prefs.getString(KEY_SLOTS_JSON, "[]");
        }

        @JavascriptInterface
        public void saveSlotsJson(String json) {
            prefs.edit().putString(KEY_SLOTS_JSON, json != null ? json : "[]").apply();
            syncWatchedPackagesFromPrefs();
        }

        @JavascriptInterface
        public void launchApp(String packageName) {
            mainHandler.post(() -> openInstalledApp(packageName));
        }

        @JavascriptInterface
        public void openAppInfo(String packageName) {
            mainHandler.post(() -> {
                Toast.makeText(MainActivity.this,
                        "Bấm 'Buộc dừng' để tắt hẳn slot game", Toast.LENGTH_LONG).show();
                openPackageDetails(packageName);
            });
        }

        @JavascriptInterface
        public void restartApp(String packageName) {
            mainHandler.post(() -> {
                try {
                    ActivityManager am = (ActivityManager) getSystemService(Context.ACTIVITY_SERVICE);
                    if (am != null) {
                        am.killBackgroundProcesses(packageName);
                    }
                } catch (Exception ignored) {
                }
                Toast.makeText(MainActivity.this, "Đang mở lại app NRO...", Toast.LENGTH_SHORT).show();
                openInstalledApp(packageName);
            });
        }

        @JavascriptInterface
        public void requestScreenWatch() {
            mainHandler.post(() -> {
                if (!isNotificationGranted()) {
                    requestNotificationPermissionIfNeeded();
                }
                if (projectionManager == null) {
                    Toast.makeText(MainActivity.this,
                            "Máy không hỗ trợ chụp màn hình MediaProjection", Toast.LENGTH_SHORT).show();
                    return;
                }
                Intent captureIntent = projectionManager.createScreenCaptureIntent();
                startActivityForResult(captureIntent, REQ_MEDIA_PROJECTION);
            });
        }

        @JavascriptInterface
        public void stopScreenWatch() {
            mainHandler.post(() -> {
                Intent svc = new Intent(MainActivity.this, ScreenWatchService.class);
                svc.setAction(ScreenWatchService.ACTION_STOP);
                startService(svc);
                Toast.makeText(MainActivity.this, "Đã tắt quét màn hình", Toast.LENGTH_SHORT).show();
            });
        }

        @JavascriptInterface
        public void openAccessibilitySettings() {
            mainHandler.post(() -> {
                Toast.makeText(MainActivity.this,
                        "Tìm mục 'NRO Slot OTP Hub' để bật (nếu bị mờ, bấm Thông tin app này > Cho phép cài đặt bị hạn chế)",
                        Toast.LENGTH_LONG).show();
                try {
                    startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
                } catch (Exception ignored) {
                }
            });
        }

        @JavascriptInterface
        public void openOwnAppInfo() {
            mainHandler.post(() -> openPackageDetails(getPackageName()));
        }

        @JavascriptInterface
        public String getPreviewBase64(String packageName) {
            return readPreviewDataUri(packageName);
        }

        @JavascriptInterface
        public void sendManualCodeToApp(String packageName, String code) {
            mainHandler.post(() -> {
                AlertHelper.stopAlarm(MainActivity.this);
                AlertHelper.clearAlert();
                NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
                if (nm != null) nm.cancel(AlertHelper.NOTIF_OTP_ID);

                copyToClipboard(code);
                if (packageName == null || packageName.isEmpty()) {
                    Toast.makeText(MainActivity.this, "Đã copy mã bạn nhập!", Toast.LENGTH_SHORT).show();
                    return;
                }

                openInstalledApp(packageName);

                mainHandler.postDelayed(() -> {
                    boolean pasted = false;
                    if (NroAccessibilityService.isConnected()
                            && packageName.equals(NroAccessibilityService.getActivePackage())) {
                        pasted = NroAccessibilityService.pasteTextToFocusedNode(code);
                    }
                    if (pasted) {
                        Toast.makeText(MainActivity.this,
                                "Đã điền mã bạn gõ — bấm OK trong game để xác nhận!",
                                Toast.LENGTH_LONG).show();
                    } else {
                        Toast.makeText(MainActivity.this,
                                "Đã copy mã '" + code + "' — dán vào ô nhập trong game!",
                                Toast.LENGTH_LONG).show();
                    }
                }, 950L);
            });
        }

        @JavascriptInterface
        public void triggerTestAlert(String packageName, String label) {
            mainHandler.post(() -> {
                String key = "demo_" + System.currentTimeMillis();
                AlertHelper.triggerOtpAlert(
                        MainActivity.this,
                        packageName != null ? packageName : "",
                        label != null && !label.isEmpty() ? label : "NRO Test",
                        "Bạn cần xác thực số điện thoại để tiếp tục chơi",
                        key
                );
                if (webView != null) {
                    String js = "window.onNativeOtpAlert && window.onNativeOtpAlert("
                            + JSONObject.quote(packageName != null ? packageName : "") + ","
                            + JSONObject.quote("Bạn cần xác thực số điện thoại để tiếp tục chơi") + ","
                            + JSONObject.quote(key) + ");";
                    webView.evaluateJavascript(js, null);
                }
            });
        }

        @JavascriptInterface
        public void clearAlert() {
            mainHandler.post(() -> {
                AlertHelper.stopAlarm(MainActivity.this);
                AlertHelper.clearAlert();
                NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
                if (nm != null) nm.cancel(AlertHelper.NOTIF_OTP_ID);
            });
        }

        @JavascriptInterface
        public void stopAlarm() {
            mainHandler.post(() -> AlertHelper.stopAlarm(MainActivity.this));
        }

        @JavascriptInterface
        public void showToast(String msg) {
            mainHandler.post(() -> Toast.makeText(MainActivity.this, msg, Toast.LENGTH_SHORT).show());
        }
    }
}
