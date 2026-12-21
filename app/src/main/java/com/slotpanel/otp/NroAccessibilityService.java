package com.slotpanel.otp;

import android.accessibilityservice.AccessibilityService;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

import java.util.Locale;
import java.util.Set;

public class NroAccessibilityService extends AccessibilityService {

    private static volatile NroAccessibilityService instance;
    private static volatile String activePackage = "";

    public static boolean isConnected() {
        return instance != null;
    }

    public static String getActivePackage() {
        return activePackage;
    }

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        instance = this;
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event == null) return;

        CharSequence pkgSeq = event.getPackageName();
        String pkg = pkgSeq != null ? pkgSeq.toString() : "";

        if (event.getEventType() == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && !pkg.isEmpty()) {
            if (!isIgnoredOverlayPackage(pkg)) {
                activePackage = pkg;
            }
        }

        if (activePackage.isEmpty() || activePackage.equals(getPackageName())) {
            return;
        }

        Set<String> watched = AlertHelper.getWatchedPackages();
        if (!watched.isEmpty() && !watched.contains(activePackage)) {
            return;
        }

        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) return;

        StringBuilder collected = new StringBuilder();
        collectText(root, collected, 0, new int[]{0});
        String text = collected.toString();

        if (!text.isEmpty() && !AlertHelper.isOwnPanelText(text) && AlertHelper.isOtpMessage(text)) {
            String snippet = AlertHelper.extractSnippet(text);
            String signature = activePackage + "|" + AlertHelper.normalizeText(snippet);
            if (AlertHelper.canFireAlert(signature)) {
                String key = "a11y_" + System.currentTimeMillis();
                AlertHelper.triggerOtpAlert(this, activePackage, resolveAppLabel(activePackage), snippet, key);
            }
        }
    }

    @Override
    public void onInterrupt() {
    }

    @Override
    public void onDestroy() {
        instance = null;
        super.onDestroy();
    }

    public static boolean pasteTextToFocusedNode(String text) {
        NroAccessibilityService svc = instance;
        if (svc == null || text == null) return false;

        AccessibilityNodeInfo root = svc.getRootInActiveWindow();
        if (root == null) return false;

        AccessibilityNodeInfo target = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
        if (target == null || !target.isEditable()) {
            target = findEditableNode(root, 0, new int[]{0});
        }
        if (target == null) return false;

        Bundle args = new Bundle();
        args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text);
        return target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args);
    }

    private boolean isIgnoredOverlayPackage(String pkg) {
        String lower = pkg.toLowerCase(Locale.ROOT);
        return lower.equals("com.android.systemui")
                || lower.contains("inputmethod")
                || lower.contains("gboard")
                || lower.contains("honeyboard")
                || lower.contains("labankey")
                || lower.contains("touchpal")
                || lower.contains("kika");
    }

    private void collectText(AccessibilityNodeInfo node, StringBuilder sb, int depth, int[] count) {
        if (node == null || depth > 14 || count[0] > 120) return;
        count[0]++;

        CharSequence text = node.getText();
        if (text != null && text.length() > 0) {
            sb.append(text).append('\n');
        }
        CharSequence desc = node.getContentDescription();
        if (desc != null && desc.length() > 0) {
            sb.append(desc).append('\n');
        }

        int childCount = node.getChildCount();
        for (int i = 0; i < childCount; i++) {
            collectText(node.getChild(i), sb, depth + 1, count);
        }
    }

    private static AccessibilityNodeInfo findEditableNode(AccessibilityNodeInfo node, int depth, int[] count) {
        if (node == null || depth > 14 || count[0] > 120) return null;
        count[0]++;

        if (node.isEditable()) return node;

        int childCount = node.getChildCount();
        for (int i = 0; i < childCount; i++) {
            AccessibilityNodeInfo found = findEditableNode(node.getChild(i), depth + 1, count);
            if (found != null) return found;
        }
        return null;
    }

    private String resolveAppLabel(String pkg) {
        try {
            PackageManager pm = getPackageManager();
            ApplicationInfo info = pm.getApplicationInfo(pkg, 0);
            return pm.getApplicationLabel(info).toString();
        } catch (Exception e) {
            return pkg;
        }
    }
}
