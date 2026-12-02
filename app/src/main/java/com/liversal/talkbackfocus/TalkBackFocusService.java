package com.liversal.talkbackfocus;

import android.accessibilityservice.AccessibilityService;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Build;
import android.util.Log;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

public class TalkBackFocusService extends AccessibilityService {

    private static final String TAG = "TalkBackFocus";
    public static final String ACTION_FOCUS = "com.liversal.talkbackfocus.ACTION_FOCUS";
    private boolean isReceiverRegistered = false;

    private final BroadcastReceiver focusReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null || !ACTION_FOCUS.equals(intent.getAction())) {
                return;
            }

            String text = intent.getStringExtra("text");
            String viewId = intent.getStringExtra("id");
            boolean exact = intent.getBooleanExtra("exact", false);
            int index = intent.getIntExtra("index", 0);

            Log.i(TAG, "BROADCAST_RECEIVED action=" + intent.getAction()
                    + " text=" + text + " id=" + viewId
                    + " exact=" + exact + " index=" + index);

            if ((text == null || text.isEmpty()) && (viewId == null || viewId.isEmpty())) {
                Log.w(TAG, "IGNORED: both text and id extras are empty");
                return;
            }

            List<AccessibilityNodeInfo> matches = findMatchingNodes(text, viewId, exact);
            Log.i(TAG, "SEARCH_RESULT count=" + matches.size() + " requestedIndex=" + index);

            if (index >= 0 && index < matches.size()) {
                boolean focused = applyAccessibilityFocus(matches.get(index));
                Log.i(TAG, "FOCUS_FINAL_RESULT success=" + focused + " selectedIndex=" + index);
            } else {
                Log.w(TAG, "NO_SELECTION: index out of range or no matching node");
            }
        }
    };

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        if (!isReceiverRegistered) {
            IntentFilter filter = new IntentFilter(ACTION_FOCUS);

            // The flags overload is available from Android 13 (API 33).
            // Older Android versions use the two-argument overload.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(focusReceiver, filter, Context.RECEIVER_EXPORTED);
            } else {
                registerReceiver(focusReceiver, filter);
            }

            isReceiverRegistered = true;
            Log.i(TAG, "SERVICE_CONNECTED receiverRegistered=true sdk=" + Build.VERSION.SDK_INT);
        }
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        // Aucune action automatique : le service réagit uniquement aux Intents reçus.
    }

    @Override
    public void onInterrupt() {
        // Rien à interrompre.
    }

    @Override
    public void onDestroy() {
        if (isReceiverRegistered) {
            unregisterReceiver(focusReceiver);
            isReceiverRegistered = false;
        }
        super.onDestroy();
    }

    private List<AccessibilityNodeInfo> findMatchingNodes(String text, String viewId, boolean exact) {
        List<AccessibilityNodeInfo> results = new ArrayList<>();

        AccessibilityNodeInfo activeRoot = getRootInActiveWindow();
        Log.i(TAG, "SEARCH_START activeRoot=" + (activeRoot != null)
                + " query=" + (viewId != null && !viewId.isEmpty() ? "id:" + viewId : "text:" + text));

        if (activeRoot != null) {
            searchRoot(activeRoot, text, viewId, exact, results);
            Log.i(TAG, "ACTIVE_WINDOW_MATCHES count=" + results.size());
        }

        if (results.isEmpty()) {
            List<AccessibilityWindowInfo> windows = getWindows();
            Log.i(TAG, "FALLBACK_WINDOWS count=" + (windows == null ? -1 : windows.size()));
            if (windows != null) {
                for (AccessibilityWindowInfo window : windows) {
                    AccessibilityNodeInfo windowRoot = window.getRoot();
                    if (windowRoot != null) {
                        int before = results.size();
                        searchRoot(windowRoot, text, viewId, exact, results);
                        Log.i(TAG, "WINDOW_MATCHES added=" + (results.size() - before));
                    }
                }
            }
        }

        return results;
    }

    private void searchRoot(AccessibilityNodeInfo root, String text, String viewId,
                            boolean exact, List<AccessibilityNodeInfo> results) {
        if (viewId != null && !viewId.isEmpty()) {
            List<AccessibilityNodeInfo> found = root.findAccessibilityNodeInfosByViewId(viewId);
            if (found != null) {
                for (AccessibilityNodeInfo node : found) {
                    if (node != null && node.isVisibleToUser()) {
                        logMatch(node, results.size());
                        results.add(node);
                    }
                }
            }
        } else {
            findNodesByText(root, text, exact, results);
        }
    }

    private void findNodesByText(AccessibilityNodeInfo node, String query, boolean exact,
                                 List<AccessibilityNodeInfo> results) {
        if (node == null) {
            return;
        }

        if (node.isVisibleToUser()
                && (matchesQuery(node.getText(), query, exact)
                || matchesQuery(node.getContentDescription(), query, exact))) {
            logMatch(node, results.size());
            results.add(node);
        }

        int childCount = node.getChildCount();
        for (int i = 0; i < childCount; i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child != null) {
                findNodesByText(child, query, exact, results);
            }
        }
    }

    private void logMatch(AccessibilityNodeInfo node, int index) {
        Log.i(TAG, "MATCH index=" + index
                + " package=" + node.getPackageName()
                + " class=" + node.getClassName()
                + " viewId=" + node.getViewIdResourceName()
                + " text=" + node.getText()
                + " description=" + node.getContentDescription()
                + " clickable=" + node.isClickable()
                + " focusable=" + node.isFocusable()
                + " visible=" + node.isVisibleToUser());
    }

    private boolean matchesQuery(CharSequence source, String query, boolean exact) {
        if (source == null || query == null) {
            return false;
        }
        String text = source.toString().trim().toLowerCase(Locale.ROOT);
        String target = query.trim().toLowerCase(Locale.ROOT);
        return exact ? text.equals(target) : text.contains(target);
    }

    private boolean applyAccessibilityFocus(AccessibilityNodeInfo startNode) {
        AccessibilityNodeInfo current = startNode;
        while (current != null) {
            Log.i(TAG, "FOCUS_ATTEMPT class=" + current.getClassName()
                    + " package=" + current.getPackageName()
                    + " viewId=" + current.getViewIdResourceName()
                    + " text=" + current.getText()
                    + " description=" + current.getContentDescription()
                    + " alreadyFocused=" + current.isAccessibilityFocused());

            if (current.isAccessibilityFocused()) {
                current.performAction(AccessibilityNodeInfo.ACTION_CLEAR_ACCESSIBILITY_FOCUS);
            }
            boolean success = current.performAction(AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS);
            Log.i(TAG, "FOCUS_ATTEMPT_RESULT success=" + success);

            if (success) {
                return true;
            }
            current = current.getParent();
        }
        return false;
    }
}
