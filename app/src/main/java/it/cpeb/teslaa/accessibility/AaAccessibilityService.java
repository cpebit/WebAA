package it.cpeb.teslaa.accessibility;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;
import it.cpeb.teslaa.session.SessionRuntime;
import java.lang.ref.WeakReference;
import java.util.ArrayDeque;

public final class AaAccessibilityService extends AccessibilityService {
    private static final int MAX_NODES = 300;
    private static WeakReference<AaAccessibilityService> connected = new WeakReference<>(null);
    private boolean extraViewsEnabled;
    private boolean screenReceiverRegistered;
    private final android.content.BroadcastReceiver screenReceiver = new android.content.BroadcastReceiver() {
        @Override public void onReceive(android.content.Context context, android.content.Intent intent) {
            if (connected.get() != AaAccessibilityService.this) return;
            String action = intent.getAction();
            if (android.content.Intent.ACTION_SCREEN_ON.equals(action)
                    || android.content.Intent.ACTION_SCREEN_OFF.equals(action)
                    || android.content.Intent.ACTION_USER_PRESENT.equals(action)) {
                AaAccessibilityStopController.deviceStateChanged();
                HotspotAccessibilityController.deviceStateChanged();
            }
        }
    };

    /** Foreground fallback for OEMs that delay the unlock broadcast. */
    public static void resumeDeferredShutdown(android.content.Context context) {
        if (!canInteract(context)) return;
        long owner = SessionRuntime.controller().snapshot().generation;
        if (AaAccessibilityStopController.deferredFor(owner))
            AaAccessibilityStopController.deviceStateChanged();
        if (HotspotAccessibilityController.deferredFor(owner))
            HotspotAccessibilityController.deviceStateChanged();
    }
    private long generation = -1;
    private int startAttempts, startOverflowAttempts, startSettingsAttempt;
    private boolean startOverflowAccepted;
    private long lastStartAttemptAt = -1, lastStartOverflowAt = -1;
    private String lastStartWindow;
    private static final int MAX_STOP_ATTEMPTS = 3;
    private static final long STOP_RETRY_INTERVAL_MS = 1500L;
    private int stopAttempts;
    private long lastStopAttemptAt = -1;
    private boolean stopping;
    private boolean visibilityKnown;
    private long lastStopOverflowAt = -1;
    private int stopOverflowAttempts, stopSettingsAttempt;
    private boolean stopOverflowAccepted;
    private String lastStopWindow;
    private long lastAaScanAt = -1, lastHotspotScanAt = -1;
    private String lastWindowMismatch;

    private static boolean hasPackage(AccessibilityNodeInfo root, String expected) {
        return root != null && root.getPackageName() != null && expected.contentEquals(root.getPackageName());
    }

    static boolean scanDue(long now, long previous) {
        return previous < 0 || now - previous >= 80L;
    }

    /** Only exposed, unambiguous target app windows are eligible behind
     * system overlays. Modal-blocked windows are excluded by getWindows. */
    private AccessibilityNodeInfo ownedRoot(String expected) {
        AccessibilityNodeInfo active = getRootInActiveWindow();
        if (hasPackage(active, expected)) {
            lastWindowMismatch = null;
            return active;
        }
        String mismatch = expected + " active=" + (active == null ? "none" : active.getPackageName());
        if (!mismatch.equals(lastWindowMismatch)) {
            lastWindowMismatch = mismatch;
            it.cpeb.teslaa.helpers.Log.d("WebAA-Accessibility", "WINDOW_MISMATCH " + mismatch);
        }
        AccessibilityNodeInfo candidate = null;
        try {
            for (AccessibilityWindowInfo window : getWindows()) {
                if (window.getType() != AccessibilityWindowInfo.TYPE_APPLICATION) continue;
                AccessibilityNodeInfo root = window.getRoot();
                if (hasPackage(root, expected) && root.isVisibleToUser()) {
                    if (candidate != null && candidate.getWindowId() != root.getWindowId()) return null;
                    candidate = root;
                } else if (window.isActive() || window.isFocused()) {
                    // Do not operate on background settings behind another app.
                    return null;
                }
            }
        } catch (RuntimeException unavailable) { return null; }
        return candidate;
    }

