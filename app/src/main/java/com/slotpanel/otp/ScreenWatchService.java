package com.slotpanel.otp;

import android.app.Activity;
import android.app.Notification;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.util.DisplayMetrics;
import android.view.WindowManager;

import com.google.mlkit.vision.common.InputImage;
import com.google.mlkit.vision.text.TextRecognition;
import com.google.mlkit.vision.text.TextRecognizer;
import com.google.mlkit.vision.text.latin.TextRecognizerOptions;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.ByteBuffer;
import java.util.Set;

public class ScreenWatchService extends Service {

    public static final String ACTION_START = "com.slotpanel.otp.ACTION_START_WATCH";
    public static final String ACTION_STOP = "com.slotpanel.otp.ACTION_STOP_WATCH";
    public static final String EXTRA_RESULT_CODE = "result_code";
    public static final String EXTRA_RESULT_DATA = "result_data";

    private static final long FRAME_INTERVAL_MS = 2200L;

    private static volatile boolean running = false;

    private MediaProjectionManager projectionManager;
    private MediaProjection mediaProjection;
    private VirtualDisplay virtualDisplay;
    private ImageReader imageReader;
    private HandlerThread workerThread;
    private Handler workerHandler;
    private Handler mainHandler;
    private TextRecognizer textRecognizer;

    private int captureWidth = 540;
    private int captureHeight = 960;
    private int captureDensity = 320;
    private long lastFrameMs = 0L;
    private volatile boolean ocrBusy = false;

    public static boolean isRunning() {
        return running;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        AlertHelper.createChannels(this);
        projectionManager = (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
        mainHandler = new Handler(Looper.getMainLooper());
        workerThread = new HandlerThread("NroScreenWatchWorker");
        workerThread.start();
        workerHandler = new Handler(workerThread.getLooper());
        textRecognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || ACTION_STOP.equals(intent.getAction())) {
            running = false;
            cleanupCapture();
            stopSelf();
            return START_NOT_STICKY;
        }

        if (ACTION_START.equals(intent.getAction())) {
            Notification notif = AlertHelper.buildWatchNotification(
                    this, "Đang quét ảnh & phát hiện yêu cầu xác thực/OTP"
            );
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                        AlertHelper.NOTIF_WATCH_ID,
                        notif,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                );
            } else {
                startForeground(AlertHelper.NOTIF_WATCH_ID, notif);
            }

