package it.cpeb.teslaa.accessibility;

import android.app.Activity;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.Toast;
import androidx.preference.PreferenceManager;
import it.cpeb.teslaa.session.SessionController;
import it.cpeb.teslaa.session.SessionDashboardActivity;
import it.cpeb.teslaa.session.SessionLanguage;
import it.cpeb.teslaa.helpers.Log;
import it.cpeb.teslaa.session.SessionRuntime;
import it.cpeb.teslaa.R;
import java.lang.ref.WeakReference;
import java.util.function.BooleanSupplier;

public final class HotspotAccessibilityController {
    public static final String DISABLE_ON_STOP = "hotspot_disable_on_stop";
    public static final String ENABLE_ON_START = "hotspot_enable_on_start";
    static final String SETTINGS_PACKAGE = "com.android.settings";
    private static Request current;
    private static int polls;
    private static int settingsEvents;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static String lastRequest = "none";
    private static String lastStatus = "not_requested";

    private static final class Request {
        final WeakReference<Activity> activity;
        final Context app;
        boolean clicked;
        int clickAttempts;
        long lastClickAt = -1;
        long openedAt = -1;
        final Runnable confirmed;
        final boolean enable;
        boolean opened;
        boolean returned;
        int settingsReopens;
        int dashboardRequests;
        long dashboardRequestedAt = -1;
        final long owner;
        long until;
        long waitingSince = -1;
        final BooleanSupplier validStart;

        Request(Context context, boolean enable, long owner, Activity activity, BooleanSupplier validStart, Runnable confirmed) {
            this.app = context.getApplicationContext();
            this.enable = enable;
            this.owner = owner;
            this.activity = new WeakReference<>(activity);
            this.validStart = validStart;
            this.confirmed = confirmed;
            this.until = SystemClock.elapsedRealtime() + (enable ? 15000L : 60000L);
            this.opened = enable;
            if (enable) this.openedAt = SystemClock.elapsedRealtime();
        }
    }

    private HotspotAccessibilityController() {
    }

    public static boolean enabledOnStart(Context context) {
        return PreferenceManager.getDefaultSharedPreferences(context).getBoolean(ENABLE_ON_START, false);
    }

    public static void beginEnable(Activity activity, BooleanSupplier stillRequested, Runnable confirmed) {
        if (enabledOnStart(activity) && AaAccessibilityController.ready(activity)) {
            disarm();
            current = new Request(activity, true, -1L, activity, stillRequested, confirmed);
            resetDiagnostics("start");
            MAIN.post(HotspotAccessibilityController::watch);
        }
    }

    public static void beginDisable(Context context, long owner) {
        if (owner >= 0 && PreferenceManager.getDefaultSharedPreferences(context).getBoolean(DISABLE_ON_STOP, false)) {
            if (current == null || current.enable || current.owner != owner) {
                disarm();
                current = new Request(context, false, owner, null, null, null);
                resetDiagnostics("stop");
                MAIN.post(HotspotAccessibilityController::watch);
            }
        }
    }

