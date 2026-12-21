package com.slotpanel.otp;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.media.AudioAttributes;
import android.media.Ringtone;
import android.media.RingtoneManager;
import android.net.Uri;
import android.os.Build;
import android.os.VibrationEffect;
import android.os.Vibrator;

import java.text.Normalizer;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.regex.Pattern;

public final class AlertHelper {

    public static final String CHANNEL_OTP_ID = "nro_otp_alert_channel";
    public static final String CHANNEL_WATCH_ID = "nro_screen_watch_channel";
    public static final int NOTIF_OTP_ID = 1001;
    public static final int NOTIF_WATCH_ID = 1002;

    public static final String EXTRA_ALERT_PACKAGE = "extra_alert_package";
    public static final String EXTRA_ALERT_MESSAGE = "extra_alert_message";
    public static final String EXTRA_ALERT_KEY = "extra_alert_key";

    private static final Pattern OTP_WORD_PATTERN =
            Pattern.compile("(?<![a-z])otp(?![a-z])");
    private static final Pattern DIACRITICS_PATTERN =
            Pattern.compile("\\p{InCombiningDiacriticalMarks}+");

    private static final long ALERT_COOLDOWN_MS = 15000L;

    private static final Set<String> watchedPackages = new CopyOnWriteArraySet<>();
    private static volatile String lastOpenedPackage = "";
    private static volatile String lastAlertPackage = "";
    private static volatile String lastAlertMessage = "";
    private static volatile String lastAlertKey = "";
    private static volatile long lastAlertTimeMs = 0L;
    private static volatile String lastPreviewPackage = "";
    private static volatile long lastPreviewTimeMs = 0L;

    private static volatile String lastCooldownSignature = "";
    private static volatile long lastCooldownMs = 0L;

    private static Ringtone currentRingtone;
    private static Vibrator activeVibrator;

    private AlertHelper() {
    }

    public static void createChannels(Context context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationManager manager = context.getSystemService(NotificationManager.class);
            if (manager == null) return;

            Uri soundUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION);
            AudioAttributes attrs = new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_NOTIFICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build();

            NotificationChannel otpChannel = new NotificationChannel(
                    CHANNEL_OTP_ID,
                    "Cảnh báo xác thực / OTP",
                    NotificationManager.IMPORTANCE_HIGH
            );
            otpChannel.setDescription("Báo chuông và rung khi game yêu cầu xác thực hoặc nhập mã OTP");
            otpChannel.enableVibration(true);
            otpChannel.setVibrationPattern(new long[]{0, 400, 200, 400, 200, 600});
            otpChannel.setSound(soundUri, attrs);
            manager.createNotificationChannel(otpChannel);

