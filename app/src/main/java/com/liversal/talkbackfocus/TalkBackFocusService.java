package com.liversal.talkbackfocus;

import android.accessibilityservice.AccessibilityService;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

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
    // Rewind a long list before counting so each request uses the same origin.
    private static final int MAX_REWIND_STEPS = 100;
    private static final long SCROLL_RECHECK_DELAY_MS = 250L;
    // Wait for accessibility content events, with periodic polling as a fallback.
    private static final long MAX_CONTENT_WAIT_MS = 2000L;
    private static final long CONTENT_POLL_INTERVAL_MS = 400L;
    private static final long CONTENT_EVENT_SETTLE_MS = 150L;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private boolean isReceiverRegistered = false;
    private PendingContentWait pendingContentWait;
    private Runnable pendingContentWaitRunnable;
    private SearchRequest activeSearchRequest;
    private SearchProgress searchProgress;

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

    /**
     * State for one MacroDroid request. The list of matches is accumulated across
     * active-window snapshots so the requested index is global, not per scroll page.
     */
    private static final class SearchRequest {
        final String text;
        final String viewId;
        final boolean exact;
        final int index;
        final Map<String, Integer> seenCollectionOrdinals = new HashMap<>();
        final Map<String, Integer> seenStaticOrdinals = new HashMap<>();
        final List<String> previousVisibleMatchKeys = new ArrayList<>();
        final List<Integer> previousVisibleMatchOrdinals = new ArrayList<>();
        final List<String> lastViewportSignature = new ArrayList<>();
        int totalUniqueMatches;
        boolean treeScanTruncated;
        String targetIdentity;
        AccessibilityNodeInfo targetSnapshot;
        // An offscreen target gets one direct accessibility-focus attempt per viewport.
        int lastOffscreenFocusAttemptScrollStep = -1;
        int rewindSteps;
        String activePackage;
        boolean rewindingToTop = true;
        boolean completedSuccessfully;
        boolean finished;

        SearchRequest(String text, String viewId, boolean exact, int index) {
            this.text = text;
            this.viewId = viewId;
            this.exact = exact;
            this.index = index;
        }
    }

    private static final class SearchProgress {
        final String text;
        final String viewId;
        final boolean exact;
        final int lastCompletedIndex;
        final int totalUniqueMatches;
        final String activePackage;
        final Map<String, Integer> seenCollectionOrdinals;
        final Map<String, Integer> seenStaticOrdinals;
        final List<String> previousVisibleMatchKeys;
        final List<Integer> previousVisibleMatchOrdinals;
        final List<String> lastViewportSignature;

        SearchProgress(SearchRequest request) {
            text = request.text;
            viewId = request.viewId;
            exact = request.exact;
            lastCompletedIndex = request.index;
            totalUniqueMatches = request.totalUniqueMatches;
            activePackage = request.activePackage;
            seenCollectionOrdinals = new HashMap<>(request.seenCollectionOrdinals);
            seenStaticOrdinals = new HashMap<>(request.seenStaticOrdinals);
            previousVisibleMatchKeys = new ArrayList<>(request.previousVisibleMatchKeys);
            previousVisibleMatchOrdinals =
                    new ArrayList<>(request.previousVisibleMatchOrdinals);
            lastViewportSignature = new ArrayList<>(request.lastViewportSignature);
        }
    }

    private static final class MatchEntry {
        final AccessibilityNodeInfo node;
        final boolean insideScrollableContent;
        final String collectionIdentity;
        final String key;
        final String staticIdentity;

        MatchEntry(AccessibilityNodeInfo node, boolean insideScrollableContent,
                   String collectionIdentity, String key, String staticIdentity) {
            this.node = node;
            this.insideScrollableContent = insideScrollableContent;
            this.collectionIdentity = collectionIdentity;
            this.key = key;
            this.staticIdentity = staticIdentity;
        }
    }

    private static final class PendingContentWait {
        final SearchRequest request;
        final int scrollStep;
        final String activePackage;
        long deadlineUptimeMs;
        long lastRelevantEventUptimeMs;
        boolean showOnScreenAttempted;
        final boolean rewindingToTop;

        PendingContentWait(SearchRequest request, int scrollStep, String activePackage,
                           boolean showOnScreenAttempted, boolean rewindingToTop) {
            this.request = request;
            this.scrollStep = scrollStep;
            this.activePackage = activePackage;
            this.showOnScreenAttempted = showOnScreenAttempted;
            this.rewindingToTop = rewindingToTop;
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
            boolean selectText = intent.getBooleanExtra("select_text", false);
            int index = intent.getIntExtra("index", 0);

            Log.i(TAG, "BROADCAST_RECEIVED action=" + intent.getAction()
                    + " text=" + text + " id=" + viewId
                    + " exact=" + exact + " select_text=" + selectText
                    + " index=" + index);

            if (selectText && (text == null || text.trim().isEmpty())) {
                Log.w(TAG, "TEXT_SELECTION_IGNORED reason=empty_query");
                showTextSelectionMessage("Indique un mot à rechercher.");
                return;
            }
            if (!selectText && (text == null || text.isEmpty())
                    && (viewId == null || viewId.isEmpty())) {
                Log.w(TAG, "IGNORED: both text and id extras are empty");
                return;
            }

            if (selectText && index < 0) {
                Log.w(TAG, "TEXT_SELECTION_IGNORED reason=negative_index index=" + index);
                showTextSelectionMessage("L'index de correspondance doit être positif ou nul.");
                return;
            }

            // Cancel any previous request before starting either search mode.
            if (activeSearchRequest != null) {
                finishSearch(activeSearchRequest);
            }
            mainHandler.removeCallbacksAndMessages(null);
            clearPendingContentWait();

            if (selectText) {
                // Text-selection requests are independent from the list-search progress cache.
                searchProgress = null;
                String query = text.trim();
                Log.i(TAG, "TEXT_SELECTION_MODE_STARTED query=" + cleanLogValue(query)
                        + " occurrenceIndex=" + index
                        + " target=currently_input_focused_editable_field");
                attemptFocusedTextSelection(query, index, 1);
                return;
            }

            SearchRequest request = new SearchRequest(text, viewId, exact, index);
            activeSearchRequest = request;

            // Index 0 always starts a new sequence at the current viewport.
            // This applies to both the previous query and a completely new query:
            // the first visible occurrence is ordinal 0, then search continues forward.
            if (index == 0) {
                searchProgress = null;
                request.rewindingToTop = false;
                Log.i(TAG, "SEARCH_START_AT_CURRENT_VIEWPORT query="
                        + (request.viewId != null && !request.viewId.isEmpty()
                        ? "id:" + request.viewId : "text:" + request.text));
                attemptActiveWindowSearch(request, 1);
            } else if (tryResumeSearchProgress(request)) {
                // Consecutive occurrence indices reuse their previous global count
                // while the viewport stays where the preceding request left it.
                request.rewindingToTop = false;
                Log.i(TAG, "SEARCH_PROGRESS_RESUMED index=" + index
                        + " totalUniqueMatches=" + request.totalUniqueMatches);
                attemptActiveWindowSearch(request, 1);
            } else {
                // A new non-zero index without compatible progress retains the
                // original absolute-search behavior from the top of the list.
                searchProgress = null;
                rewindActiveWindowToTop(request, 0, 1);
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
        if (activeSearchRequest != null) {
            finishSearch(activeSearchRequest);
        }
        pendingContentWait = null;
        pendingContentWaitRunnable = null;
        if (isReceiverRegistered) {
            unregisterReceiver(focusReceiver);
            isReceiverRegistered = false;
        }
        super.onDestroy();
    }

    /**
     * Selects the requested occurrence only inside the input-focused editable node.
     * It deliberately does not fall back to other editable nodes in the window.
     */
    private void attemptFocusedTextSelection(String query, int occurrenceIndex, int attempt) {
        ActiveWindowSnapshot activeWindow = getActiveWindowSnapshot();
        if (activeWindow.root == null) {
            retryOrFinishTextSelection(query, occurrenceIndex, attempt,
                    "active_window_root_unavailable");
            return;
        }

        AccessibilityNodeInfo focusedNode = null;
        try {
            focusedNode = activeWindow.root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
        } catch (RuntimeException e) {
            Log.w(TAG, "TEXT_SELECTION_FOCUSED_NODE_LOOKUP_FAILED attempt=" + attempt, e);
        }

        if (focusedNode == null) {
            retryOrFinishTextSelection(query, occurrenceIndex, attempt,
                    "no_input_focused_node");
            return;
        }

        boolean editable;
        boolean password;
        boolean enabled;
        try {
            editable = focusedNode.isEditable();
            password = focusedNode.isPassword();
            enabled = focusedNode.isEnabled();
        } catch (RuntimeException e) {
            Log.w(TAG, "TEXT_SELECTION_NODE_PROPERTIES_FAILED attempt=" + attempt, e);
            retryOrFinishTextSelection(query, occurrenceIndex, attempt,
                    "focused_node_properties_unavailable");
            return;
        }

        Log.i(TAG, "TEXT_SELECTION_FOCUSED_NODE"
                + " attempt=" + attempt
                + " editable=" + editable
                + " password=" + password
                + " enabled=" + enabled
                + " inputFocused=" + focusedNode.isFocused()
                + " package=" + focusedNode.getPackageName()
                + " class=" + focusedNode.getClassName()
                + " viewId=" + focusedNode.getViewIdResourceName());

        if (!editable || !enabled) {
            retryOrFinishTextSelection(query, occurrenceIndex, attempt,
                    "focused_node_not_editable_or_disabled");
            return;
        }

        if (password) {
            Log.w(TAG, "TEXT_SELECTION_REJECTED reason=password_field");
            showTextSelectionMessage("La sélection est désactivée dans les champs de mot de passe.");
            return;
        }

        CharSequence nodeText;
        try {
            nodeText = focusedNode.getText();
        } catch (RuntimeException e) {
            Log.w(TAG, "TEXT_SELECTION_TEXT_READ_FAILED", e);
            showTextSelectionMessage("Impossible de lire le texte du champ focalisé.");
            return;
        }

        String fullText = nodeText == null ? "" : nodeText.toString();
        if (fullText.isEmpty()) {
            Log.i(TAG, "TEXT_SELECTION_NO_MATCH reason=empty_field");
            showTextSelectionMessage("Le champ focalisé ne contient aucun texte.");
            return;
        }

        List<Integer> occurrenceStarts = findCaseInsensitiveOccurrences(fullText, query);
        Log.i(TAG, "TEXT_SELECTION_MATCHES"
                + " query=" + cleanLogValue(query)
                + " total=" + occurrenceStarts.size()
                + " requestedIndex=" + occurrenceIndex
                + " textLength=" + fullText.length());

        if (occurrenceIndex >= occurrenceStarts.size()) {
            Log.i(TAG, "TEXT_SELECTION_NO_MATCH reason=occurrence_index_out_of_range"
                    + " requestedIndex=" + occurrenceIndex
                    + " total=" + occurrenceStarts.size());
            showTextSelectionMessage(occurrenceStarts.isEmpty()
                    ? "Aucune correspondance n'a été trouvée."
                    : "Correspondance " + (occurrenceIndex + 1)
                    + " introuvable. " + occurrenceStarts.size()
                    + " correspondance(s) disponible(s).");
            return;
        }

        int selectionStart = occurrenceStarts.get(occurrenceIndex);
        int selectionEnd = selectionStart + query.length();
        Bundle arguments = new Bundle();
        arguments.putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT,
                selectionStart);
        arguments.putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT,
                selectionEnd);

        boolean selected = false;
        try {
            selected = focusedNode.performAction(
                    AccessibilityNodeInfo.ACTION_SET_SELECTION, arguments);
        } catch (RuntimeException e) {
            Log.w(TAG, "TEXT_SELECTION_ACTION_FAILED", e);
        }

        Log.i(TAG, "TEXT_SELECTION_RESULT"
                + " success=" + selected
                + " occurrenceIndex=" + occurrenceIndex
                + " selectionStart=" + selectionStart
                + " selectionEnd=" + selectionEnd
                + " query=" + cleanLogValue(query));

        if (selected) {
            showTextSelectionMessage("Correspondance " + (occurrenceIndex + 1)
                    + " sélectionnée.");
        } else {
            showTextSelectionMessage(
                    "Ce champ ne permet pas de sélectionner automatiquement le texte.");
        }
    }

    private void retryOrFinishTextSelection(String query, int occurrenceIndex,
                                            int attempt, String reason) {
        if (attempt < MAX_ACTIVE_WINDOW_ATTEMPTS) {
            Log.i(TAG, "TEXT_SELECTION_RETRY attempt=" + attempt
                    + "/" + MAX_ACTIVE_WINDOW_ATTEMPTS + " reason=" + reason);
            mainHandler.postDelayed(
                    () -> attemptFocusedTextSelection(query, occurrenceIndex, attempt + 1),
                    ACTIVE_WINDOW_RETRY_DELAY_MS);
        } else {
            Log.w(TAG, "TEXT_SELECTION_RETRIES_EXHAUSTED reason=" + reason);
            showTextSelectionMessage(
                    "Aucun champ de texte modifiable n'est actuellement focalisé.");
        }
    }

    /**
     * Returns every matching UTF-16 offset. Advancing by one character intentionally
     * includes overlapping occurrences, and regionMatches keeps offsets valid for
     * ACTION_SET_SELECTION while comparing without case sensitivity.
     */
    private List<Integer> findCaseInsensitiveOccurrences(String text, String query) {
        List<Integer> starts = new ArrayList<>();
        if (text == null || query == null || query.isEmpty()
                || query.length() > text.length()) {
            return starts;
        }

        int lastStart = text.length() - query.length();
        for (int offset = 0; offset <= lastStart; offset++) {
            if (text.regionMatches(true, offset, query, 0, query.length())) {
                starts.add(offset);
            }
        }
        return starts;
    }

    private void showTextSelectionMessage(String message) {
        Toast.makeText(getApplicationContext(), message, Toast.LENGTH_SHORT).show();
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


    /**
     * Returns the main scrollable content to its beginning before a fresh search.
     * This makes the requested index absolute and independent of the previous request.
     */

    private boolean tryResumeSearchProgress(SearchRequest request) {
        SearchProgress progress = searchProgress;
        if (progress == null || request == null
                || request.index <= progress.lastCompletedIndex
                || !normalizedNodeValue(request.text).equals(normalizedNodeValue(progress.text))
                || !sameNullableString(request.viewId, progress.viewId)
                || request.exact != progress.exact) {
            return false;
        }

        ActiveWindowSnapshot activeWindow = getActiveWindowSnapshot();
        if (activeWindow.root == null) {
            Log.i(TAG, "SEARCH_PROGRESS_NOT_RESUMED reason=active_root_unavailable");
            return false;
        }

        String currentPackage = activeWindow.root.getPackageName() == null
                ? null : activeWindow.root.getPackageName().toString();
        if (!sameNullableString(currentPackage, progress.activePackage)) {
            Log.i(TAG, "SEARCH_PROGRESS_NOT_RESUMED reason=package_changed"
                    + " previous=" + progress.activePackage
                    + " current=" + currentPackage);
            return false;
        }

        List<String> currentSignature = buildViewportSignature(activeWindow.root);
        if (currentSignature.isEmpty()) {
            Log.i(TAG, "SEARCH_PROGRESS_NOT_RESUMED reason=viewport_signature_unavailable");
            return false;
        }

        boolean sameViewport = currentSignature.equals(progress.lastViewportSignature);
        if (!sameViewport && !hasStableProgressIdentities(progress)) {
            Log.i(TAG, "SEARCH_PROGRESS_NOT_RESUMED reason=viewport_changed"
                    + " previousAnchors=" + progress.lastViewportSignature.size()
                    + " currentAnchors=" + currentSignature.size()
                    + " stableCollectionProgress=false");
            return false;
        }

        if (!sameViewport) {
            // A focus action can make Android/MacroDroid rebuild the visible rows even
            // though the user is continuing the same search. For collection rows,
            // row/column identity is stable across viewport movement, so reuse the
            // accumulated ordinals rather than rewinding the RecyclerView to its top.
            Log.i(TAG, "SEARCH_PROGRESS_RESUMED_VIEWPORT_CHANGED"
                    + " previousAnchors=" + progress.lastViewportSignature.size()
                    + " currentAnchors=" + currentSignature.size()
                    + " stableCollectionMatches=" + progress.seenCollectionOrdinals.size()
                    + " stableStaticMatches=" + progress.seenStaticOrdinals.size()
                    + " totalUniqueMatches=" + progress.totalUniqueMatches);
        }

        request.totalUniqueMatches = progress.totalUniqueMatches;
        request.seenCollectionOrdinals.putAll(progress.seenCollectionOrdinals);
        request.seenStaticOrdinals.putAll(progress.seenStaticOrdinals);
        request.previousVisibleMatchKeys.addAll(progress.previousVisibleMatchKeys);
        request.previousVisibleMatchOrdinals.addAll(progress.previousVisibleMatchOrdinals);
        // Save the current viewport as the new baseline for the next consecutive index.
        request.lastViewportSignature.addAll(currentSignature);
        request.activePackage = progress.activePackage;
        return true;
    }

    /**
     * Cross-viewport resume is safe only when every previously counted match has a
     * stable identity. Collection rows use RecyclerView row/column metadata; fixed
     * window matches use their stable ancestor/child-path identity. If any old
     * scrollable match depended on viewport sequence overlap, retain the strict
     * viewport-signature requirement to avoid counting it twice.
     */
    private boolean hasStableProgressIdentities(SearchProgress progress) {
        if (progress == null || progress.totalUniqueMatches <= 0
                || progress.seenCollectionOrdinals.isEmpty()) {
            return false;
        }

        int stableIdentityCount = progress.seenCollectionOrdinals.size()
                + progress.seenStaticOrdinals.size();
        if (stableIdentityCount != progress.totalUniqueMatches) {
            return false;
        }

        for (String key : progress.previousVisibleMatchKeys) {
            if (key == null || !key.contains("|row:")) {
                return false;
            }
        }
        return true;
    }

    private boolean sameNullableString(String first, String second) {
        return first == null ? second == null : first.equals(second);
    }

    /**
     * Builds a signature for the actual scroll viewport rather than the complete
     * accessibility tree. Focus actions can add/remove unrelated accessibility
     * nodes in the window, which must not be mistaken for user scrolling.
     *
     * Collection item coordinates are the most stable anchors. For containers that
     * do not expose collection metadata, use visible text-bearing descendants and
     * their screen bounds as a conservative fallback.
     */
    private List<String> buildViewportSignature(AccessibilityNodeInfo activeRoot) {
        List<String> signature = new ArrayList<>();
        if (activeRoot == null) {
            return signature;
        }

        AccessibilityNodeInfo scrollableRoot = findPrimaryScrollableNode(activeRoot);
        AccessibilityNodeInfo signatureRoot = scrollableRoot != null
                ? scrollableRoot : activeRoot;

        String containerIdentity = String.valueOf(signatureRoot.getPackageName()) + "|"
                + String.valueOf(signatureRoot.getViewIdResourceName()) + "|"
                + String.valueOf(signatureRoot.getClassName());
        signature.add("CONTAINER|" + containerIdentity);

        Set<String> collectionRows = new LinkedHashSet<>();
        List<String> visibleTextAnchors = new ArrayList<>();
        List<AccessibilityNodeInfo> pending = new ArrayList<>();
        pending.add(signatureRoot);
        int visited = 0;

        while (!pending.isEmpty() && visited < MAX_SEARCH_NODES) {
            AccessibilityNodeInfo node = pending.remove(pending.size() - 1);
            if (node == null) {
                continue;
            }
            visited++;

            try {
                if (node.isVisibleToUser()) {
                    String collectionIdentity = getCollectionItemIdentity(node);
                    if (collectionIdentity != null) {
                        collectionRows.add(collectionIdentity);
                    } else {
                        CharSequence text = node.getText();
                        CharSequence description = node.getContentDescription();
                        if ((text != null && text.length() > 0)
                                || (description != null && description.length() > 0)) {
                            android.graphics.Rect bounds = new android.graphics.Rect();
                            node.getBoundsInScreen(bounds);
                            visibleTextAnchors.add(
                                    "TEXT|" + getMatchFingerprint(node) + "|"
                                            + bounds.left + "," + bounds.top + ","
                                            + bounds.right + "," + bounds.bottom);
                        }
                    }
                }

                int childCount = node.getChildCount();
                for (int i = childCount - 1; i >= 0; i--) {
                    AccessibilityNodeInfo child = node.getChild(i);
                    if (child != null) {
                        pending.add(child);
                    }
                }
            } catch (RuntimeException e) {
                Log.w(TAG, "VIEWPORT_SIGNATURE_NODE_FAILED", e);
            }
        }

        if (!collectionRows.isEmpty()) {
            signature.addAll(collectionRows);
            Log.i(TAG, "VIEWPORT_SIGNATURE_BUILT source=collection_rows"
                    + " rows=" + collectionRows.size()
                    + " visited=" + visited);
        } else if (!visibleTextAnchors.isEmpty()) {
            signature.addAll(visibleTextAnchors);
            Log.i(TAG, "VIEWPORT_SIGNATURE_BUILT source=visible_text_bounds"
                    + " anchors=" + visibleTextAnchors.size()
                    + " visited=" + visited);
        } else {
            signature.clear();
            Log.w(TAG, "VIEWPORT_SIGNATURE_UNAVAILABLE visited=" + visited
                    + " scrollableRoot=" + (scrollableRoot != null));
        }

        return signature;
    }

    /**
     * Re-samples after TalkBack focus has been applied. Some apps rebuild small
     * portions of their accessibility tree when focus changes, even without scrolling.
     */
    private void refreshSearchViewportSignature(SearchRequest request) {
        if (request == null || request.finished || activeSearchRequest != request) {
            return;
        }

        ActiveWindowSnapshot activeWindow = getActiveWindowSnapshot();
        if (activeWindow.root == null) {
            Log.w(TAG, "VIEWPORT_SIGNATURE_REFRESH_FAILED reason=active_root_unavailable");
            return;
        }

        List<String> signature = buildViewportSignature(activeWindow.root);
        if (!signature.isEmpty()) {
            request.lastViewportSignature.clear();
            request.lastViewportSignature.addAll(signature);
            request.activePackage = activeWindow.root.getPackageName() == null
                    ? null : activeWindow.root.getPackageName().toString();
            Log.i(TAG, "VIEWPORT_SIGNATURE_REFRESHED anchors=" + signature.size()
                    + " package=" + request.activePackage);
        } else {
            Log.w(TAG, "VIEWPORT_SIGNATURE_REFRESH_FAILED reason=no_stable_anchors");
        }
    }

    private void rewindActiveWindowToTop(SearchRequest request, int completedSteps, int attempt) {
        if (request == null || request.finished || activeSearchRequest != request) {
            return;
        }

        ActiveWindowSnapshot activeWindow = getActiveWindowSnapshot();
        if (activeWindow.root == null) {
            Log.w(TAG, "REWIND_ROOT_UNAVAILABLE attempt="
                    + attempt + "/" + MAX_ACTIVE_WINDOW_ATTEMPTS);
            if (attempt < MAX_ACTIVE_WINDOW_ATTEMPTS) {
                mainHandler.postDelayed(
                        () -> rewindActiveWindowToTop(request, completedSteps, attempt + 1),
                        ACTIVE_WINDOW_RETRY_DELAY_MS);
            } else {
                showNoMatchToast(request, "active_window_root_unavailable_before_rewind");
            }
            return;
        }

        if (completedSteps >= MAX_REWIND_STEPS) {
            Log.w(TAG, "REWIND_LIMIT_REACHED steps=" + completedSteps);
            showNoMatchToast(request, "rewind_step_limit_reached");
            return;
        }

        int nextStep = completedSteps + 1;
        boolean moved = scrollActiveWindowBackward(activeWindow.root, nextStep);
        if (moved) {
            request.rewindSteps = nextStep;
            startContentWait(request, nextStep, activeWindow.root,
                    false, true, SCROLL_RECHECK_DELAY_MS);
            return;
        }

        request.rewindingToTop = false;
        request.rewindSteps = completedSteps;
        Log.i(TAG, "REWIND_TO_TOP_COMPLETED steps=" + completedSteps
                + " reason=no_scrollable_node_moved");
        attemptActiveWindowSearch(request, 1);
    }

    private void attemptActiveWindowSearch(SearchRequest request, int attempt) {
        if (request == null || request.finished || activeSearchRequest != request) {
            return;
        }

        ActiveWindowSnapshot activeWindow = getActiveWindowSnapshot();
        if (activeWindow.root == null) {
            Log.w(TAG, "ACTIVE_WINDOW_ROOT_UNAVAILABLE attempt="
                    + attempt + "/" + MAX_ACTIVE_WINDOW_ATTEMPTS);

            if (attempt < MAX_ACTIVE_WINDOW_ATTEMPTS) {
                mainHandler.postDelayed(
                        () -> attemptActiveWindowSearch(request, attempt + 1),
                        ACTIVE_WINDOW_RETRY_DELAY_MS);
            } else {
                Log.w(TAG, "ACTIVE_WINDOW_ROOT_RETRIES_EXHAUSTED");
                showNoMatchToast(request, "active_window_root_unavailable");
            }
            return;
        }

        List<AccessibilityNodeInfo> matches = findMatchingNodes(request, activeWindow.root);
        registerNewMatches(request, matches, activeWindow.root);

        Log.i(TAG, "ACTIVE_WINDOW_SEARCH attempt=" + attempt
                + " currentTreeMatches=" + matches.size()
                + " totalUniqueMatches=" + request.totalUniqueMatches
                + " requestedGlobalIndex=" + request.index
                + " targetFound=" + (request.targetIdentity != null)
                + " type=" + windowTypeName(activeWindow.type)
                + " rootSource=" + activeWindow.rootSource);

        AccessibilityNodeInfo selected = findCurrentTargetMatch(request, matches);
        if (selected == null
                && finishIfRequestedCollectionIndexIsOutOfRange(
                request, matches, "initial_active_window_scan")) {
            return;
        }
        if (selected != null) {
            boolean targetVisible = selected.isVisibleToUser();
            boolean focused = attemptTargetAccessibilityFocus(request, selected, 0);
            Log.i(TAG, "FOCUS_FINAL_RESULT success=" + focused
                    + " targetVisible=" + targetVisible
                    + " selectedGlobalIndex=" + request.index
                    + " totalUniqueMatches=" + request.totalUniqueMatches
                    + " scrollStep=0");

            // Preserve the established behavior for visible matches. For an offscreen
            // match, continue to the reveal/scroll fallback only if direct focus fails.
            if (focused || targetVisible) {
                if (focused) {
                    refreshSearchViewportSignature(request);
                }
                request.completedSuccessfully = focused;
                finishSearch(request);
                return;
            }
        }

        if (request.targetIdentity != null) {
            AccessibilityNodeInfo target = selected != null
                    ? selected : request.targetSnapshot;
            boolean shown = requestTargetOnScreen(request, target, 0);
            if (shown) {
                startContentWait(request, 0, activeWindow.root,
                        true, false, SCROLL_RECHECK_DELAY_MS);
                return;
            }
        } else {
            Log.i(TAG, "REQUESTED_GLOBAL_OCCURRENCE_NOT_YET_DISCOVERED requestedIndex="
                    + request.index + " totalUniqueMatches=" + request.totalUniqueMatches);
        }

        scrollAndWaitForContent(request, 0, activeWindow);
    }

    /**
     * Counts matches in the current viewport and stable collection items immediately
     * after it. Offscreen collection rows are retained so ACTION_SHOW_ON_SCREEN can
     * bring the requested match into view before accessibility focus is applied.
     *
     * RecyclerView/WebView nodes may be recycled. Collection row/column metadata is
     * preferred; sequence overlap remains the fallback for visible nodes without it.
     */
    private void registerNewMatches(SearchRequest request,
                                    List<AccessibilityNodeInfo> matches,
                                    AccessibilityNodeInfo activeRoot) {
        int skippedOffscreen = 0;
        int retainedOffscreen = 0;
        AccessibilityNodeInfo scrollableRoot = findPrimaryScrollableNode(activeRoot);
        List<MatchEntry> entries = new ArrayList<>();
        List<String> currentScrollKeys = new ArrayList<>();

        // Determine the leading visible position for each matched collection. This
        // prevents rows above the current viewport from being inserted before index 0.
        Map<String, Long> firstVisibleCollectionPositions =
                findVisibleCollectionStartPositions(activeRoot, matches);

        for (AccessibilityNodeInfo node : matches) {
            if (node == null) {
                continue;
            }

            boolean visible = node.isVisibleToUser();
            String collectionIdentity = getCollectionItemIdentity(node);
            boolean insideScrollable = isDescendantOf(node, scrollableRoot)
                    || collectionIdentity != null;

            if (!visible) {
                String collectionGroup = getCollectionGroupIdentity(collectionIdentity);
                Long firstVisiblePosition = collectionGroup == null
                        ? null : firstVisibleCollectionPositions.get(collectionGroup);
                Long nodePosition = getCollectionItemOrder(node);

                // Hidden nodes without stable row/column metadata cannot safely be
                // assigned a global occurrence index. Also ignore hidden rows before
                // the current viewport's first visible item.
                if (collectionIdentity == null || firstVisiblePosition == null
                        || nodePosition == null || nodePosition < firstVisiblePosition) {
                    skippedOffscreen++;
                    Log.i(TAG, "GLOBAL_MATCH_SKIPPED_OFFSCREEN"
                            + " identity=" + getMatchIdentity(node)
                            + " text=" + cleanLogValue(node.getText())
                            + " description=" + cleanLogValue(node.getContentDescription())
                            + " reason=no_forward_collection_position");
                    continue;
                }

                retainedOffscreen++;
                Log.i(TAG, "GLOBAL_MATCH_RETAINED_OFFSCREEN"
                        + " identity=" + collectionIdentity
                        + " rowColumnOrder=" + nodePosition
                        + " firstVisibleOrder=" + firstVisiblePosition
                        + " reason=stable_collection_item_after_viewport_start");
            }

            String key = collectionIdentity != null
                    ? collectionIdentity : getMatchFingerprint(node);
            String staticIdentity = insideScrollable
                    ? null : getStableStaticNodeIdentity(node);

            entries.add(new MatchEntry(
                    node, insideScrollable, collectionIdentity, key, staticIdentity));
            // The overlap sequence describes the visible viewport only. Hidden
            // collection items receive stable ordinals from row/column metadata.
            if (insideScrollable && visible) {
                currentScrollKeys.add(key);
            }
        }

        int overlap = calculateSequenceOverlap(
                request.previousVisibleMatchKeys, currentScrollKeys);
        int registeredThisSnapshot = 0;
        int scrollPosition = 0;
        List<Integer> currentScrollOrdinals = new ArrayList<>();

        for (MatchEntry entry : entries) {
            Integer ordinal;
            boolean visible = entry.node.isVisibleToUser();

            if (!entry.insideScrollableContent) {
                ordinal = request.seenStaticOrdinals.get(entry.staticIdentity);
                if (ordinal == null) {
                    ordinal = request.totalUniqueMatches++;
                    request.seenStaticOrdinals.put(entry.staticIdentity, ordinal);
                    registeredThisSnapshot++;
                }
            } else if (entry.collectionIdentity != null) {
                ordinal = request.seenCollectionOrdinals.get(entry.collectionIdentity);
                if (ordinal == null) {
                    ordinal = request.totalUniqueMatches++;
                    request.seenCollectionOrdinals.put(entry.collectionIdentity, ordinal);
                    registeredThisSnapshot++;
                }
                if (visible) {
                    currentScrollOrdinals.add(ordinal);
                    scrollPosition++;
                }
            } else {
                if (scrollPosition < overlap
                        && request.previousVisibleMatchOrdinals.size()
                        >= request.previousVisibleMatchKeys.size()) {
                    int previousIndex = request.previousVisibleMatchOrdinals.size()
                            - overlap + scrollPosition;
                    ordinal = request.previousVisibleMatchOrdinals.get(previousIndex);
                } else {
                    ordinal = request.totalUniqueMatches++;
                    registeredThisSnapshot++;
                }
                currentScrollOrdinals.add(ordinal);
                scrollPosition++;
            }

            Log.i(TAG, "GLOBAL_MATCH_SEEN ordinal=" + ordinal
                    + " identitySource=" + (!entry.insideScrollableContent
                    ? "fixed_window_content"
                    : (entry.collectionIdentity != null
                    ? (visible ? "collection_metadata" : "offscreen_collection_metadata")
                    : "viewport_sequence"))
                    + " visible=" + visible
                    + " text=" + cleanLogValue(entry.node.getText())
                    + " description=" + cleanLogValue(entry.node.getContentDescription()));

            if (ordinal == request.index && request.targetSnapshot == null) {
                request.targetIdentity = getMatchIdentity(entry.node);
                try {
                    request.targetSnapshot = AccessibilityNodeInfo.obtain(entry.node);
                } catch (RuntimeException e) {
                    Log.w(TAG, "TARGET_NODE_SNAPSHOT_FAILED globalIndex=" + ordinal, e);
                }
                Log.i(TAG, "GLOBAL_TARGET_IDENTIFIED requestedIndex=" + request.index
                        + " identity=" + request.targetIdentity
                        + " visible=" + visible);
            }
        }

        if (!currentScrollKeys.isEmpty()) {
            request.previousVisibleMatchKeys.clear();
            request.previousVisibleMatchKeys.addAll(currentScrollKeys);
            request.previousVisibleMatchOrdinals.clear();
            request.previousVisibleMatchOrdinals.addAll(currentScrollOrdinals);
        }

        request.lastViewportSignature.clear();
        request.lastViewportSignature.addAll(buildViewportSignature(activeRoot));
        request.activePackage = activeRoot == null || activeRoot.getPackageName() == null
                ? null : activeRoot.getPackageName().toString();

        Log.i(TAG, "GLOBAL_MATCH_COUNT totalUniqueMatches=" + request.totalUniqueMatches
                + " registeredThisSnapshot=" + registeredThisSnapshot
                + " viewportOverlap=" + overlap
                + " retainedOffscreenCollectionMatches=" + retainedOffscreen
                + " skippedOffscreenThisSnapshot=" + skippedOffscreen
                + " requestedIndex=" + request.index
                + " targetFound=" + (request.targetIdentity != null));
    }

    /**
     * Returns true when a complete active-window scan contains all currently exposed
     * matches as distinct collection items, including rows Firefox marks offscreen.
     */
    private boolean isCompleteOffscreenCollectionMatchSet(
            SearchRequest request, List<AccessibilityNodeInfo> matches) {
        if (request == null || request.treeScanTruncated
                || matches == null || matches.isEmpty()
                || request.totalUniqueMatches <= 0
                || matches.size() != request.totalUniqueMatches) {
            return false;
        }

        Set<String> collectionItems = new HashSet<>();
        int offscreenMatches = 0;
        for (AccessibilityNodeInfo node : matches) {
            if (node == null) {
                return false;
            }

            String identity = getCollectionItemIdentity(node);
            if (identity == null || !collectionItems.add(identity)) {
                return false;
            }

            try {
                if (!node.isVisibleToUser()) {
                    offscreenMatches++;
                }
            } catch (RuntimeException e) {
                Log.w(TAG, "COMPLETE_COLLECTION_VISIBILITY_FAILED", e);
                return false;
            }
        }

        boolean complete = offscreenMatches > 0;
        Log.i(TAG, "COMPLETE_COLLECTION_MATCH_SET"
                + " complete=" + complete
                + " treeTruncated=" + request.treeScanTruncated
                + " treeMatches=" + matches.size()
                + " totalUniqueMatches=" + request.totalUniqueMatches
                + " distinctCollectionItems=" + collectionItems.size()
                + " offscreenMatches=" + offscreenMatches);
        return complete;
    }

    private boolean finishIfRequestedCollectionIndexIsOutOfRange(
            SearchRequest request, List<AccessibilityNodeInfo> matches, String phase) {
        if (request == null || request.targetIdentity != null
                || request.index < request.totalUniqueMatches
                || !isCompleteOffscreenCollectionMatchSet(request, matches)) {
            return false;
        }

        Log.i(TAG, "SEARCH_EXHAUSTED_IN_ACTIVE_COLLECTION"
                + " phase=" + phase
                + " requestedIndex=" + request.index
                + " totalUniqueMatches=" + request.totalUniqueMatches
                + " currentTreeMatches=" + matches.size());
        showNoMatchToast(request, "requested_index_exceeds_complete_collection_matches");
        return true;
    }

    private boolean isDescendantOf(AccessibilityNodeInfo node,
                                   AccessibilityNodeInfo possibleAncestor) {
        if (node == null || possibleAncestor == null) {
            return false;
        }

        AccessibilityNodeInfo current = node;
        int depth = 0;
        while (current != null && depth++ < 30) {
            try {
                if (current.equals(possibleAncestor)) {
                    return true;
                }
                current = current.getParent();
            } catch (RuntimeException e) {
                Log.w(TAG, "ANCESTOR_CHECK_FAILED", e);
                return false;
            }
        }
        return false;
    }

    /**
     * Fixed elements such as page titles are counted once. The ancestor path and
     * child positions distinguish separate static elements with identical labels.
     */
    private String getStableStaticNodeIdentity(AccessibilityNodeInfo node) {
        StringBuilder identity = new StringBuilder();
        AccessibilityNodeInfo current = node;
        int depth = 0;

        while (current != null && depth++ < 20) {
            AccessibilityNodeInfo parent = null;
            int childIndex = -1;
            try {
                parent = current.getParent();
                if (parent != null) {
                    int childCount = parent.getChildCount();
                    for (int i = 0; i < childCount; i++) {
                        AccessibilityNodeInfo child = parent.getChild(i);
                        if (child != null && child.equals(current)) {
                            childIndex = i;
                            break;
                        }
                    }
                }

                String segment = String.valueOf(current.getClassName()) + "|"
                        + String.valueOf(current.getViewIdResourceName()) + "|"
                        + normalizedNodeValue(current.getText()) + "|"
                        + normalizedNodeValue(current.getContentDescription());
                identity.insert(0, "/" + childIndex + ":" + segment);
                current = parent;
            } catch (RuntimeException e) {
                Log.w(TAG, "STATIC_NODE_IDENTITY_FAILED", e);
                break;
            }
        }

        return identity.toString();
    }

    private int calculateSequenceOverlap(List<String> previous, List<String> current) {
        if (previous == null || current == null || previous.isEmpty() || current.isEmpty()) {
            return 0;
        }

        int maximum = Math.min(previous.size(), current.size());
        for (int length = maximum; length > 0; length--) {
            boolean equal = true;
            int previousStart = previous.size() - length;
            for (int i = 0; i < length; i++) {
                if (!previous.get(previousStart + i).equals(current.get(i))) {
                    equal = false;
                    break;
                }
            }
            if (equal) {
                return length;
            }
        }
        return 0;
    }

    /**
     * Returns a stable row key when Android exposes RecyclerView collection metadata.
     * The row's own AccessibilityNodeInfo hash is deliberately never used.
     */
    private String getCollectionItemIdentity(AccessibilityNodeInfo node) {
        if (node == null) {
            return null;
        }

        AccessibilityNodeInfo itemNode = node;
        AccessibilityNodeInfo.CollectionItemInfo itemInfo = null;
        int depth = 0;
        while (itemNode != null && depth++ < 20) {
            try {
                itemInfo = itemNode.getCollectionItemInfo();
                if (itemInfo != null
                        && itemInfo.getRowIndex() >= 0
                        && itemInfo.getColumnIndex() >= 0) {
                    break;
                }
                itemNode = itemNode.getParent();
            } catch (RuntimeException e) {
                Log.w(TAG, "COLLECTION_ITEM_INFO_READ_FAILED", e);
                return null;
            }
        }

        if (itemNode == null || itemInfo == null) {
            return null;
        }

        AccessibilityNodeInfo container = itemNode;
        depth = 0;
        try {
            while (container != null && depth++ < 20 && !container.isScrollable()) {
                container = container.getParent();
            }
            if (container == null) {
                return null;
            }

            return String.valueOf(container.getPackageName()) + "|"
                    + String.valueOf(container.getViewIdResourceName()) + "|"
                    + String.valueOf(container.getClassName()) + "|row:"
                    + itemInfo.getRowIndex() + "|column:" + itemInfo.getColumnIndex();
        } catch (RuntimeException e) {
            Log.w(TAG, "COLLECTION_IDENTITY_FAILED", e);
            return null;
        }
    }

    /**
     * Finds the first visible row/column position for each collection represented
     * among the matches. This establishes the current-viewport search origin even
     * when the query has no currently visible match but its table still has visible rows.
     */
    private Map<String, Long> findVisibleCollectionStartPositions(
            AccessibilityNodeInfo activeRoot, List<AccessibilityNodeInfo> matches) {
        Map<String, Long> firstPositions = new HashMap<>();
        Set<String> matchedGroups = new HashSet<>();
        if (activeRoot == null || matches == null || matches.isEmpty()) {
            return firstPositions;
        }

        for (AccessibilityNodeInfo match : matches) {
            if (match == null) {
                continue;
            }
            String identity = getCollectionItemIdentity(match);
            String group = getCollectionGroupIdentity(identity);
            if (group != null) {
                matchedGroups.add(group);
            }
        }
        if (matchedGroups.isEmpty()) {
            return firstPositions;
        }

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
                if (node.isVisibleToUser()) {
                    String identity = getCollectionItemIdentity(node);
                    String group = getCollectionGroupIdentity(identity);
                    if (group != null && matchedGroups.contains(group)) {
                        Long position = getCollectionItemOrder(node);
                        if (position != null) {
                            Long previous = firstPositions.get(group);
                            if (previous == null || position < previous) {
                                firstPositions.put(group, position);
                            }
                        }
                    }
                }

                int childCount = node.getChildCount();
                for (int i = childCount - 1; i >= 0; i--) {
                    AccessibilityNodeInfo child = node.getChild(i);
                    if (child != null) {
                        pending.add(child);
                    }
                }
            } catch (RuntimeException e) {
                Log.w(TAG, "COLLECTION_VIEWPORT_SCAN_FAILED visited=" + visited, e);
            }
        }

        Log.i(TAG, "COLLECTION_VIEWPORT_STARTS groups=" + firstPositions.size()
                + " visited=" + visited);
        return firstPositions;
    }

    private String getCollectionGroupIdentity(String collectionIdentity) {
        if (collectionIdentity == null) {
            return null;
        }
        int rowMarker = collectionIdentity.lastIndexOf("|row:");
        return rowMarker < 0 ? null : collectionIdentity.substring(0, rowMarker);
    }

    private Long getCollectionItemOrder(AccessibilityNodeInfo node) {
        if (node == null) {
            return null;
        }

        AccessibilityNodeInfo itemNode = node;
        AccessibilityNodeInfo.CollectionItemInfo itemInfo = null;
        int depth = 0;
        while (itemNode != null && depth++ < 20) {
            try {
                itemInfo = itemNode.getCollectionItemInfo();
                if (itemInfo != null && itemInfo.getRowIndex() >= 0
                        && itemInfo.getColumnIndex() >= 0) {
                    break;
                }
                itemNode = itemNode.getParent();
            } catch (RuntimeException e) {
                Log.w(TAG, "COLLECTION_ITEM_ORDER_READ_FAILED", e);
                return null;
            }
        }

        if (itemNode == null || itemInfo == null) {
            return null;
        }

        return (((long) itemInfo.getRowIndex()) << 32)
                | (((long) itemInfo.getColumnIndex()) & 0xffffffffL);
    }

    private String getMatchFingerprint(AccessibilityNodeInfo node) {
        if (node == null) {
            return "<null>";
        }
        return String.valueOf(node.getPackageName()) + "|"
                + String.valueOf(node.getViewIdResourceName()) + "|"
                + String.valueOf(node.getClassName()) + "|"
                + normalizedNodeValue(node.getText()) + "|"
                + normalizedNodeValue(node.getContentDescription());
    }

    private String normalizedNodeValue(CharSequence value) {
        return value == null ? "" : value.toString().trim().toLowerCase(Locale.ROOT);
    }

    private String getMatchIdentity(AccessibilityNodeInfo node) {
        String collectionIdentity = getCollectionItemIdentity(node);
        return collectionIdentity != null ? collectionIdentity : getMatchFingerprint(node);
    }

    private AccessibilityNodeInfo findCurrentTargetMatch(
            SearchRequest request, List<AccessibilityNodeInfo> matches) {
        if (request.targetIdentity == null || matches == null) {
            return null;
        }

        // The snapshot is the exact node selected at the requested ordinal. Prefer it
        // while it remains visible; identical labels can legitimately occur in rows.
        if (request.targetSnapshot != null) {
            try {
                if (request.targetSnapshot.isVisibleToUser()) {
                    return request.targetSnapshot;
                }
            } catch (RuntimeException e) {
                Log.w(TAG, "TARGET_SNAPSHOT_VISIBILITY_FAILED", e);
            }
        }

        for (AccessibilityNodeInfo node : matches) {
            if (request.targetIdentity.equals(getMatchIdentity(node))) {
                return node;
            }
        }
        return null;
    }

    /**
     * Attempts accessibility focus on the exact match, including when the browser marks
     * its virtual node as offscreen. If it fails, the caller can try scrolling instead.
     */
    private boolean attemptTargetAccessibilityFocus(SearchRequest request,
                                                     AccessibilityNodeInfo target,
                                                     int scrollStep) {
        if (request == null || target == null) {
            return false;
        }

        boolean visible;
        try {
            visible = target.isVisibleToUser();
        } catch (RuntimeException e) {
            Log.w(TAG, "TARGET_VISIBILITY_READ_FAILED", e);
            visible = false;
        }

        if (!visible && request.lastOffscreenFocusAttemptScrollStep == scrollStep) {
            Log.i(TAG, "OFFSCREEN_FOCUS_SKIPPED reason=already_attempted_for_viewport"
                    + " globalIndex=" + request.index
                    + " scrollStep=" + scrollStep);
            return false;
        }
        if (!visible) {
            request.lastOffscreenFocusAttemptScrollStep = scrollStep;
        }

        boolean focused = applyAccessibilityFocus(target);
        Log.i(TAG, "TARGET_ACCESSIBILITY_FOCUS_RESULT success=" + focused
                + " visible=" + visible
                + " globalIndex=" + request.index
                + " scrollStep=" + scrollStep
                + " identity=" + request.targetIdentity);
        return focused;
    }

    private boolean requestTargetOnScreen(SearchRequest request,
                                          AccessibilityNodeInfo target, int scrollStep) {
        if (target == null || request.targetIdentity == null) {
            return false;
        }

        AccessibilityNodeInfo current = target;
        int depth = 0;
        while (current != null && depth < 30) {
            boolean shown = false;
            try {
                shown = current.performAction(
                        AccessibilityNodeInfo.AccessibilityAction.ACTION_SHOW_ON_SCREEN.getId());
            } catch (RuntimeException e) {
                Log.w(TAG, "SHOW_MATCH_ON_SCREEN_FAILED depth=" + depth, e);
            }

            Log.i(TAG, "SHOW_MATCH_ON_SCREEN_ATTEMPT result=" + shown
                    + " globalIndex=" + request.index
                    + " scrollStep=" + scrollStep
                    + " ancestorDepth=" + depth
                    + " class=" + current.getClassName()
                    + " viewId=" + current.getViewIdResourceName());

            if (shown) {
                return true;
            }

            try {
                current = current.getParent();
            } catch (RuntimeException e) {
                Log.w(TAG, "SHOW_MATCH_ON_SCREEN_PARENT_FAILED depth=" + depth, e);
                return false;
            }
            depth++;
        }

        Log.i(TAG, "SHOW_MATCH_ON_SCREEN_EXHAUSTED globalIndex=" + request.index
                + " scrollStep=" + scrollStep + " ancestorsTried=" + depth);
        return false;
    }

    private void startContentWait(SearchRequest request, int scrollStep,
                                  AccessibilityNodeInfo activeRoot,
                                  boolean showOnScreenAttempted,
                                  boolean rewindingToTop, long initialDelayMs) {
        clearPendingContentWait();

        String activePackage = null;
        if (activeRoot != null && activeRoot.getPackageName() != null) {
            activePackage = activeRoot.getPackageName().toString();
        }

        PendingContentWait wait = new PendingContentWait(
                request, scrollStep, activePackage, showOnScreenAttempted, rewindingToTop);
        pendingContentWait = wait;

        Log.i(TAG, "CONTENT_WAIT_BEGIN scrollStep=" + scrollStep
                + " timeoutMs=" + MAX_CONTENT_WAIT_MS
                + " pollIntervalMs=" + CONTENT_POLL_INTERVAL_MS
                + " activePackage=" + activePackage
                + " initialDelayMs=" + initialDelayMs
                + " requestedGlobalIndex=" + request.index
                + " totalUniqueMatches=" + request.totalUniqueMatches);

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
        if (pendingContentWait != wait
                || wait.request.finished
                || activeSearchRequest != wait.request) {
            return;
        }

        SearchRequest request = wait.request;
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
                showNoMatchToast(request, "active_window_root_lost_during_wait");
            }
            return;
        }

        String currentPackage = activeWindow.root.getPackageName() == null
                ? null : activeWindow.root.getPackageName().toString();
        if (wait.activePackage != null
                && !sameNullableString(wait.activePackage, currentPackage)) {
            Log.w(TAG, "CONTENT_WAIT_ABORTED reason=active_package_changed"
                    + " originalPackage=" + wait.activePackage
                    + " currentPackage=" + currentPackage
                    + " requestedIndex=" + request.index);
            clearPendingContentWait();
            finishSearch(request);
            return;
        }

        if (wait.rewindingToTop) {
            clearPendingContentWait();
            Log.i(TAG, "REWIND_CONTENT_SETTLED completedSteps=" + wait.scrollStep);
            rewindActiveWindowToTop(request, wait.scrollStep, 1);
            return;
        }

        List<AccessibilityNodeInfo> matches = findMatchingNodes(request, activeWindow.root);
        registerNewMatches(request, matches, activeWindow.root);

        AccessibilityNodeInfo selected = findCurrentTargetMatch(request, matches);
        if (selected == null
                && finishIfRequestedCollectionIndexIsOutOfRange(
                request, matches, "content_refresh")) {
            clearPendingContentWait();
            return;
        }

        Log.i(TAG, "CONTENT_WAIT_SEARCH scrollStep=" + wait.scrollStep
                + " currentTreeMatches=" + matches.size()
                + " totalUniqueMatches=" + request.totalUniqueMatches
                + " requestedGlobalIndex=" + request.index
                + " targetPresentInCurrentTree=" + (selected != null)
                + " remainingMs=" + Math.max(0L, wait.deadlineUptimeMs - now));

        boolean selectedVisible = selected != null && selected.isVisibleToUser();
        if (selectedVisible) {
            clearPendingContentWait();
            boolean focused = attemptTargetAccessibilityFocus(
                    request, selected, wait.scrollStep);
            Log.i(TAG, "FOCUS_FINAL_RESULT success=" + focused
                    + " targetVisible=true"
                    + " selectedGlobalIndex=" + request.index
                    + " totalUniqueMatches=" + request.totalUniqueMatches
                    + " scrollStep=" + wait.scrollStep
                    + " triggeredAfterContentWait=true");
            if (focused) {
                refreshSearchViewportSignature(request);
            }
            request.completedSuccessfully = focused;
            finishSearch(request);
            return;
        }

        // Firefox exposes the later table rows in its accessibility tree even while
        // isVisibleToUser() is false. Try accessibility focus on that exact virtual
        // node before asking the WebView to scroll. Retry only after the viewport moved.
        if (selected != null && attemptTargetAccessibilityFocus(
                request, selected, wait.scrollStep)) {
            clearPendingContentWait();
            Log.i(TAG, "FOCUS_FINAL_RESULT success=true targetVisible=false"
                    + " selectedGlobalIndex=" + request.index
                    + " totalUniqueMatches=" + request.totalUniqueMatches
                    + " scrollStep=" + wait.scrollStep
                    + " triggeredAfterOffscreenFocus=true");
            refreshSearchViewportSignature(request);
            request.completedSuccessfully = true;
            finishSearch(request);
            return;
        }

        if (request.targetIdentity != null && !wait.showOnScreenAttempted) {
            AccessibilityNodeInfo target = selected != null
                    ? selected : request.targetSnapshot;
            boolean shown = requestTargetOnScreen(request, target, wait.scrollStep);
            wait.showOnScreenAttempted = true;
            if (shown) {
                wait.deadlineUptimeMs = SystemClock.uptimeMillis() + MAX_CONTENT_WAIT_MS;
                schedulePendingContentCheck(wait, SCROLL_RECHECK_DELAY_MS);
                return;
            }
        }

        now = SystemClock.uptimeMillis();
        if (now < wait.deadlineUptimeMs) {
            // Poll even without events: some WebViews do not emit useful accessibility events.
            schedulePendingContentCheck(wait, CONTENT_POLL_INTERVAL_MS);
            return;
        }

        Log.i(TAG, "CONTENT_WAIT_FINISHED scrollStep=" + wait.scrollStep
                + " reason=timeout_or_target_not_visible"
                + " totalUniqueMatches=" + request.totalUniqueMatches);
        clearPendingContentWait();
        scrollAndWaitForContent(request, wait.scrollStep, activeWindow);
    }

    private void scrollAndWaitForContent(SearchRequest request, int currentScrollStep,
                                         ActiveWindowSnapshot activeWindow) {
        if (request == null || request.finished || activeSearchRequest != request) {
            return;
        }

        if (activeWindow.root == null) {
            Log.w(TAG, "AUTO_SCROLL_ABORTED reason=active_root_unavailable");
            showNoMatchToast(request, "active_window_root_unavailable_before_scroll");
            return;
        }

        if (currentScrollStep >= MAX_AUTO_SCROLL_STEPS) {
            Log.w(TAG, "AUTO_SCROLL_LIMIT_REACHED maxSteps=" + MAX_AUTO_SCROLL_STEPS
                    + " totalUniqueMatches=" + request.totalUniqueMatches
                    + " requestedGlobalIndex=" + request.index);
            showNoMatchToast(request, "maximum_scroll_steps_reached");
            dumpActiveWindowTree(activeWindow);
            return;
        }

        int nextStep = currentScrollStep + 1;
        boolean scrolled = scrollActiveWindowForward(activeWindow.root, nextStep);
        if (scrolled) {
            startContentWait(request, nextStep, activeWindow.root,
                    false, false, SCROLL_RECHECK_DELAY_MS);
            return;
        }

        Log.i(TAG, "AUTO_SCROLL_CANNOT_CONTINUE step=" + currentScrollStep
                + " reason=no_active_scrollable_node_moved");
        Log.w(TAG, "ACTIVE_WINDOW_SEARCH_EXHAUSTED scrollSteps=" + currentScrollStep
                + " totalUniqueMatches=" + request.totalUniqueMatches
                + " requestedGlobalIndex=" + request.index
                + " query=" + (request.viewId != null && !request.viewId.isEmpty()
                ? "id:" + request.viewId : "text:" + request.text));
        showNoMatchToast(request, "no_more_scrollable_content");
        dumpActiveWindowTree(activeWindow);
    }


    /**
     * Moves the largest visible scrollable container toward its beginning.
     * It is used only before a new search, never to count matches.
     */
    private boolean scrollActiveWindowBackward(AccessibilityNodeInfo activeRoot, int step) {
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
                Log.w(TAG, "REWIND_NODE_INSPECTION_FAILED step=" + step, e);
            }
        }

        java.util.Collections.sort(candidates,
                (left, right) -> Long.compare(right.area, left.area));

        Log.i(TAG, "REWIND_SCAN step=" + step
                + " inspectedNodes=" + visited
                + " scrollableCandidates=" + candidates.size());

        for (ScrollCandidate candidate : candidates) {
            AccessibilityNodeInfo node = candidate.node;
            boolean moved = false;
            try {
                moved = node.performAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD);
            } catch (RuntimeException e) {
                Log.w(TAG, "REWIND_ACTION_FAILED step=" + step
                        + " class=" + node.getClassName(), e);
            }

            Log.i(TAG, "REWIND_ATTEMPT step=" + step
                    + " moved=" + moved
                    + " package=" + node.getPackageName()
                    + " class=" + node.getClassName()
                    + " viewId=" + node.getViewIdResourceName()
                    + " area=" + candidate.area);

            if (moved) {
                return true;
            }
        }

        if (!activeRoot.isScrollable()) {
            boolean moved = false;
            try {
                moved = activeRoot.performAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD);
            } catch (RuntimeException e) {
                Log.w(TAG, "REWIND_ROOT_ACTION_FAILED step=" + step, e);
            }
            Log.i(TAG, "REWIND_ROOT_ATTEMPT step=" + step + " moved=" + moved);
            if (moved) {
                return true;
            }
        }

        return false;
    }

    private void finishSearch(SearchRequest request) {
        if (request == null || request.finished) {
            return;
        }
        request.finished = true;

        if (request.completedSuccessfully) {
            searchProgress = new SearchProgress(request);
            Log.i(TAG, "SEARCH_PROGRESS_SAVED lastCompletedIndex=" + request.index
                    + " totalUniqueMatches=" + request.totalUniqueMatches);
        }

        if (pendingContentWait != null && pendingContentWait.request == request) {
            clearPendingContentWait();
        }

        if (request.targetSnapshot != null) {
            try {
                request.targetSnapshot.recycle();
            } catch (RuntimeException e) {
                Log.w(TAG, "TARGET_NODE_SNAPSHOT_RECYCLE_FAILED", e);
            }
            request.targetSnapshot = null;
        }

        if (activeSearchRequest == request) {
            activeSearchRequest = null;
        }
    }

    private void showNoMatchToast(SearchRequest request, String reason) {
        if (request == null || request.finished) {
            return;
        }
        Log.i(TAG, "NO_MATCH_TOAST reason=" + reason
                + " totalUniqueMatches=" + request.totalUniqueMatches
                + " requestedGlobalIndex=" + request.index);
        finishSearch(request);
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

    private List<AccessibilityNodeInfo> findMatchingNodes(SearchRequest request,
                                                            AccessibilityNodeInfo activeRoot) {
        List<AccessibilityNodeInfo> matches = new ArrayList<>();
        if (request == null || activeRoot == null) {
            if (request != null) {
                request.treeScanTruncated = false;
            }
            return matches;
        }

        // Search the complete active window so partial matches in fixed labels
        // and other visible regions are not omitted.
        int visited;
        boolean truncated = false;

        if (request.viewId != null && !request.viewId.isEmpty()) {
            List<AccessibilityNodeInfo> found =
                    activeRoot.findAccessibilityNodeInfosByViewId(request.viewId);
            int count = found == null ? 0 : Math.min(found.size(), MAX_SEARCH_NODES);
            for (int i = 0; i < count; i++) {
                AccessibilityNodeInfo node = found.get(i);
                if (node != null) {
                    addMatch(node, matches);
                }
            }
            visited = count;
            truncated = found != null && found.size() > MAX_SEARCH_NODES;
        } else {
            int[] stats = findNodesByText(activeRoot, request.text, request.exact, matches);
            visited = stats[0];
            truncated = stats[1] == 1;
        }

        request.treeScanTruncated = truncated;
        Log.i(TAG, "SEARCH_TREE_SUMMARY scope=complete_active_window"
                + " visited=" + visited
                + " totalMatches=" + matches.size()
                + " truncated=" + truncated
                + " maxNodes=" + MAX_SEARCH_NODES);
        return matches;
    }

    private AccessibilityNodeInfo findPrimaryScrollableNode(AccessibilityNodeInfo root) {
        if (root == null) {
            return null;
        }

        List<ScrollCandidate> candidates = new ArrayList<>();
        List<AccessibilityNodeInfo> pending = new ArrayList<>();
        pending.add(root);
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
                Log.w(TAG, "SEARCH_SCOPE_INSPECTION_FAILED", e);
            }
        }

        java.util.Collections.sort(candidates,
                (left, right) -> Long.compare(right.area, left.area));
        return candidates.isEmpty() ? null : candidates.get(0).node;
    }

    private void addMatch(AccessibilityNodeInfo node,
                          List<AccessibilityNodeInfo> matches) {
        logMatch(node, matches.size(), node.isVisibleToUser());
        matches.add(node);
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
                                  List<AccessibilityNodeInfo> matches) {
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
                addMatch(node, matches);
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