    /** Reuse the existing watchdog immediately when transport or AA Stop releases its gate. */
    public static void wakeAfterStopProgress(long owner) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            MAIN.post(() -> wakeAfterStopProgress(owner));
            return;
        }
        Request request = current;
        if (request == null || request.enable || request.owner != owner) return;
        MAIN.removeCallbacksAndMessages(null);
        MAIN.post(HotspotAccessibilityController::watch);
    }

    static void deviceStateChanged() {
        Request request = current;
        if (request == null || request.enable) return;
        MAIN.removeCallbacksAndMessages(null);
        MAIN.post(HotspotAccessibilityController::watch);
    }

    public static boolean deferredFor(long owner) {
        Request request = current;
        return request != null && request.waitingSince >= 0 && pendingDisableFor(owner);
    }

    public static boolean pendingDisableFor(long owner) {
        Request request = current;
        return request != null && !request.enable && request.owner == owner && valid(request);
    }

    private static boolean valid(Request request) {
        Activity activity;
        if (request == null || current != request) {
            return false;
        }
        if (request.enable) {
            return (!enabledOnStart(request.app) || (activity = request.activity.get()) == null || activity.isFinishing() || activity.isDestroyed() || !request.validStart.getAsBoolean()) ? false : true;
        }
        if (!PreferenceManager.getDefaultSharedPreferences(request.app).getBoolean(DISABLE_ON_STOP, false)) {
            return false;
        }
        SessionController.Snapshot state = SessionRuntime.controller().snapshot();
        if (state.generation != request.owner || state.restartPending) {
            return false;
        }
        return state.state == SessionController.State.STOPPING || terminal(state);
    }

    static boolean terminal(SessionController.Snapshot state) {
        return state.state == SessionController.State.IDLE || state.state == SessionController.State.ERROR;
    }

    public static void watch() {
        Request request = current;
        if (!valid(request)) {
            disarm();
            return;
        }
        if (!request.enable) {
            SessionController.Snapshot state = SessionRuntime.controller().snapshot();
            if (!state.cleanupRequired && terminal(state)) {
                boolean waitingAa = AaAccessibilityStopController.pendingFor(request.owner);
                if (waitingAa || !AaAccessibilityService.canInteract(request.app)) {
                    String status = waitingAa ? "waiting_for_aa_stop" : "waiting_for_interactive";
                    if (!status.equals(lastStatus))
                        Log.d("WebAA-Hotspot", (waitingAa ? "HOTSPOT_WAIT_AA_STOP" : "HOTSPOT_WAIT_INTERACTIVE")
                                + " generation=" + request.owner);
                    lastStatus = status;
                    if (request.waitingSince < 0) request.waitingSince = SystemClock.elapsedRealtime();
                    MAIN.removeCallbacksAndMessages(null);
                    return;
                }
                if (request.waitingSince >= 0) {
                    long now = SystemClock.elapsedRealtime();
                    request.until = AaAccessibilityStopController.resumeDeadline(request.until, request.waitingSince, now);
                    request.openedAt = AaAccessibilityStopController.resumeDeadline(request.openedAt, request.waitingSince, now);
                    request.dashboardRequestedAt = AaAccessibilityStopController.resumeDeadline(request.dashboardRequestedAt, request.waitingSince, now);
                    request.lastClickAt = AaAccessibilityStopController.resumeDeadline(request.lastClickAt, request.waitingSince, now);
                    request.waitingSince = -1;
                    Log.i("WebAA-Hotspot", "HOTSPOT_RESUME_STOP generation=" + request.owner);
                }
            }
        }
        if (SystemClock.elapsedRealtime() >= request.until) {
            lastStatus = "timeout_after_" + lastStatus;
            if (!request.enable) Log.w("WebAA-Hotspot", "HOTSPOT_STOP_UNCONFIRMED generation=" + request.owner
                    + " reason=" + lastStatus);
            disarm();
            manualNotice(request.app);
            return;
        }
        if (!request.enable) {
            SessionController.Snapshot state = SessionRuntime.controller().snapshot();
            if (state.cleanupRequired || !terminal(state)) {
                MAIN.postDelayed(HotspotAccessibilityController::watch, 500L);
                return;
            }
            if (!AaAccessibilityController.ready(request.app)) {
                lastStatus = "service_or_consent_unavailable";
                Log.w("WebAA-Hotspot", "HOTSPOT_STOP_UNCONFIRMED generation=" + request.owner
                        + " reason=" + lastStatus);
                disarm();
                manualNotice(request.app);
                return;
            }
            // A result alone is not proof that Settings disappeared.
            if (request.opened && (!SessionDashboardActivity.isHotspotShutdownOpen(request.owner)
                    || (request.returned && SessionDashboardActivity.hotspotShutdownDashboardResumed(request.owner)))) {
                if (request.settingsReopens >= 1) {
                    lastStatus = "settings_returned_without_confirmation";
                    disarm();
                    manualNotice(request.app);
                    return;
                }
                SessionDashboardActivity.finishHotspotShutdown(request.owner);
                request.settingsReopens++;
                request.opened = false;
                request.returned = false;
                request.dashboardRequests = 0;
                request.dashboardRequestedAt = -1;
                Log.d("WebAA-Hotspot", "HOTSPOT_SETTINGS_RECHECK generation=" + request.owner);
            }
        }
        if (!request.enable && !request.opened) {
            if (SessionDashboardActivity.canOpenAutomationSettings()) {
                request.opened = SessionDashboardActivity.openHotspotForShutdown(request.owner);
                if (!request.opened) {
                    lastStatus = "settings_unavailable";
                    disarm();
                    manualNotice(request.app);
                    return;
                }
                request.openedAt = SystemClock.elapsedRealtime();
                request.until = Math.min(request.until, request.openedAt + 15000);
                Log.d("WebAA-Hotspot","HOTSPOT_SETTINGS_OPEN generation=" + request.owner);
            } else if (AaAccessibilityStopController.dashboardRetryDue(SystemClock.elapsedRealtime(),
                    request.dashboardRequestedAt, request.dashboardRequests)) {
                request.dashboardRequestedAt = SystemClock.elapsedRealtime();
                request.dashboardRequests++;
                lastStatus = "waiting_for_dashboard";
                Log.d("WebAA-Hotspot", "HOTSPOT_DASHBOARD_RECOVERY generation=" + request.owner
                        + " attempt=" + request.dashboardRequests);
                AaAccessibilityService.returnToDashboard(request.app);
            } else if (AaAccessibilityStopController.dashboardRecoveryExhausted(SystemClock.elapsedRealtime(),
                    request.dashboardRequestedAt, request.dashboardRequests)) {
                lastStatus = "dashboard_unavailable";
                Log.w("WebAA-Hotspot", "HOTSPOT_DASHBOARD_UNAVAILABLE generation=" + request.owner);
                disarm();
                manualNotice(request.app);
                return;
            }
        }
        if (armed()) {
            polls++;
            AaAccessibilityService.scanHotspotWindow();
        }
        if (current == request) {
            MAIN.postDelayed(HotspotAccessibilityController::watch, request.opened ? 100L : 500L);
        }
    }

    static boolean armed() {
        Request request = current;
        if (!valid(request) || !request.opened || request.waitingSince >= 0 || SystemClock.elapsedRealtime() >= request.until || !AaAccessibilityController.ready(request.app)) {
            return false;
        }
        if (request.enable) {
            return AaAccessibilityService.canInteract(request.app);
        }
        SessionController.Snapshot state = SessionRuntime.controller().snapshot();
        return !state.cleanupRequired && !AaAccessibilityStopController.pendingFor(request.owner)
                && terminal(state) && AaAccessibilityService.canInteract(request.app)
                && SessionDashboardActivity.isHotspotShutdownOpen(request.owner);
    }

    static void handle(AccessibilityNodeInfo root) {
        if (armed()) {
            Request request = current;
            if (root == null) {
                lastStatus = "waiting_for_window";
                return;
            }
            if (root.getPackageName() == null || !SETTINGS_PACKAGE.contentEquals(root.getPackageName())) {
                lastStatus = "waiting_for_settings";
                return;
            }
            HotspotAccessibilityTarget.Selection target = HotspotAccessibilityTarget.select(root);
            if (target == null) {
                lastStatus = "target_not_found_or_ambiguous";
                return;
            }
            if (target.state.isChecked() == request.enable) {
                lastStatus = "confirmed";
                complete(request);
            } else if (!request.clicked && armed() && current == request
                    && AaAccessibilityService.retryDue(SystemClock.elapsedRealtime(),request.lastClickAt,request.clickAttempts)) {
                request.lastClickAt = SystemClock.elapsedRealtime();
                request.clickAttempts++;
                // Latch an accepted click; do not toggle again while the OS is
                // still applying it. A rejected action may be retried.
                request.clicked = HotspotAccessibilityTarget.clickIfStillNeeded(target, request.enable);
                lastStatus = request.clicked ? "clicked_waiting_confirmation" : "click_rejected";
                Log.d("WebAA-Hotspot","HOTSPOT_CLICK generation=" + request.owner
                        + " attempt=" + request.clickAttempts + " accepted=" + request.clicked);
            }
        }
    }

    private static void complete(Request request) {
        if (current != request || !armed()) return;
        Log.i("WebAA-Hotspot", "HOTSPOT_CONFIRMED action=" + (request.enable ? "start" : "stop")
                + " generation=" + request.owner
                + " settingsMs=" + (request.openedAt < 0 ? -1 : SystemClock.elapsedRealtime()-request.openedAt)
                + " clickMs=" + (request.lastClickAt < 0 ? -1 : SystemClock.elapsedRealtime()-request.lastClickAt));
        disarm();
        if (request.enable) request.confirmed.run();
    }

    /** The dashboard owns the result; an early result is not a window or state confirmation. */
    public static void shutdownSettingsReturned(long owner) {
        Request request = current;
        if (request == null || request.enable || request.owner != owner) return;
        request.returned = true;
        Log.d("WebAA-Hotspot", "HOTSPOT_SETTINGS_RESULT generation=" + owner);
    }

    private static void resetDiagnostics(String request) {
        lastRequest = request;
        lastStatus = "waiting_for_window";
        polls = 0;
        settingsEvents = 0;
    }

    static void settingsEvent() {
        settingsEvents++;
    }

    public static String diagnosticSummary() {
        return "Hotspot automation: " + lastRequest + " / " + lastStatus + " / service=" + (AaAccessibilityService.isConnected() ? "connected" : "unavailable") + " / events=" + settingsEvents + " / checks=" + polls;
    }

    static void interrupted() {
        Request request = current;
        if (request != null && !request.enable) {
            lastStatus = "accessibility_interrupted";
            Log.w("WebAA-Hotspot", "HOTSPOT_STOP_UNCONFIRMED generation=" + request.owner
                    + " reason=ACCESSIBILITY_INTERRUPTED");
            manualNotice(request.app);
        }
        disarm();
    }

    public static void cancelEnable() {
        if (current == null || !current.enable) {
            return;
        }
        disarm();
    }

    public static void disarm() {
        Request previous = current;
        current = null;
        MAIN.removeCallbacksAndMessages(null);
        AaAccessibilityService.restoreNormalViews();
        if (previous != null && !previous.enable) {
            if (previous.opened) SessionDashboardActivity.finishHotspotShutdown(previous.owner);
            SessionRuntime.shutdownProgress(previous.app, previous.owner);
        }
    }

    private static void manualNotice(Context context) {
        Toast.makeText(SessionLanguage.context(context), R.string.hotspot_automation_manual, Toast.LENGTH_LONG).show();
    }
}
