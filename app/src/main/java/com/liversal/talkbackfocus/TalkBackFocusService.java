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

            dumpAccessibilityWindows();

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

    /**
     * Dumps the accessibility hierarchy of every currently available window.
     * This is diagnostic-only and must never prevent the normal focus search.
     */
    private void dumpAccessibilityWindows() {
        List<AccessibilityWindowInfo> windows;
        try {
            windows = getWindows();
        } catch (RuntimeException e) {
            Log.e(TAG, "TREE_DUMP_FAILED reason=getWindows", e);
            return;
        }

        int windowCount = windows == null ? 0 : windows.size();
        Log.i(TAG, "TREE_DUMP_BEGIN windows=" + windowCount);

        if (windows == null || windows.isEmpty()) {
            AccessibilityNodeInfo activeRoot = getRootInActiveWindow();
            if (activeRoot != null) {
                Log.i(TAG, "TREE_WINDOW index=-1 source=ACTIVE_ROOT_ONLY");
                int[] nodeCount = {0};
                dumpNodeTree(activeRoot, -1, 0, nodeCount);
            } else {
                Log.w(TAG, "TREE_DUMP_NO_WINDOWS_AND_NO_ACTIVE_ROOT");
            }
            Log.i(TAG, "TREE_DUMP_END windows=" + windowCount);
            return;
        }

        for (int i = 0; i < windows.size(); i++) {
            AccessibilityWindowInfo window = windows.get(i);
            if (window == null) {
                Log.w(TAG, "TREE_WINDOW index=" + i + " root=null windowInfo=null");
                continue;
            }

            try {
                Log.i(TAG, "TREE_WINDOW index=" + i
                        + " type=" + window.getType()
                        + " layer=" + window.getLayer()
                        + " active=" + window.isActive()
                        + " focused=" + window.isFocused()
                        + " title=" + cleanLogValue(window.getTitle()));

                AccessibilityNodeInfo root = window.getRoot();
                if (root == null) {
                    Log.w(TAG, "TREE_WINDOW_ROOT_NULL index=" + i);
                    continue;
                }

                int[] nodeCount = {0};
                dumpNodeTree(root, i, 0, nodeCount);
                Log.i(TAG, "TREE_WINDOW_END index=" + i + " nodes=" + nodeCount[0]);
            } catch (RuntimeException e) {
                Log.e(TAG, "TREE_WINDOW_FAILED index=" + i, e);
            }
        }

        Log.i(TAG, "TREE_DUMP_END windows=" + windowCount);
    }

    private void dumpNodeTree(AccessibilityNodeInfo node, int windowIndex,
                              int depth, int[] nodeCount) {
        if (node == null) {
            return;
        }

        // Keep diagnostic output bounded on very large or deeply nested screens.
        if (nodeCount[0] >= 1000) {
            if (nodeCount[0] == 1000) {
                Log.w(TAG, "TREE_DUMP_TRUNCATED window=" + windowIndex
                        + " maxNodesPerWindow=1000");
                nodeCount[0]++;
            }
            return;
        }

        int currentIndex = nodeCount[0]++;
        try {
            Log.i(TAG, "TREE_NODE window=" + windowIndex
                    + " index=" + currentIndex
                    + " depth=" + depth
                    + " text=" + cleanLogValue(node.getText())
                    + " description=" + cleanLogValue(node.getContentDescription())
                    + " viewId=" + cleanLogValue(node.getViewIdResourceName())
                    + " class=" + cleanLogValue(node.getClassName())
                    + " package=" + cleanLogValue(node.getPackageName())
                    + " visible=" + node.isVisibleToUser()
                    + " clickable=" + node.isClickable());

            int childCount = node.getChildCount();
            for (int i = 0; i < childCount; i++) {
                try {
                    AccessibilityNodeInfo child = node.getChild(i);
                    if (child != null) {
                        dumpNodeTree(child, windowIndex, depth + 1, nodeCount);
                    }
                } catch (RuntimeException e) {
                    Log.w(TAG, "TREE_CHILD_FAILED window=" + windowIndex
                            + " parentIndex=" + currentIndex + " childIndex=" + i, e);
                }
                if (nodeCount[0] > 1000) {
                    break;
                }
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "TREE_NODE_FAILED window=" + windowIndex
                    + " index=" + currentIndex, e);
        }
    }

    private String cleanLogValue(CharSequence value) {
        if (value == null) {
            return "<null>";
        }
        String cleaned = value.toString()
                .replace("\${ch}", " ")
                .replace("\${ch}", " ")
                .replace("\${ch}", " ");
        if (cleaned.length() > 300) {
            return cleaned.substring(0, 300) + "…";
        }
        return cleaned;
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