            int resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED);
            Intent resultData;
            if (Build.VERSION.SDK_INT >= 33) {
                resultData = intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent.class);
            } else {
                resultData = intent.getParcelableExtra(EXTRA_RESULT_DATA);
            }

            if (resultCode != Activity.RESULT_OK || resultData == null || projectionManager == null) {
                running = false;
                stopSelf();
                return START_NOT_STICKY;
            }

            startCapture(resultCode, resultData);
        }

        return START_NOT_STICKY;
    }

    private void startCapture(int resultCode, Intent resultData) {
        cleanupCapture();
        computeCaptureMetrics();

        mediaProjection = projectionManager.getMediaProjection(resultCode, resultData);
        if (mediaProjection == null) {
            running = false;
            stopSelf();
            return;
        }

        mediaProjection.registerCallback(new MediaProjection.Callback() {
            @Override
            public void onStop() {
                running = false;
                cleanupCapture();
                stopSelf();
            }
        }, mainHandler);

        imageReader = ImageReader.newInstance(captureWidth, captureHeight, PixelFormat.RGBA_8888, 2);
        imageReader.setOnImageAvailableListener(this::onImageAvailable, workerHandler);

        virtualDisplay = mediaProjection.createVirtualDisplay(
                "NroSlotWatch",
                captureWidth,
                captureHeight,
                captureDensity,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                imageReader.getSurface(),
                null,
                workerHandler
        );
        running = true;
    }

    private void computeCaptureMetrics() {
        DisplayMetrics dm = getResources().getDisplayMetrics();
        captureDensity = dm.densityDpi;
        int rawW = dm.widthPixels;
        int rawH = dm.heightPixels;

        WindowManager wm = (WindowManager) getSystemService(Context.WINDOW_SERVICE);
        if (wm != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Rect bounds = wm.getMaximumWindowMetrics().getBounds();
            rawW = bounds.width();
            rawH = bounds.height();
        }

        int minSide = Math.min(rawW, rawH);
        float scale = minSide > 540 ? (540f / minSide) : 1f;
        captureWidth = Math.max(2, Math.round(rawW * scale) & ~1);
        captureHeight = Math.max(2, Math.round(rawH * scale) & ~1);
    }

    private void onImageAvailable(ImageReader reader) {
        Image image = null;
        try {
            image = reader.acquireLatestImage();
            long now = System.currentTimeMillis();
            if (image == null || ocrBusy || !running || (now - lastFrameMs) < FRAME_INTERVAL_MS) {
                return;
            }
            lastFrameMs = now;

            String activePkg = NroAccessibilityService.getActivePackage();
            if (getPackageName().equals(activePkg)) {
                return;
            }

            Image.Plane plane = image.getPlanes()[0];
            ByteBuffer buffer = plane.getBuffer();
            int pixelStride = plane.getPixelStride();
            int rowStride = plane.getRowStride();
            int imgW = image.getWidth();
            int imgH = image.getHeight();
            int rowPadding = rowStride - pixelStride * imgW;
            int fullW = imgW + rowPadding / pixelStride;

            Bitmap rawBmp = Bitmap.createBitmap(fullW, imgH, Bitmap.Config.ARGB_8888);
            rawBmp.copyPixelsFromBuffer(buffer);
            final Bitmap frameBmp = Bitmap.createBitmap(rawBmp, 0, 0, imgW, imgH);
            if (frameBmp != rawBmp) {
                rawBmp.recycle();
            }

            ocrBusy = true;
            InputImage input = InputImage.fromBitmap(frameBmp, 0);
            textRecognizer.process(input)
                    .addOnSuccessListener(visionText -> {
                        String rawText = visionText != null ? visionText.getText() : "";
                        boolean posted = workerHandler != null && workerHandler.post(() -> {
                            try {
                                handleOcrResult(frameBmp, rawText, activePkg);
                            } finally {
                                if (!frameBmp.isRecycled()) frameBmp.recycle();
                                ocrBusy = false;
                            }
                        });
                        if (!posted) {
                            if (!frameBmp.isRecycled()) frameBmp.recycle();
                            ocrBusy = false;
                        }
                    })
                    .addOnFailureListener(e -> {
                        if (!frameBmp.isRecycled()) frameBmp.recycle();
                        ocrBusy = false;
                    });
        } catch (Exception ignored) {
            ocrBusy = false;
        } finally {
            if (image != null) {
                image.close();
            }
        }
    }

    private void handleOcrResult(Bitmap bmp, String rawText, String activePkg) {
        if (AlertHelper.isOwnPanelText(rawText)) {
            return;
        }

        String resolvedPkg = (activePkg != null && !activePkg.isEmpty())
                ? activePkg
                : AlertHelper.getLastOpenedPackage();

        savePreviewJpeg(bmp, activePkg);

        if (!AlertHelper.isOtpMessage(rawText)) {
            return;
        }

        Set<String> watched = AlertHelper.getWatchedPackages();
        if (activePkg != null && !activePkg.isEmpty() && !watched.isEmpty() && !watched.contains(activePkg)) {
            return;
        }

        String snippet = AlertHelper.extractSnippet(rawText);
        String signature = resolvedPkg + "|" + AlertHelper.normalizeText(snippet);
        if (AlertHelper.canFireAlert(signature)) {
            String key = "ocr_" + System.currentTimeMillis();
            AlertHelper.triggerOtpAlert(
                    this,
                    resolvedPkg,
                    resolveAppLabel(resolvedPkg),
                    snippet,
                    key
            );
        }
    }

    private void savePreviewJpeg(Bitmap bmp, String activePkg) {
        if (bmp == null || bmp.isRecycled() || bmp.getWidth() <= 0 || bmp.getHeight() <= 0) {
            return;
        }

        Bitmap small = bmp;
        try {
            if (bmp.getWidth() > 360) {
                int targetW = 360;
                int targetH = Math.max(1, Math.round(bmp.getHeight() * (360f / bmp.getWidth())));
                small = Bitmap.createScaledBitmap(bmp, targetW, targetH, true);
            }

            writeJpeg(small, new File(getCacheDir(), "preview_latest.jpg"));

            String targetPkg = (activePkg != null && !activePkg.isEmpty()) ? activePkg : "";
            if (!targetPkg.isEmpty()) {
                String safeName = targetPkg.replaceAll("[^a-zA-Z0-9._-]", "_");
                writeJpeg(small, new File(getCacheDir(), "preview_" + safeName + ".jpg"));
            }
            AlertHelper.recordPreview(targetPkg, System.currentTimeMillis());
        } catch (Exception ignored) {
        } finally {
            if (small != bmp && !small.isRecycled()) {
                small.recycle();
            }
        }
    }

    private void writeJpeg(Bitmap bmp, File file) throws Exception {
        try (FileOutputStream fos = new FileOutputStream(file)) {
            bmp.compress(Bitmap.CompressFormat.JPEG, 58, fos);
            fos.flush();
        }
    }

    private String resolveAppLabel(String pkg) {
        if (pkg == null || pkg.isEmpty()) return "App NRO";
        try {
            PackageManager pm = getPackageManager();
            ApplicationInfo info = pm.getApplicationInfo(pkg, 0);
            return pm.getApplicationLabel(info).toString();
        } catch (Exception e) {
            return pkg;
        }
    }

    private void cleanupCapture() {
        try {
            if (virtualDisplay != null) {
                virtualDisplay.release();
            }
        } catch (Exception ignored) {
        }
        virtualDisplay = null;

        try {
            if (imageReader != null) {
                imageReader.close();
            }
        } catch (Exception ignored) {
        }
        imageReader = null;

        try {
            if (mediaProjection != null) {
                mediaProjection.stop();
            }
        } catch (Exception ignored) {
        }
        mediaProjection = null;
    }

    @Override
    public void onDestroy() {
        running = false;
        cleanupCapture();
        if (textRecognizer != null) {
            try {
                textRecognizer.close();
            } catch (Exception ignored) {
            }
            textRecognizer = null;
        }
        if (workerThread != null) {
            workerThread.quitSafely();
            workerThread = null;
        }
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