    @Override // android.accessibilityservice.AccessibilityService
    protected void onServiceConnected() {
        super.onServiceConnected();
        connected = new WeakReference<>(this);
        if (!screenReceiverRegistered) {
            android.content.IntentFilter filter = new android.content.IntentFilter();
            filter.addAction(android.content.Intent.ACTION_SCREEN_ON);
            filter.addAction(android.content.Intent.ACTION_SCREEN_OFF);
            filter.addAction(android.content.Intent.ACTION_USER_PRESENT);
            androidx.core.content.ContextCompat.registerReceiver(this, screenReceiver, filter,
                    androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED);
            screenReceiverRegistered = true;
        }
        setHotspotViews(false);
        resetForGeneration(AaAccessibilityController.actionGeneration());
        AaAccessibilitySetupActivity.serviceConnected();
        it.cpeb.teslaa.session.SessionDashboardActivity.automationConnected(this);
        resumeDeferredShutdown(this);
    }

    @Override // android.accessibilityservice.AccessibilityService
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event != null && event.getPackageName() != null && "com.android.settings".contentEquals(event.getPackageName())) {
            if (HotspotAccessibilityController.armed()) {
                HotspotAccessibilityController.settingsEvent();
                scanHotspotWindow();
            }
            return;
        }
        if (event == null || event.getPackageName() == null || !"com.google.android.projection.gearhead".contentEquals(event.getPackageName())) {
            return;
        }
        handleAaWindow();
    }

    /** Event and watchdog signals share the same generation-checked UI handler. */
    private void handleAaWindow() {
        long started = android.os.SystemClock.elapsedRealtime();
        if (!canInteract(this) || !scanDue(started, lastAaScanAt)) return;
        lastAaScanAt = started;
        try {
            inspectAaWindow();
        } finally {
            long elapsed = android.os.SystemClock.elapsedRealtime() - started;
            if (elapsed >= 500) it.cpeb.teslaa.helpers.Log.d("WebAA-AA",
                    "AA_WINDOW_SCAN_SLOW ms=" + elapsed);
        }
    }

    private void inspectAaWindow() {
        long stopGeneration = AaAccessibilityStopController.actionGeneration();
        boolean stopRequest = stopGeneration >= 0;
        long currentGeneration = stopRequest ? stopGeneration : AaAccessibilityController.actionGeneration();
        if (currentGeneration < 0) {
            // An owned Stop may temporarily have no active settings window while
            // Dashboard resumes. Do not mistake that transition for manual recovery.
            it.cpeb.teslaa.session.SessionController.Snapshot current = SessionRuntime.controller().snapshot();
            if (current.active() || AaAccessibilityStopController.pendingFor(current.generation))
                return;
            // Read-only verification after a failed/unavailable automated Stop:
            // user may open AA settings and stop its server manually.
            if (AaAccessibilityStopController.isUnconfirmed(this)) {
                AccessibilityNodeInfo observed = getRootInActiveWindow();
                if (observed != null && observed.getPackageName() != null
                        && AaAccessibilityController.AA_PACKAGE.contentEquals(observed.getPackageName())) {
                    AccessibilityNodeInfo start = find(observed, AaAccessibilityLabels.Kind.START);
                    if (start != null && freshControl(start, AaAccessibilityLabels.Kind.START))
                        AaAccessibilityStopController.manualStopObserved(this);
                }
            }
            return;
        }
        if (this.generation != currentGeneration || this.stopping != stopRequest) {
            resetForGeneration(currentGeneration);
            this.stopping = stopRequest;
        }
        // Verify the settled menu after STOP. Allow one verification-only overflow
        // opening if the popup was dismissed; never click STOP again here.
        boolean verificationOnly = stopRequest && AaAccessibilityStopController.awaitingVerificationReopen(currentGeneration);
        if (verificationOnly && !AaAccessibilityStopController.verificationProbeReady(currentGeneration)) {
            noteStopWindow("VERIFYING_STOP");
            return;
        }
        long rootStarted = android.os.SystemClock.elapsedRealtime();
        AccessibilityNodeInfo root = ownedRoot(AaAccessibilityController.AA_PACKAGE);
        long rootElapsed = android.os.SystemClock.elapsedRealtime() - rootStarted;
        if (rootElapsed >= 500) it.cpeb.teslaa.helpers.Log.d("WebAA-AA", "AA_ROOT_QUERY_SLOW ms=" + rootElapsed);
        boolean aaVisible = root != null && root.getPackageName() != null
                && AaAccessibilityController.AA_PACKAGE.contentEquals(root.getPackageName());
        if (stopRequest) AaAccessibilityStopController.windowObserved(currentGeneration, aaVisible);
        if (!aaVisible) {
            if (stopRequest) noteStopWindow(root == null ? "NO_WINDOW" : "OTHER_WINDOW");
            else noteStartWindow(root == null ? "NO_WINDOW" : "OTHER_WINDOW");
            return;
        }
        if (verificationOnly) {
            AccessibilityNodeInfo control = find(root, AaAccessibilityLabels.Kind.START,
                    AaAccessibilityLabels.Kind.STOP, AaAccessibilityLabels.Kind.OVERFLOW);
            // Empty transitional trees are not verification attempts.
            if (control == null || !AaAccessibilityStopController.takeVerificationProbe(currentGeneration)) return;
            boolean confirmed = control != null && freshControl(control, AaAccessibilityLabels.Kind.START)
                    && AaAccessibilityStopController.actionGeneration() == currentGeneration;
            it.cpeb.teslaa.helpers.Log.d("WebAA-AA-Stop", "AA_STOP_VERIFY_PROBE generation="
                    + currentGeneration + " confirmed=" + confirmed);
            if (confirmed) {
                noteStopWindow("START_CONTROL");
                AaAccessibilityStopController.completed(this);
            } else if (control != null && matches(control, AaAccessibilityLabels.Kind.OVERFLOW)
                    && AaAccessibilityStopController.actionGeneration() == currentGeneration
                    && AaAccessibilityStopController.takeVerificationMenuAttempt(currentGeneration)) {
                // AA can dismiss its popup on STOP. Inspect its actual menu once,
                // without navigating away or performing a second STOP click.
                boolean accepted = clickFreshControl(control, AaAccessibilityLabels.Kind.OVERFLOW);
                it.cpeb.teslaa.helpers.Log.d("WebAA-AA-Stop", "AA_STOP_VERIFY_MENU generation="
                        + currentGeneration + " accepted=" + accepted);
                if (accepted) AaAccessibilityStopController.verificationMenuOpened(currentGeneration);
            }
            return;
        }
        if (this.stopping) {
            handleStop(root, currentGeneration);
            return;
        }
        int settingsAttempt = AaAccessibilityController.openAttempt(currentGeneration);
        if (settingsAttempt <= 0) return;
        if (startSettingsAttempt != settingsAttempt) {
            startSettingsAttempt = settingsAttempt;
            startOverflowAttempts = 0;
            lastStartOverflowAt = -1;
            startOverflowAccepted = false;
        }
        AccessibilityNodeInfo control = find(root, AaAccessibilityLabels.Kind.STOP,
                AaAccessibilityLabels.Kind.START, AaAccessibilityLabels.Kind.OVERFLOW);
        if (control == null) { noteStartWindow("NO_CONTROL"); return; }
        if (matches(control, AaAccessibilityLabels.Kind.STOP)) {
            noteStartWindow("STOP_CONTROL");
            if (!AaAccessibilityController.completed(currentGeneration) || !SessionRuntime.active(currentGeneration)) {
                return;
            }
            return;
        }
        long now = android.os.SystemClock.elapsedRealtime();
        if (matches(control, AaAccessibilityLabels.Kind.START)) {
            noteStartWindow("START_CONTROL");
            if (!retryDue(now, lastStartAttemptAt, startAttempts)
                    || AaAccessibilityController.actionGeneration() != currentGeneration
                    || !AaServerOwnership.beginStartAction(currentGeneration)) return;
            lastStartAttemptAt = now;
            startAttempts++;
            boolean accepted = clickFreshControl(control, AaAccessibilityLabels.Kind.START);
            it.cpeb.teslaa.helpers.Log.d("WebAA-AA", "AA_START_CLICK generation=" + currentGeneration
                    + " attempt=" + startAttempts + " settingsAttempt=" + settingsAttempt + " accepted=" + accepted);
            // A rejected click must leave the same generation armed. Once
            // accepted, never click START again while awaiting AAP.
            if (AaServerOwnership.finishStartAction(currentGeneration, accepted))
                AaAccessibilityController.completed(currentGeneration);
            return;
        }
        noteStartWindow("OVERFLOW");
        // An accepted overflow click opens a popup asynchronously. Clicking
        // the same overflow again can close it while a stale tree is visible.
        // Retry rejected clicks, but wait for a new owned settings opening
        // after acceptance. START itself keeps its generation-wide limit.
        if (menuRetryDue(now, lastStartOverflowAt, startOverflowAttempts, startOverflowAccepted)
                && AaAccessibilityController.actionGeneration() == currentGeneration) {
            lastStartOverflowAt = now;
            startOverflowAttempts++;
            startOverflowAccepted = clickFreshControl(control, AaAccessibilityLabels.Kind.OVERFLOW);
            it.cpeb.teslaa.helpers.Log.d("WebAA-AA", "AA_START_OVERFLOW generation=" + currentGeneration
                    + " attempt=" + startOverflowAttempts + " settingsAttempt=" + settingsAttempt
                    + " accepted=" + startOverflowAccepted);
        }
    }

    /** Inspect the owned AA screen if Android did not dispatch another event. */
    static void scanAaWindow() {
        AaAccessibilityService service = connected.get();
        if (service != null && (AaAccessibilityStopController.actionGeneration() >= 0
                || AaAccessibilityController.actionGeneration() >= 0)) service.handleAaWindow();
    }

    /** UI automation cannot safely operate on a noninteractive or locked display. */
    static boolean canInteract(android.content.Context context) {
        android.os.PowerManager power = context.getSystemService(android.os.PowerManager.class);
        android.app.KeyguardManager keyguard = context.getSystemService(android.app.KeyguardManager.class);
        return power != null && power.isInteractive() && keyguard != null && !keyguard.isKeyguardLocked();
    }

    static void returnToDashboard(android.content.Context context) {
        AaAccessibilityService service = connected.get();
        SessionRuntime.openLauncher(service == null ? context : service, false);
    }

    /** Foreground fallback only after Dashboard has finished its own AA request. */
    public static void returnFromOwnedAaSettings(long owner) {
        AaAccessibilityService service = connected.get();
        if (service == null || SessionRuntime.controller().snapshot().generation != owner) return;
        AccessibilityNodeInfo root = service.getRootInActiveWindow();
        if (root != null && root.getPackageName() != null
                && AaAccessibilityController.AA_PACKAGE.contentEquals(root.getPackageName())) {
            it.cpeb.teslaa.helpers.Log.i("WebAA-AA", "AA_SETTINGS_RETURN_DASHBOARD generation=" + owner);
            returnToDashboard(service);
        }
    }

    static void scanHotspotWindow() {
        AaAccessibilityService service = connected.get();
        if (service != null && HotspotAccessibilityController.armed()) {
            long now = android.os.SystemClock.elapsedRealtime();
            if (!scanDue(now, service.lastHotspotScanAt)) return;
            service.lastHotspotScanAt = now;
            service.setHotspotViews(true);
            HotspotAccessibilityController.handle(service.ownedRoot(HotspotAccessibilityController.SETTINGS_PACKAGE));
        }
    }

    static boolean isConnected() {
        return connected.get() != null;
    }

    static void restoreNormalViews() {
        AaAccessibilityService service = connected.get();
        if (service != null) {
            service.setHotspotViews(false);
        }
    }

    static int hotspotViewFlags(int flags, boolean enabled) {
        return enabled ? flags | 2 : (~2) & flags;
    }

    private void setHotspotViews(boolean enabled) {
        if (this.visibilityKnown && this.extraViewsEnabled == enabled) {
            return;
        }
        try {
            AccessibilityServiceInfo info = getServiceInfo();
            if (info == null) {
                return;
            }
            int flags = hotspotViewFlags(info.flags, enabled);
            if (info.flags != flags) {
                info.flags = flags;
                setServiceInfo(info);
            }
            this.visibilityKnown = true;
            this.extraViewsEnabled = enabled;
        } catch (RuntimeException e) {
        }
    }

    private void handleStop(AccessibilityNodeInfo root, long generation) {
        int settingsAttempt = AaAccessibilityStopController.openAttempt(generation);
        if (settingsAttempt <= 0) return;
        if (stopSettingsAttempt != settingsAttempt) {
            stopSettingsAttempt = settingsAttempt;
            stopOverflowAttempts = 0;
            lastStopOverflowAt = -1;
            stopOverflowAccepted = false;
        }
        // Preserve the priority of START over stale STOP and overflow nodes.
        AccessibilityNodeInfo control = find(root, AaAccessibilityLabels.Kind.START,
                AaAccessibilityLabels.Kind.STOP, AaAccessibilityLabels.Kind.OVERFLOW);
        if (control != null && matches(control, AaAccessibilityLabels.Kind.START)) {
            noteStopWindow("START_CONTROL");
            if (freshControl(control, AaAccessibilityLabels.Kind.START))
                AaAccessibilityStopController.completed(this);
            return;
        }
        if (control != null && matches(control, AaAccessibilityLabels.Kind.STOP)) {
            noteStopWindow("STOP_CONTROL");
            long now = android.os.SystemClock.elapsedRealtime();
            if (retryDue(now, lastStopAttemptAt, stopAttempts)
                    && AaAccessibilityStopController.actionGeneration() == generation) {
                lastStopAttemptAt = now;
                stopAttempts++;
                long actionStarted = android.os.SystemClock.elapsedRealtime();
                boolean accepted = clickFreshControl(control, AaAccessibilityLabels.Kind.STOP);
                it.cpeb.teslaa.helpers.Log.d("WebAA-AA-Stop",
                    "AA_STOP_CLICK attempt=" + stopAttempts + " accepted=" + accepted
                    + " ms=" + (android.os.SystemClock.elapsedRealtime() - actionStarted));
                if (accepted) AaAccessibilityStopController.stopClicked(generation);
            }
            return;
        }
        noteStopWindow(control == null ? "NO_CONTROL" : "OVERFLOW");
        long now = android.os.SystemClock.elapsedRealtime();
        if (control != null && menuRetryDue(now, lastStopOverflowAt, stopOverflowAttempts, stopOverflowAccepted)
                && AaAccessibilityStopController.actionGeneration() == generation) {
            lastStopOverflowAt = now;
            stopOverflowAttempts++;
            long actionStarted = android.os.SystemClock.elapsedRealtime();
            stopOverflowAccepted = clickFreshControl(control, AaAccessibilityLabels.Kind.OVERFLOW);
            it.cpeb.teslaa.helpers.Log.d("WebAA-AA-Stop",
                "AA_STOP_OVERFLOW attempt=" + stopOverflowAttempts + " settingsAttempt=" + settingsAttempt
                + " accepted=" + stopOverflowAccepted
                + " ms=" + (android.os.SystemClock.elapsedRealtime() - actionStarted));
        }
    }

    static boolean retryDue(long now, long lastAttempt, int attempts) {
        return attempts < MAX_STOP_ATTEMPTS
                && (lastAttempt < 0 || now - lastAttempt >= STOP_RETRY_INTERVAL_MS);
    }

    static boolean menuRetryDue(long now, long lastAttempt, int attempts, boolean accepted) {
        return !accepted && attempts < 2 && retryDue(now, lastAttempt, attempts);
    }

    private static boolean freshControl(AccessibilityNodeInfo node, AaAccessibilityLabels.Kind kind) {
        try {
            return node.refresh() && eligible(node) && matches(node, kind);
        } catch (RuntimeException obsolete) {
            return false;
        }
    }

    private static boolean clickFreshControl(AccessibilityNodeInfo node, AaAccessibilityLabels.Kind kind) {
        try {
            return freshControl(node, kind) && click(node);
        } catch (RuntimeException obsolete) {
            return false;
        }
    }

    private void noteStartWindow(String state) {
        if (state.equals(lastStartWindow)) return;
        lastStartWindow = state;
        it.cpeb.teslaa.helpers.Log.d("WebAA-AA", "AA_START_WINDOW generation=" + generation + " state=" + state);
    }

    private void noteStopWindow(String state) {
        if (state.equals(lastStopWindow)) return;
        lastStopWindow = state;
        it.cpeb.teslaa.helpers.Log.d("WebAA-AA-Stop", "AA_STOP_WINDOW generation=" + generation + " state=" + state);
    }

    private void resetForGeneration(long next) {
        this.generation = next;
        this.startAttempts = this.startOverflowAttempts = this.startSettingsAttempt = 0;
        this.startOverflowAccepted = false;
        this.lastStartAttemptAt = this.lastStartOverflowAt = -1;
        this.lastStartWindow = null;
        this.stopAttempts = 0;
        this.lastStopAttemptAt = -1;
        this.lastStopOverflowAt = -1;
        this.stopOverflowAttempts = this.stopSettingsAttempt = 0;
        this.stopOverflowAccepted = false;
        this.lastStopWindow = null;
    }

    private static boolean matches(AccessibilityNodeInfo node, AaAccessibilityLabels.Kind kind) {
        return AaAccessibilityLabels.matches(kind, node.getText(), node.getContentDescription(),
                node.getViewIdResourceName());
    }

    /** One bounded breadth-first traversal, preserving the caller's control priority. */
    private static AccessibilityNodeInfo find(AccessibilityNodeInfo root, AaAccessibilityLabels.Kind... priority) {
        long started = android.os.SystemClock.elapsedRealtime();
        ArrayDeque<AccessibilityNodeInfo> queue = new ArrayDeque<>();
        queue.add(root);
        AccessibilityNodeInfo best = null;
        int bestPriority = priority.length;
        int seen = 0;
        while (!queue.isEmpty() && seen++ < MAX_NODES) {
            AccessibilityNodeInfo node = queue.removeFirst();
            if (eligible(node)) {
                CharSequence text = node.getText(), description = node.getContentDescription();
                String id = node.getViewIdResourceName();
                for (int i = 0; i < bestPriority; i++) {
                    if (AaAccessibilityLabels.matches(priority[i], text, description, id)) {
                        if (i == 0) {
                            noteTraversalTime(started, seen);
                            return node;
                        }
                        best = node;
                        bestPriority = i;
                        break;
                    }
                }
            }
            int children = node.getChildCount();
            for (int i = 0; i < children && queue.size() + seen < MAX_NODES; i++) {
                long childStarted = android.os.SystemClock.elapsedRealtime();
                AccessibilityNodeInfo child = node.getChild(i);
                long childElapsed = android.os.SystemClock.elapsedRealtime() - childStarted;
                if (childElapsed >= 500) {
                    it.cpeb.teslaa.helpers.Log.d("WebAA-AA", "AA_CHILD_QUERY_SLOW ms="
                            + childElapsed + " node=" + seen + " child=" + i);
                    // A stale tree is not reliable evidence for a lower-priority
                    // control. Retry through the existing watchdog.
                    noteTraversalTime(started, seen);
                    return null;
                }
                if (child != null) queue.addLast(child);
            }
        }
        noteTraversalTime(started, seen);
        return best;
    }

    private static void noteTraversalTime(long started, int seen) {
        long elapsed = android.os.SystemClock.elapsedRealtime() - started;
        if (elapsed >= 500) it.cpeb.teslaa.helpers.Log.d("WebAA-AA", "AA_TREE_SCAN_SLOW ms=" + elapsed + " nodes=" + seen);
    }

    private static boolean eligible(AccessibilityNodeInfo node) {
        return node.isEnabled() && node.isVisibleToUser() && node.getPackageName() != null && "com.google.android.projection.gearhead".contentEquals(node.getPackageName());
    }

    private static boolean click(AccessibilityNodeInfo node) {
        AccessibilityNodeInfo current = node;
        for (int depth = 0; current != null && depth < 5; depth++) {
            if (eligible(current) && current.isClickable()) {
                try {
                    return current.performAction(16);
                } catch (RuntimeException e) {
                    return false;
                }
            }
            current = current.getParent();
        }
        return false;
    }

    @Override // android.accessibilityservice.AccessibilityService
    public void onInterrupt() {
        AaAccessibilityController.disarm();
        AaAccessibilityStopController.interrupted(this);
        HotspotAccessibilityController.interrupted();
    }

    @Override // android.app.Service
    public void onDestroy() {
        if (screenReceiverRegistered) {
            unregisterReceiver(screenReceiver);
            screenReceiverRegistered = false;
        }
        if (connected.get() == this) {
            connected.clear();
        }
        AaAccessibilityController.disarm();
        AaAccessibilityStopController.interrupted(this);
        HotspotAccessibilityController.interrupted();
        super.onDestroy();
    }
}
