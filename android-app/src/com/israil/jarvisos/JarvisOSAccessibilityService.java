package com.israil.jarvisos;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.graphics.Path;
import android.os.Bundle;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

/**
 * Device UI Automation & Banking Shield for JarvisOS.
 */
public class JarvisOSAccessibilityService extends AccessibilityService {
    public static volatile JarvisOSAccessibilityService instance;
    private static final Set<String> BANKING_PACKAGES = new HashSet<>(Arrays.asList(
            "net.one97.paytm", "com.phonepe.app", "com.google.android.apps.nbu.paisa.user",
            "in.org.npci.upiapp", "com.csam.icici.bank.imobile", "com.sbi.lotusintouch",
            "com.snapwork.hdfc", "com.axis.mobile", "com.msf.kbank.mobile"
    ));
    private volatile String currentPkg = "";

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        instance = this;
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event != null && event.getPackageName() != null) {
            currentPkg = event.getPackageName().toString();
        }
    }

    @Override
    public void onInterrupt() {
        // Keep ready cleanly
    }

    @Override
    public void onDestroy() {
        super.onDestroy();
        if (instance == this) instance = null;
    }

    public boolean isBankingProtected() {
        if (currentPkg == null) return false;
        String low = currentPkg.toLowerCase();
        return BANKING_PACKAGES.contains(low) || low.contains("paytm") || low.contains("upi") || low.contains("bank");
    }

    public String dumpScreenSummary(boolean shieldEnabled) {
        if (shieldEnabled && isBankingProtected()) {
            return "{\"ok\":false,\"shield\":true,\"message\":\"Banking Shield paused automation inside " + currentPkg + "\"}";
        }
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) return "{\"ok\":false,\"error\":\"No active window\"}";
        JSONArray nodes = new JSONArray();
        collectNodes(root, nodes, 0);
        JSONObject out = new JSONObject();
        try {
            out.put("ok", true);
            out.put("package", currentPkg);
            out.put("elements", nodes);
        } catch (Exception ignored) {}
        return out.toString();
    }

    private void collectNodes(AccessibilityNodeInfo node, JSONArray out, int depth) {
        if (node == null || out.length() >= 45 || depth > 14) return;
        CharSequence txt = node.getText();
        CharSequence desc = node.getContentDescription();
        if ((txt != null && txt.length() > 0) || (desc != null && desc.length() > 0) || node.isClickable()) {
            try {
                JSONObject o = new JSONObject();
                if (txt != null) o.put("text", txt.toString());
                if (desc != null) o.put("desc", desc.toString());
                o.put("clickable", node.isClickable());
                o.put("editable", node.isEditable());
                out.put(o);
            } catch (Exception ignored) {}
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            collectNodes(node.getChild(i), out, depth + 1);
        }
    }

    public boolean clickText(String query, boolean shieldEnabled) {
        if (shieldEnabled && isBankingProtected()) return false;
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null || query == null) return false;
        return clickRecursive(root, query.toLowerCase());
    }

    private boolean clickRecursive(AccessibilityNodeInfo node, String lowQuery) {
        if (node == null) return false;
        String t = node.getText() != null ? node.getText().toString().toLowerCase() : "";
        String d = node.getContentDescription() != null ? node.getContentDescription().toString().toLowerCase() : "";
        if ((t.contains(lowQuery) || d.contains(lowQuery)) && node.isClickable()) {
            return node.performAction(AccessibilityNodeInfo.ACTION_CLICK);
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            if (clickRecursive(node.getChild(i), lowQuery)) return true;
        }
        return false;
    }

    public boolean tapXY(float x, float y) {
        Path path = new Path();
        path.moveTo(x, y);
        GestureDescription.StrokeDescription stroke = new GestureDescription.StrokeDescription(path, 0, 60);
        return dispatchGesture(new GestureDescription.Builder().addStroke(stroke).build(), null, null);
    }

    public boolean typeFocused(String text) {
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) return false;
        AccessibilityNodeInfo focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
        if (focused == null) return false;
        Bundle args = new Bundle();
        args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text);
        return focused.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args);
    }
}
