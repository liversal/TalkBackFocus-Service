package com.liversal.talkbackfocus;

import android.accessibilityservice.AccessibilityService;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

public class TalkBackFocusService extends AccessibilityService {

    private static final String TAG = "TalkBackFocus";
    public static final String ACTION_FOCUS = "com.liversal.talkbackfocus.ACTION_FOCUS";

    // Retry briefly while Android is attaching the accessibility tree to the active window.
    private static final int MAX_ACTIVE_WINDOW_ATTEMPTS = 8;
    private static final long ACTIVE_WINDOW_RETRY_DELAY_MS = 100L;
    // Safety bound for large accessibility trees (including long web pages).
    private static final int MAX_SEARCH_NODES = 10000;
    // Bound automatic page movement so a single intent cannot scroll indefinitely.
    private static final int MAX_AUTO_SCROLL_STEPS = 30;
    private static final long SCROLL_RECHECK_DELAY_MS = 250L;
    // Wait for accessibility content events, with periodic polling as a fallback.
    private static final long MAX_CONTENT_WAIT_MS = 2000L;
    private static final long CONTENT_POLL_INTERVAL_MS = 400L;
    private static final long CONTENT_EVENT_SETTLE_MS = 150L;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private boolean isReceiverRegistered = false;
    private PendingContentWait pendingContentWait;
    private Runnable pendingContentWaitRunnable;

    private static final class ActiveWindowSnapshot {
        final AccessibilityNodeInfo root;
        final int type;
        final boolean active;
        final boolean focused;
        final CharSequence title;
        final String rootSource;

        ActiveWindowSnapshot(AccessibilityNodeInfo root, int type, boolean active,
                             boolean focused, CharSequence title, String rootSource) {
            this.root = root;
            this.type = type;
            this.active = active;
            this.focused = focused;
            this.title = title;
            this.rootSource = rootSource;
        }
    }

    private static final class PendingContentWait {
        final String text;
        final String viewId;
        final boolean exact;
        final int index;
        final int scrollStep;
        final String activePackage;
        long deadlineUptimeMs;
        long lastRelevantEventUptimeMs;
        boolean showOnScreenAttempted;

        PendingContentWait(String text, String viewId, boolean exact, int index,
                           int scrollStep, String activePackage, boolean showOnScreenAttempted) {
            this.text = text;
            this.viewId = viewId;
            this.exact = exact;
            this.index = index;
            this.scrollStep = scrollStep;
            this.activePackage = activePackage;
            this.showOnScreenAttempted = showOnScreenAttempted;
            this.deadlineUptimeMs = SystemClock.uptimeMillis() + MAX_CONTENT_WAIT_MS;
        }
    }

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

            // A new intent supersedes pending checks from the previous request.
            mainHandler.removeCallbacksAndMessages(null);
            clearPendingContentWait();

            // Search asynchronously across a few short attempts; never block the main thread.
            attemptActiveWindowSearch(text, viewId, exact, index, 1);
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
        PendingContentWait wait = pendingContentWait;
        if (wait == null || event == null) {
            return;
        }

        int eventType = event.getEventType();
        boolean relevant = eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
                || eventType == AccessibilityEvent.TYPE_VIEW_SCROLLED
                || eventType == AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED
                || eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED;
        if (!relevant) {
            return;
        }

        CharSequence eventPackage = event.getPackageName();
        if (wait.activePackage != null && eventPackage != null
                && !wait.activePackage.contentEquals(eventPackage)) {
            return;
        }

        wait.lastRelevantEventUptimeMs = SystemClock.uptimeMillis();
        Log.i(TAG, "CONTENT_EVENT_RECEIVED type=" + AccessibilityEvent.eventTypeToString(eventType)
                + " package=" + eventPackage
                + " scrollStep=" + wait.scrollStep);

