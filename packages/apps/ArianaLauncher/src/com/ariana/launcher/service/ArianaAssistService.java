package com.ariana.launcher.service;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.graphics.Rect;
import android.os.Build;
import android.util.Log;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

public class ArianaAssistService extends AccessibilityService {

    private static final String TAG = "ArianaAssist";
    private static final int MAX_TREE_DEPTH = 30;
    private static final int MAX_NODES = 2000;

    private static volatile ArianaAssistService sInstance;

    private final Object mStateLock = new Object();
    private String mCurrentPackage = "";
    private String mCurrentActivity = "";
    private long mLastEventTimestamp = 0;

    public static ArianaAssistService getInstance() {
        return sInstance;
    }

    @Override
    public void onServiceConnected() {
        super.onServiceConnected();
        sInstance = this;

        AccessibilityServiceInfo info = new AccessibilityServiceInfo();
        info.eventTypes = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
                | AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED;
        info.feedbackType = AccessibilityServiceInfo.FEEDBACK_GENERIC;
        info.flags = AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
                | AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
                | AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS;
        info.notificationTimeout = 150;
        setServiceInfo(info);

        Log.i(TAG, "ArianaAssistService connected");
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event == null) {
            return;
        }

        int eventType = event.getEventType();

        synchronized (mStateLock) {
            mLastEventTimestamp = System.currentTimeMillis();

            if (eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
                CharSequence pkg = event.getPackageName();
                CharSequence cls = event.getClassName();
                if (pkg != null) {
                    mCurrentPackage = pkg.toString();
                }
                if (cls != null) {
                    mCurrentActivity = cls.toString();
                }
            }
        }
    }

    @Override
    public void onInterrupt() {
        Log.w(TAG, "ArianaAssistService interrupted");
    }

    @Override
    public void onDestroy() {
        sInstance = null;
        super.onDestroy();
    }

    /**
     * Captures the full screen context as a JSON string.
     * Thread-safe; call from any thread.
     */
    public String captureScreenContext() {
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) {
            Log.w(TAG, "captureScreenContext: root is null");
            return buildEmptyContext();
        }

        try {
            JSONObject context = new JSONObject();
            synchronized (mStateLock) {
                context.put("timestamp", System.currentTimeMillis());
                context.put("package", mCurrentPackage);
                context.put("activity", mCurrentActivity);
            }

            int[] counter = new int[]{0};
            JSONArray nodes = new JSONArray();
            serializeNode(root, nodes, 0, counter);
            context.put("nodes", nodes);
            context.put("node_count", counter[0]);

            return context.toString();
        } catch (JSONException e) {
            Log.e(TAG, "JSON serialization failed", e);
            return buildEmptyContext();
        } finally {
            root.recycle();
        }
    }

    private void serializeNode(AccessibilityNodeInfo node, JSONArray output,
                               int depth, int[] counter) throws JSONException {
        if (node == null || depth > MAX_TREE_DEPTH || counter[0] >= MAX_NODES) {
            return;
        }
        counter[0]++;

        JSONObject obj = new JSONObject();

        CharSequence className = node.getClassName();
        obj.put("class", className != null ? className.toString() : "");

        CharSequence text = node.getText();
        if (text != null && text.length() > 0) {
            obj.put("text", text.toString());
        }

        CharSequence desc = node.getContentDescription();
        if (desc != null && desc.length() > 0) {
            obj.put("desc", desc.toString());
        }

        Rect bounds = new Rect();
        node.getBoundsInScreen(bounds);
        JSONObject boundsObj = new JSONObject();
        boundsObj.put("left", bounds.left);
        boundsObj.put("top", bounds.top);
        boundsObj.put("right", bounds.right);
        boundsObj.put("bottom", bounds.bottom);
        obj.put("bounds", boundsObj);

        if (node.isClickable()) {
            obj.put("clickable", true);
        }
        if (node.isScrollable()) {
            obj.put("scrollable", true);
        }
        if (!node.isEnabled()) {
            obj.put("enabled", false);
        }
        if (node.isChecked()) {
            obj.put("checked", true);
        }
        if (node.isFocusable()) {
            obj.put("focusable", true);
        }
        if (node.isEditable()) {
            obj.put("editable", true);
        }

        String viewId = node.getViewIdResourceName();
        if (viewId != null && viewId.length() > 0) {
            obj.put("id", viewId);
        }

        int childCount = node.getChildCount();
        if (childCount > 0) {
            JSONArray children = new JSONArray();
            for (int i = 0; i < childCount; i++) {
                AccessibilityNodeInfo child = node.getChild(i);
                if (child != null) {
                    try {
                        serializeNode(child, children, depth + 1, counter);
                    } finally {
                        child.recycle();
                    }
                }
            }
            if (children.length() > 0) {
                obj.put("children", children);
            }
        }

        output.put(obj);
    }

    /**
     * Finds the first node whose text contains the given string (case-insensitive).
     * Caller MUST recycle the returned node.
     */
    public AccessibilityNodeInfo findNodeByText(String text) {
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null || text == null) {
            return null;
        }

        List<AccessibilityNodeInfo> found = root.findAccessibilityNodeInfosByText(text);
        AccessibilityNodeInfo result = null;
        if (found != null && !found.isEmpty()) {
            result = AccessibilityNodeInfo.obtain(found.get(0));
            for (AccessibilityNodeInfo n : found) {
                n.recycle();
            }
        }
        root.recycle();
        return result;
    }

    /**
     * Finds a node by its view ID resource name (e.g. "com.example:id/button").
     * Caller MUST recycle the returned node.
     */
    public AccessibilityNodeInfo findNodeById(String viewId) {
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null || viewId == null) {
            return null;
        }

        List<AccessibilityNodeInfo> found = root.findAccessibilityNodeInfosByViewId(viewId);
        AccessibilityNodeInfo result = null;
        if (found != null && !found.isEmpty()) {
            result = AccessibilityNodeInfo.obtain(found.get(0));
            for (AccessibilityNodeInfo n : found) {
                n.recycle();
            }
        }
        root.recycle();
        return result;
    }

    /**
     * Performs an accessibility action on the given node.
     * @return true if the action was performed successfully
     */
    public boolean performActionOnNode(AccessibilityNodeInfo node, int action) {
        if (node == null) {
            Log.w(TAG, "performActionOnNode: node is null");
            return false;
        }
        return node.performAction(action);
    }

    /**
     * Clicks a node found by text. Convenience method.
     */
    public boolean clickNodeByText(String text) {
        AccessibilityNodeInfo node = findNodeByText(text);
        if (node == null) {
            return false;
        }
        try {
            AccessibilityNodeInfo clickable = findClickableParent(node);
            if (clickable != null) {
                boolean result = clickable.performAction(AccessibilityNodeInfo.ACTION_CLICK);
                if (clickable != node) {
                    clickable.recycle();
                }
                return result;
            }
            return false;
        } finally {
            node.recycle();
        }
    }

    /**
     * Walks up the tree to find the nearest clickable ancestor (or self).
     * Does NOT recycle the returned node if it differs from the input — caller manages lifecycle.
     */
    private AccessibilityNodeInfo findClickableParent(AccessibilityNodeInfo node) {
        AccessibilityNodeInfo current = node;
        while (current != null) {
            if (current.isClickable()) {
                return current;
            }
            AccessibilityNodeInfo parent = current.getParent();
            if (current != node) {
                current.recycle();
            }
            current = parent;
        }
        return null;
    }

    public String getCurrentPackage() {
        synchronized (mStateLock) {
            return mCurrentPackage;
        }
    }

    public String getCurrentActivity() {
        synchronized (mStateLock) {
            return mCurrentActivity;
        }
    }

    private String buildEmptyContext() {
        try {
            JSONObject obj = new JSONObject();
            obj.put("timestamp", System.currentTimeMillis());
            obj.put("package", "");
            obj.put("activity", "");
            obj.put("nodes", new JSONArray());
            obj.put("node_count", 0);
            return obj.toString();
        } catch (JSONException e) {
            return "{\"error\":\"serialization_failed\"}";
        }
    }
}