            NotificationChannel watchChannel = new NotificationChannel(
                    CHANNEL_WATCH_ID,
                    "Theo dõi màn hình NRO",
                    NotificationManager.IMPORTANCE_LOW
            );
            watchChannel.setDescription("Thông báo nền khi đang bật chế độ quét màn hình game");
            watchChannel.setSound(null, null);
            manager.createNotificationChannel(watchChannel);
        }
    }

    public static Notification buildWatchNotification(Context context, String text) {
        Intent openIntent = new Intent(context, MainActivity.class);
        openIntent.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);

        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            flags |= PendingIntent.FLAG_IMMUTABLE;
        }
        PendingIntent pi = PendingIntent.getActivity(context, NOTIF_WATCH_ID, openIntent, flags);

        Notification.Builder builder;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            builder = new Notification.Builder(context, CHANNEL_WATCH_ID);
        } else {
            builder = new Notification.Builder(context)
                    .setPriority(Notification.PRIORITY_LOW);
        }

        return builder
                .setSmallIcon(android.R.drawable.ic_menu_view)
                .setContentTitle("NRO Slot OTP Hub đang quét")
                .setContentText(text)
                .setOngoing(true)
                .setContentIntent(pi)
                .build();
    }

    public static void triggerOtpAlert(Context context, String packageName, String appLabel, String message, String alertKey) {
        createChannels(context);

        String safePkg = packageName != null ? packageName : "";
        String safeLabel = (appLabel != null && !appLabel.isEmpty()) ? appLabel : "App NRO";
        String safeMsg = (message != null && !message.isEmpty())
                ? message
                : "Game yêu cầu xác thực / nhập mã OTP";
        String safeKey = (alertKey != null && !alertKey.isEmpty())
                ? alertKey
                : "otp_" + System.currentTimeMillis();

        recordAlert(safePkg, safeMsg, safeKey);

        Intent intent = new Intent(context, MainActivity.class);
        intent.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        intent.putExtra(EXTRA_ALERT_PACKAGE, safePkg);
        intent.putExtra(EXTRA_ALERT_MESSAGE, safeMsg);
        intent.putExtra(EXTRA_ALERT_KEY, safeKey);

        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            flags |= PendingIntent.FLAG_IMMUTABLE;
        }
        PendingIntent pendingIntent = PendingIntent.getActivity(context, NOTIF_OTP_ID, intent, flags);

        Notification.Builder builder;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            builder = new Notification.Builder(context, CHANNEL_OTP_ID);
        } else {
            builder = new Notification.Builder(context)
                    .setPriority(Notification.PRIORITY_HIGH);
        }

        String title = "Cần nhập mã: " + safeLabel;
        Notification notification = builder
                .setSmallIcon(android.R.drawable.ic_dialog_alert)
                .setContentTitle(title)
                .setContentText(safeMsg)
                .setStyle(new Notification.BigTextStyle().bigText(safeMsg))
                .setAutoCancel(true)
                .setContentIntent(pendingIntent)
                .build();

        NotificationManager manager =
                (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
        if (manager != null) {
            manager.notify(NOTIF_OTP_ID, notification);
        }

        playAlarmAndVibrate(context);
    }

    public static synchronized void playAlarmAndVibrate(Context context) {
        stopAlarm(context);
        Context appCtx = context.getApplicationContext();

        try {
            Uri alarmUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM);
            if (alarmUri == null) {
                alarmUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION);
            }
            currentRingtone = RingtoneManager.getRingtone(appCtx, alarmUri);
            if (currentRingtone != null) {
                currentRingtone.play();
            }
        } catch (Exception ignored) {
        }

        try {
            activeVibrator = (Vibrator) appCtx.getSystemService(Context.VIBRATOR_SERVICE);
            if (activeVibrator != null && activeVibrator.hasVibrator()) {
                long[] pattern = {0, 400, 200, 400, 200, 600};
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    activeVibrator.vibrate(VibrationEffect.createWaveform(pattern, -1));
                } else {
                    activeVibrator.vibrate(pattern, -1);
                }
            }
        } catch (Exception ignored) {
        }
    }

    public static synchronized void stopAlarm(Context context) {
        try {
            if (currentRingtone != null && currentRingtone.isPlaying()) {
                currentRingtone.stop();
            }
        } catch (Exception ignored) {
        }
        currentRingtone = null;

        try {
            if (activeVibrator != null) {
                activeVibrator.cancel();
            } else if (context != null) {
                Vibrator v = (Vibrator) context.getApplicationContext().getSystemService(Context.VIBRATOR_SERVICE);
                if (v != null) v.cancel();
            }
        } catch (Exception ignored) {
        }
        activeVibrator = null;
    }

    public static synchronized boolean canFireAlert(String signature) {
        long now = System.currentTimeMillis();
        String sig = signature != null ? signature : "";
        if (sig.equals(lastCooldownSignature) && (now - lastCooldownMs) < ALERT_COOLDOWN_MS) {
            return false;
        }
        lastCooldownSignature = sig;
        lastCooldownMs = now;
        return true;
    }

    public static String normalizeText(String raw) {
        if (raw == null) return "";
        String replaced = raw.replace('\u0111', 'd').replace('\u0110', 'D');
        String normalized = Normalizer.normalize(replaced, Normalizer.Form.NFD);
        String noMarks = DIACRITICS_PATTERN.matcher(normalized).replaceAll("");
        return noMarks.toLowerCase(Locale.ROOT).replaceAll("\\s+", " ").trim();
    }

    public static boolean isOwnPanelText(String raw) {
        String norm = normalizeText(raw);
        if (norm.isEmpty()) return false;
        int hits = 0;
        if (norm.contains("nro slot otp hub")) hits += 2;
        if (norm.contains("o nhap chu se hien o day")) hits += 2;
        if (norm.contains("tat slot")) hits++;
        if (norm.contains("khoi dong lai")) hits++;
        if (norm.contains("dang nhap lai")) hits++;
        if (norm.contains("quet & chon app")) hits += 2;
        if (norm.contains("quet man hinh")) hits++;
        return hits >= 2;
    }

    public static boolean isOtpMessage(String raw) {
        String norm = normalizeText(raw);
        if (norm.isEmpty()) return false;

        if (norm.contains("xac thuc") && (
                norm.contains("dien thoai")
                        || norm.contains("tai khoan")
                        || norm.contains("tiep tuc")
                        || norm.contains("sdt")
                        || norm.contains("ma")
        )) {
            return true;
        }
        if (OTP_WORD_PATTERN.matcher(norm).find()) {
            return true;
        }
        if (norm.contains("ma xac nhan")
                || norm.contains("nhap ma xac")
                || norm.contains("so dien thoai de tiep tuc")) {
            return true;
        }
        return false;
    }

    public static String extractSnippet(String raw) {
        if (raw == null) return "Game yêu cầu xác thực / nhập mã OTP";
        String[] lines = raw.split("\\r?\\n");
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i].trim();
            if (!line.isEmpty() && isOtpMessage(line)) {
                String combined = line;
                if (combined.length() < 32 && i + 1 < lines.length) {
                    combined = combined + " " + lines[i + 1].trim();
                }
                return combined.length() > 140 ? combined.substring(0, 140) + "..." : combined;
            }
        }
        String compact = raw.replaceAll("\\s+", " ").trim();
        if (compact.isEmpty()) return "Game yêu cầu xác thực / nhập mã OTP";
        return compact.length() > 140 ? compact.substring(0, 140) + "..." : compact;
    }

    public static void setWatchedPackages(Set<String> packages) {
        watchedPackages.clear();
        if (packages != null) {
            for (String p : packages) {
                if (p != null && !p.trim().isEmpty()) {
                    watchedPackages.add(p.trim());
                }
            }
        }
    }

    public static Set<String> getWatchedPackages() {
        return new HashSet<>(watchedPackages);
    }

    public static void setLastOpenedPackage(String pkg) {
        lastOpenedPackage = pkg != null ? pkg : "";
    }

    public static String getLastOpenedPackage() {
        return lastOpenedPackage;
    }

    public static void recordAlert(String pkg, String msg, String key) {
        lastAlertPackage = pkg != null ? pkg : "";
        lastAlertMessage = msg != null ? msg : "";
        lastAlertKey = key != null ? key : "";
        lastAlertTimeMs = System.currentTimeMillis();
    }

    public static void clearAlert() {
        lastAlertPackage = "";
        lastAlertMessage = "";
        lastAlertKey = "";
        lastAlertTimeMs = 0L;
    }

    public static String getLastAlertPackage() {
        return lastAlertPackage;
    }

    public static String getLastAlertMessage() {
        return lastAlertMessage;
    }

    public static String getLastAlertKey() {
        return lastAlertKey;
    }

    public static long getLastAlertTimeMs() {
        return lastAlertTimeMs;
    }

    public static void recordPreview(String pkg, long timeMs) {
        lastPreviewPackage = pkg != null ? pkg : "";
        lastPreviewTimeMs = timeMs;
    }

    public static String getLastPreviewPackage() {
        return lastPreviewPackage;
    }

    public static long getLastPreviewTimeMs() {
        return lastPreviewTimeMs;
    }
}