        // Debounce event bursts: let the browser finish publishing its updated tree.
        schedulePendingContentCheck(wait, CONTENT_EVENT_SETTLE_MS);
    }

    @Override
    public void onInterrupt() {
        // Rien à interrompre.
    }

    @Override
    public void onDestroy() {
        mainHandler.removeCallbacksAndMessages(null);
        pendingContentWait = null;
        pendingContentWaitRunnable = null;
        if (isReceiverRegistered) {
            unregisterReceiver(focusReceiver);
            isReceiverRegistered = false;
        }
        super.onDestroy();
    }

    /**
     * Re-reads only the active window on every attempt. The active root API is preferred;
     * getWindows() is consulted only to identify the active window and, if needed, to
     * obtain that same active window's root. Roots of inactive windows are never read.
     */
    private ActiveWindowSnapshot getActiveWindowSnapshot() {
        AccessibilityNodeInfo root = null;
        String rootSource = "NONE";

        try {
            root = getRootInActiveWindow();
            if (root != null) {
                rootSource = "GET_ROOT_IN_ACTIVE_WINDOW";
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "ACTIVE_ROOT_READ_FAILED source=getRootInActiveWindow", e);
        }

        int activeType = -1;
        boolean active = false;
        boolean focused = false;
        CharSequence title = null;

        try {
            List<AccessibilityWindowInfo> windows = getWindows();
            if (windows != null) {
                for (AccessibilityWindowInfo window : windows) {
                    if (window == null) {
                        continue;
                    }

                    // Deliberately ignore every window that is not the active one.
                    if (!window.isActive()) {
                        continue;
                    }

                    active = true;
                    activeType = window.getType();
                    focused = window.isFocused();
                    title = window.getTitle();

                    // Use only the active AccessibilityWindowInfo as a root fallback.
                    if (root == null) {
                        try {
                            root = window.getRoot();
                            if (root != null) {
                                rootSource = "ACTIVE_WINDOW_INFO_ROOT";
                            }
                        } catch (RuntimeException e) {
                            Log.w(TAG, "ACTIVE_ROOT_READ_FAILED source=activeWindow.getRoot()", e);
                        }
                    }
                    break;
                }
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "ACTIVE_WINDOW_METADATA_READ_FAILED", e);
        }

        Log.i(TAG, "ACTIVE_WINDOW type=" + windowTypeName(activeType)
                + " typeId=" + activeType
                + " active=" + active
                + " focused=" + focused
                + " overlayOrSystem=" + isOverlayOrSystemWindow(activeType)
                + " title=" + cleanLogValue(title)
                + " rootSource=" + rootSource
                + " rootAvailable=" + (root != null));

        return new ActiveWindowSnapshot(root, activeType, active, focused, title, rootSource);
    }

    private boolean isOverlayOrSystemWindow(int type) {
        return type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY
                || type == AccessibilityWindowInfo.TYPE_SYSTEM;
    }

    private String windowTypeName(int type) {
        switch (type) {
            case AccessibilityWindowInfo.TYPE_APPLICATION:
                return "APPLICATION";
            case AccessibilityWindowInfo.TYPE_INPUT_METHOD:
                return "INPUT_METHOD";
            case AccessibilityWindowInfo.TYPE_SYSTEM:
                return "SYSTEM";
            case AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY:
                return "ACCESSIBILITY_OVERLAY";
            default:
                return type < 0 ? "UNKNOWN" : "OTHER";
        }
    }

    private void attemptActiveWindowSearch(String text, String viewId, boolean exact,
                                           int index, int attempt) {
        // A new intent supersedes any search that is still waiting for page content.
        clearPendingContentWait();
        ActiveWindowSnapshot activeWindow = getActiveWindowSnapshot();

        if (activeWindow.root == null) {
            Log.w(TAG, "ACTIVE_WINDOW_ROOT_UNAVAILABLE attempt="
                    + attempt + "/" + MAX_ACTIVE_WINDOW_ATTEMPTS);

            if (attempt < MAX_ACTIVE_WINDOW_ATTEMPTS) {
                mainHandler.postDelayed(
                        () -> attemptActiveWindowSearch(text, viewId, exact, index, attempt + 1),
                        ACTIVE_WINDOW_RETRY_DELAY_MS);
            } else {
                Log.w(TAG, "ACTIVE_WINDOW_ROOT_RETRIES_EXHAUSTED");
                showNoMatchToast("active_window_root_unavailable");
            }
            return;
        }

        List<AccessibilityNodeInfo> matches =
                findMatchingNodes(activeWindow.root, text, viewId, exact);

        Log.i(TAG, "ACTIVE_WINDOW_SEARCH attempt=" + attempt
                + " matches=" + matches.size()
                + " requestedIndex=" + index
                + " type=" + windowTypeName(activeWindow.type)
                + " rootSource=" + activeWindow.rootSource);

        if (index >= 0 && index < matches.size()) {
            AccessibilityNodeInfo selected = matches.get(index);
            if (selected.isVisibleToUser()) {
                boolean focused = applyAccessibilityFocus(selected);
                Log.i(TAG, "FOCUS_FINAL_RESULT success=" + focused
                        + " selectedIndex=" + index + " scrollStep=0");
                return;
            }

            boolean shown = false;
            try {
                shown = selected.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SHOW_ON_SCREEN.getId());
            } catch (RuntimeException e) {
                Log.w(TAG, "SHOW_MATCH_ON_SCREEN_FAILED", e);
            }

            Log.i(TAG, "SHOW_MATCH_ON_SCREEN result=" + shown
                    + " index=" + index
                    + " viewId=" + selected.getViewIdResourceName()
                    + " text=" + cleanLogValue(selected.getText())
                    + " description=" + cleanLogValue(selected.getContentDescription()));

            if (shown) {
                startContentWait(text, viewId, exact, index, 0,
                        activeWindow.root, true, SCROLL_RECHECK_DELAY_MS);
                return;
            }
        } else {
            Log.i(TAG, "REQUESTED_OCCURRENCE_NOT_LOADED requestedIndex=" + index
                    + " currentMatches=" + matches.size());
        }

        scrollAndWaitForContent(text, viewId, exact, index, 0, activeWindow);
    }

    private void startContentWait(String text, String viewId, boolean exact, int index,
                                  int scrollStep, AccessibilityNodeInfo activeRoot,
                                  boolean showOnScreenAttempted, long initialDelayMs) {
        clearPendingContentWait();

        String activePackage = null;
        if (activeRoot != null && activeRoot.getPackageName() != null) {
            activePackage = activeRoot.getPackageName().toString();
        }

        PendingContentWait wait = new PendingContentWait(text, viewId, exact, index,
                scrollStep, activePackage, showOnScreenAttempted);
        pendingContentWait = wait;

        Log.i(TAG, "CONTENT_WAIT_BEGIN scrollStep=" + scrollStep
                + " timeoutMs=" + MAX_CONTENT_WAIT_MS
                + " pollIntervalMs=" + CONTENT_POLL_INTERVAL_MS
                + " activePackage=" + activePackage
                + " initialDelayMs=" + initialDelayMs);

        schedulePendingContentCheck(wait, initialDelayMs);
    }

    private void schedulePendingContentCheck(PendingContentWait wait, long delayMs) {
        if (pendingContentWait != wait) {
            return;
        }
        if (pendingContentWaitRunnable != null) {
            mainHandler.removeCallbacks(pendingContentWaitRunnable);
        }
        pendingContentWaitRunnable = () -> checkPendingContent(wait);
        mainHandler.postDelayed(pendingContentWaitRunnable, Math.max(0L, delayMs));
    }

    private void clearPendingContentWait() {
        if (pendingContentWaitRunnable != null) {
            mainHandler.removeCallbacks(pendingContentWaitRunnable);
        }
        pendingContentWaitRunnable = null;
        pendingContentWait = null;
    }

    private void checkPendingContent(PendingContentWait wait) {
        if (pendingContentWait != wait) {
            return;
        }

        long now = SystemClock.uptimeMillis();
        long sinceLastEvent = now - wait.lastRelevantEventUptimeMs;
        if (wait.lastRelevantEventUptimeMs > 0
                && sinceLastEvent < CONTENT_EVENT_SETTLE_MS) {
            schedulePendingContentCheck(wait, CONTENT_EVENT_SETTLE_MS - sinceLastEvent);
            return;
        }

        ActiveWindowSnapshot activeWindow = getActiveWindowSnapshot();
        if (activeWindow.root == null) {
            Log.w(TAG, "CONTENT_WAIT_ROOT_UNAVAILABLE scrollStep=" + wait.scrollStep);
            if (now < wait.deadlineUptimeMs) {
                schedulePendingContentCheck(wait, CONTENT_POLL_INTERVAL_MS);
            } else {
                Log.w(TAG, "CONTENT_WAIT_TIMEOUT rootUnavailable=true"
                        + " scrollStep=" + wait.scrollStep);
                clearPendingContentWait();
                showNoMatchToast("active_window_root_lost_during_wait");
            }
            return;
        }

        List<AccessibilityNodeInfo> matches = findMatchingNodes(
                activeWindow.root, wait.text, wait.viewId, wait.exact);

        Log.i(TAG, "CONTENT_WAIT_SEARCH scrollStep=" + wait.scrollStep
                + " matches=" + matches.size()
                + " requestedIndex=" + wait.index
                + " remainingMs=" + Math.max(0L, wait.deadlineUptimeMs - now));

        if (wait.index >= 0 && wait.index < matches.size()) {
            AccessibilityNodeInfo selected = matches.get(wait.index);

            if (selected.isVisibleToUser()) {
                clearPendingContentWait();
                boolean focused = applyAccessibilityFocus(selected);
                Log.i(TAG, "FOCUS_FINAL_RESULT success=" + focused
                        + " selectedIndex=" + wait.index
                        + " scrollStep=" + wait.scrollStep
                        + " triggeredAfterContentWait=true");
                return;
            }

            if (!wait.showOnScreenAttempted) {
                boolean shown = false;
                try {
                    shown = selected.performAction(
                            AccessibilityNodeInfo.AccessibilityAction.ACTION_SHOW_ON_SCREEN.getId());
                } catch (RuntimeException e) {
                    Log.w(TAG, "SHOW_MATCH_ON_SCREEN_FAILED", e);
                }

                Log.i(TAG, "SHOW_MATCH_ON_SCREEN_AFTER_WAIT result=" + shown
                        + " index=" + wait.index
                        + " scrollStep=" + wait.scrollStep);

                if (shown) {
                    wait.showOnScreenAttempted = true;
                    wait.deadlineUptimeMs = SystemClock.uptimeMillis() + MAX_CONTENT_WAIT_MS;
                    schedulePendingContentCheck(wait, SCROLL_RECHECK_DELAY_MS);
                    return;
                }
            }
        }

        now = SystemClock.uptimeMillis();
        if (now < wait.deadlineUptimeMs) {
            // Poll even without events: some WebViews do not emit useful accessibility events.
            schedulePendingContentCheck(wait, CONTENT_POLL_INTERVAL_MS);
            return;
        }

        Log.i(TAG, "CONTENT_WAIT_FINISHED scrollStep=" + wait.scrollStep
                + " reason=timeout_or_no_match");
        clearPendingContentWait();
        scrollAndWaitForContent(wait.text, wait.viewId, wait.exact,
                wait.index, wait.scrollStep, activeWindow);
    }

    private void scrollAndWaitForContent(String text, String viewId, boolean exact,
                                         int index, int currentScrollStep,
                                         ActiveWindowSnapshot activeWindow) {
        if (activeWindow.root == null) {
            Log.w(TAG, "AUTO_SCROLL_ABORTED reason=active_root_unavailable");
            showNoMatchToast("active_window_root_unavailable_before_scroll");
            return;
        }

        if (currentScrollStep >= MAX_AUTO_SCROLL_STEPS) {
            Log.w(TAG, "AUTO_SCROLL_LIMIT_REACHED maxSteps=" + MAX_AUTO_SCROLL_STEPS);
            showNoMatchToast("maximum_scroll_steps_reached");
            dumpActiveWindowTree(activeWindow);
            return;
        }

        int nextStep = currentScrollStep + 1;
        boolean scrolled = scrollActiveWindowForward(activeWindow.root, nextStep);
        if (scrolled) {
            startContentWait(text, viewId, exact, index, nextStep,
                    activeWindow.root, false, SCROLL_RECHECK_DELAY_MS);
            return;
        }

        Log.i(TAG, "AUTO_SCROLL_CANNOT_CONTINUE step=" + currentScrollStep
                + " reason=no_active_scrollable_node_moved");
        Log.w(TAG, "ACTIVE_WINDOW_SEARCH_EXHAUSTED scrollSteps=" + currentScrollStep
                + " query=" + (viewId != null && !viewId.isEmpty()
                ? "id:" + viewId : "text:" + text));
        showNoMatchToast("no_more_scrollable_content");
        dumpActiveWindowTree(activeWindow);
    }

    private void showNoMatchToast(String reason) {
        Log.i(TAG, "NO_MATCH_TOAST reason=" + reason);
        Toast.makeText(
                getApplicationContext(),
                "Aucune correspondance n'a été trouvée.",
                Toast.LENGTH_SHORT
        ).show();
    }

    private static final class ScrollCandidate {
        final AccessibilityNodeInfo node;
        final long area;

        ScrollCandidate(AccessibilityNodeInfo node, long area) {
            this.node = node;
            this.area = area;
        }
    }

    /**
     * Scrolls only scrollable nodes belonging to the current active-window root.
     * Larger visible containers are tried first to favor the main page/list viewport.
     */
    private boolean scrollActiveWindowForward(AccessibilityNodeInfo activeRoot, int step) {
        List<ScrollCandidate> candidates = new ArrayList<>();
        List<AccessibilityNodeInfo> pending = new ArrayList<>();
        pending.add(activeRoot);

        int visited = 0;
        while (!pending.isEmpty() && visited < MAX_SEARCH_NODES) {
            AccessibilityNodeInfo node = pending.remove(pending.size() - 1);
            if (node == null) {
                continue;
            }
            visited++;

            try {
                if (node.isScrollable() && node.isVisibleToUser()) {
                    android.graphics.Rect bounds = new android.graphics.Rect();
                    node.getBoundsInScreen(bounds);
                    long width = Math.max(0, bounds.width());
                    long height = Math.max(0, bounds.height());
                    candidates.add(new ScrollCandidate(node, width * height));
                }

                int childCount = node.getChildCount();
                for (int i = childCount - 1; i >= 0; i--) {
                    AccessibilityNodeInfo child = node.getChild(i);
                    if (child != null) {
                        pending.add(child);
                    }
                }
            } catch (RuntimeException e) {
                Log.w(TAG, "SCROLL_NODE_INSPECTION_FAILED step=" + step, e);
            }
        }

        // Largest visible container first; small nested carousels get lower priority.
        java.util.Collections.sort(candidates,
                (left, right) -> Long.compare(right.area, left.area));

        Log.i(TAG, "AUTO_SCROLL_SCAN step=" + step
                + " inspectedNodes=" + visited
                + " scrollableCandidates=" + candidates.size());

        for (ScrollCandidate candidate : candidates) {
            AccessibilityNodeInfo node = candidate.node;
            boolean moved = false;
            try {
                moved = node.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD);
            } catch (RuntimeException e) {
                Log.w(TAG, "AUTO_SCROLL_ACTION_FAILED step=" + step
                        + " class=" + node.getClassName(), e);
            }

            Log.i(TAG, "AUTO_SCROLL_ATTEMPT step=" + step
                    + " moved=" + moved
                    + " package=" + node.getPackageName()
                    + " class=" + node.getClassName()
                    + " viewId=" + node.getViewIdResourceName()
                    + " area=" + candidate.area);

            if (moved) {
                return true;
            }
        }

        // Some WebViews support scroll-forward on the root without reporting
        // isScrollable=true in their accessibility node.
        if (!activeRoot.isScrollable()) {
            boolean moved = false;
            try {
                moved = activeRoot.performAction(
                        AccessibilityNodeInfo.ACTION_SCROLL_FORWARD);
            } catch (RuntimeException e) {
                Log.w(TAG, "AUTO_SCROLL_ROOT_ACTION_FAILED step=" + step, e);
            }
            Log.i(TAG, "AUTO_SCROLL_ROOT_ATTEMPT step=" + step + " moved=" + moved);
            if (moved) {
                return true;
            }
        }

        return false;
    }

    private List<AccessibilityNodeInfo> findMatchingNodes(AccessibilityNodeInfo activeRoot,
                                                            String text, String viewId,
                                                            boolean exact) {
        List<AccessibilityNodeInfo> visibleMatches = new ArrayList<>();
        List<AccessibilityNodeInfo> offscreenMatches = new ArrayList<>();
        if (activeRoot == null) {
            return visibleMatches;
        }

        int visited;
        boolean truncated = false;

        if (viewId != null && !viewId.isEmpty()) {
            List<AccessibilityNodeInfo> found =
                    activeRoot.findAccessibilityNodeInfosByViewId(viewId);
            int count = found == null ? 0 : Math.min(found.size(), MAX_SEARCH_NODES);
            for (int i = 0; i < count; i++) {
                AccessibilityNodeInfo node = found.get(i);
                if (node != null) {
                    addMatch(node, visibleMatches, offscreenMatches);
                }
            }
            visited = count;
            truncated = found != null && found.size() > MAX_SEARCH_NODES;
        } else {
            int[] stats = findNodesByText(activeRoot, text, exact,
                    visibleMatches, offscreenMatches);
            visited = stats[0];
            truncated = stats[1] == 1;
        }

        // Keep on-screen matches first so the default index=0 remains predictable.
        // Nodes not currently marked visible are still searched because they may be
        // present below the current viewport in a scrollable page or list.
        visibleMatches.addAll(offscreenMatches);

        Log.i(TAG, "SEARCH_TREE_SUMMARY visited=" + visited
                + " visibleMatches=" + (visibleMatches.size() - offscreenMatches.size())
                + " nonVisibleMatches=" + offscreenMatches.size()
                + " totalMatches=" + visibleMatches.size()
                + " truncated=" + truncated
                + " maxNodes=" + MAX_SEARCH_NODES);

        return visibleMatches;
    }

    private void addMatch(AccessibilityNodeInfo node,
                          List<AccessibilityNodeInfo> visibleMatches,
                          List<AccessibilityNodeInfo> offscreenMatches) {
        if (node.isVisibleToUser()) {
            logMatch(node, visibleMatches.size(), true);
            visibleMatches.add(node);
        } else {
            // isVisibleToUser() can be false for nodes outside the current viewport.
            // Retain them as lower-priority matches instead of discarding them.
            logMatch(node, visibleMatches.size() + offscreenMatches.size(), false);
            offscreenMatches.add(node);
        }
    }

    /**
     * Diagnostic dump is intentionally limited to the active window.
     * It is generated only after all search attempts have failed.
     */
    private void dumpActiveWindowTree(ActiveWindowSnapshot activeWindow) {
        Log.i(TAG, "ACTIVE_TREE_DUMP_BEGIN type=" + windowTypeName(activeWindow.type)
                + " typeId=" + activeWindow.type
                + " active=" + activeWindow.active
                + " focused=" + activeWindow.focused
                + " overlayOrSystem=" + isOverlayOrSystemWindow(activeWindow.type)
                + " title=" + cleanLogValue(activeWindow.title)
                + " rootSource=" + activeWindow.rootSource);

        int[] nodeCount = {0};
        dumpNodeTree(activeWindow.root, 0, 0, nodeCount);
        Log.i(TAG, "ACTIVE_TREE_DUMP_END nodes=" + nodeCount[0]);
    }

    private void dumpNodeTree(AccessibilityNodeInfo node, int windowIndex,
                              int depth, int[] nodeCount) {
        if (node == null) {
            return;
        }

        // Keep diagnostic output bounded on very large or deeply nested screens.
        if (nodeCount[0] >= 1000) {
            if (nodeCount[0] == 1000) {
                Log.w(TAG, "ACTIVE_TREE_DUMP_TRUNCATED maxNodes=1000");
                nodeCount[0]++;
            }
            return;
        }

        int currentIndex = nodeCount[0]++;
        try {
            Log.i(TAG, "TREE_NODE window=ACTIVE"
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
                    Log.w(TAG, "TREE_CHILD_FAILED parentIndex=" + currentIndex
                            + " childIndex=" + i, e);
                }
                if (nodeCount[0] > 1000) {
                    break;
                }
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "TREE_NODE_FAILED index=" + currentIndex, e);
        }
    }

    private String cleanLogValue(CharSequence value) {
        if (value == null) {
            return "<null>";
        }
        String cleaned = value.toString()
                .replace('\n', ' ')
                .replace('\r', ' ')
                .replace('\t', ' ');
        if (cleaned.length() > 300) {
            return cleaned.substring(0, 300) + "…";
        }
        return cleaned;
    }

    /**
     * Iterative full-tree traversal avoids recursion limits on long web documents.
     * The traversal includes nodes that are outside the visible viewport.
     */
    private int[] findNodesByText(AccessibilityNodeInfo root, String query, boolean exact,
                                  List<AccessibilityNodeInfo> visibleMatches,
                                  List<AccessibilityNodeInfo> offscreenMatches) {
        ArrayList<AccessibilityNodeInfo> pending = new ArrayList<>();
        pending.add(root);

        int visited = 0;
        boolean truncated = false;

        while (!pending.isEmpty()) {
            if (visited >= MAX_SEARCH_NODES) {
                truncated = true;
                break;
            }

            AccessibilityNodeInfo node = pending.remove(pending.size() - 1);
            if (node == null) {
                continue;
            }
            visited++;

            if (matchesQuery(node.getText(), query, exact)
                    || matchesQuery(node.getContentDescription(), query, exact)) {
                addMatch(node, visibleMatches, offscreenMatches);
            }

            int childCount;
            try {
                childCount = node.getChildCount();
            } catch (RuntimeException e) {
                Log.w(TAG, "SEARCH_CHILD_COUNT_FAILED visited=" + visited, e);
                continue;
            }

            // Reverse push preserves the original left-to-right traversal order.
            for (int i = childCount - 1; i >= 0; i--) {
                try {
                    AccessibilityNodeInfo child = node.getChild(i);
                    if (child != null) {
                        pending.add(child);
                    }
                } catch (RuntimeException e) {
                    Log.w(TAG, "SEARCH_CHILD_FAILED visited=" + visited
                            + " childIndex=" + i, e);
                }
            }
        }

        return new int[]{visited, truncated ? 1 : 0};
    }

    private void logMatch(AccessibilityNodeInfo node, int index, boolean visible) {
        Log.i(TAG, "MATCH index=" + index
                + " package=" + node.getPackageName()
                + " class=" + node.getClassName()
                + " viewId=" + node.getViewIdResourceName()
                + " text=" + node.getText()
                + " description=" + node.getContentDescription()
                + " clickable=" + node.isClickable()
                + " focusable=" + node.isFocusable()
                + " visible=" + visible
                + " scrollable=" + node.isScrollable());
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
