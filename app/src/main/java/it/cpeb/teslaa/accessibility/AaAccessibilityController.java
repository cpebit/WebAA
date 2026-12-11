package it.cpeb.teslaa.accessibility;

import android.accessibilityservice.AccessibilityServiceInfo;
import android.content.Context;
import android.content.pm.ServiceInfo;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.accessibility.AccessibilityManager;
import it.cpeb.teslaa.session.SessionController;
import it.cpeb.teslaa.session.SessionRuntime;
import it.cpeb.teslaa.session.SessionDashboardActivity;

public final class AaAccessibilityController {
    static final String AA_PACKAGE = "com.google.android.projection.gearhead";
    static final String AA_SETTINGS = "com.google.android.projection.gearhead.companion.settings.DefaultSettingsActivity";
    // Use the existing local socket budget, leaving 3s for the final connect.
    private static final long ARM_WINDOW_MS = SessionRuntime.LOCAL_CONNECT_TIMEOUT_MS - 3_000L;
    private static final String CONSENT = "consent_version";
    private static final int CONSENT_VERSION = 3;
    private static final int FAILED_AAP_ATTEMPTS_BEFORE_SETTINGS = 2;
    private static final int MAX_SETTINGS_OPENS = 3;
    private static final long SETTINGS_RETRY_MS = 4_000L;
    private static final String PREFS = "webaa_accessibility";
    private static Context app;
    private static boolean settingsOpened;
    private static int dashboardRequests, openAttempts;
    private static long dashboardRequestedAt = -1, nextOpenAt = -1;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static long armedGeneration = -1;
    private static long armedUntil = -1;

    private AaAccessibilityController() {
    }

    public static boolean hasConsent(Context context) {
        return context.getSharedPreferences(PREFS, 0).getInt(CONSENT, 0) == CONSENT_VERSION;
    }

    public static void recordConsent(Context context) {
        context.getSharedPreferences(PREFS, 0).edit().putInt(CONSENT, CONSENT_VERSION)
                .remove("manual_start_selected").apply();
    }

    public static void selectManualStart(Context context) {
        context.getSharedPreferences(PREFS, 0).edit().putBoolean("manual_start_selected", true).apply();
    }

    public static boolean shouldOfferSetup(Context context) {
        return !ready(context) && !context.getSharedPreferences(PREFS, 0)
                .getBoolean("manual_start_selected", false);
    }

    public static boolean isServiceEnabled(Context context) {
        AccessibilityManager manager = (AccessibilityManager) context.getSystemService(AccessibilityManager.class);
        if (manager == null || !manager.isEnabled()) {
            return false;
        }
        String ownPackage = context.getPackageName();
        String ownName = AaAccessibilityService.class.getName();
        for (AccessibilityServiceInfo info : manager.getEnabledAccessibilityServiceList(-1)) {
            if (info.getResolveInfo() != null && info.getResolveInfo().serviceInfo != null) {
                ServiceInfo service = info.getResolveInfo().serviceInfo;
                if (ownPackage.equals(service.packageName) && ownName.equals(service.name)) {
                    return true;
                }
            }
        }
        return false;
    }

    public static boolean ready(Context context) {
        return hasConsent(context) && isServiceEnabled(context);
    }

    public static void begin(Context context, long generation) {
        if (generation < 0 || !ready(context)) {
            return;
        }
        SessionController controller = SessionRuntime.controller();
        synchronized (controller) {
            SessionController.Snapshot state = controller.snapshot();
            if (state.generation == generation && state.state == SessionController.State.STARTING && state.serverReachedAt < 0) {
                synchronized (AaAccessibilityController.class) {
                    if (armedGeneration != generation || SystemClock.elapsedRealtime() >= armedUntil) {
                        app = context.getApplicationContext();
                        armedGeneration = generation;
                        armedUntil = SystemClock.elapsedRealtime() + ARM_WINDOW_MS;
                        settingsOpened = false;
                        dashboardRequests = openAttempts = 0;
                        dashboardRequestedAt = nextOpenAt = -1;
                        MAIN.removeCallbacksAndMessages(null);
                        MAIN.post(AaAccessibilityController::watchSession);
                    }
                }
            }
        }
    }

    public static void watchSession() {
        // Inspect the current owned menu before deciding that it needs reopening.
        AaAccessibilityService.scanAaWindow();
        watchSessionState();
    }

    private static void watchSessionState() {
        synchronized (SessionRuntime.controller()) {
            synchronized (AaAccessibilityController.class) {
                Context context = app;
                long generation = armedGeneration;
                if (context != null && generation >= 0 && SystemClock.elapsedRealtime() < armedUntil) {
                    SessionController.Snapshot current = SessionRuntime.controller().snapshot();
                    if (current.generation != generation || (current.state != SessionController.State.STARTING && current.state != SessionController.State.RUNNING)) {
                        disarmGeneration(generation);
                        return;
                    }
                    if (current.state == SessionController.State.RUNNING || current.serverReachedAt >= 0) {
                        disarmGeneration(generation);
                        return;
                    }
                    if (needsAaSettings(current, generation)) {
                        openAaSettings(context, generation);
                    }
                    if (isArmed(generation)) {
                        MAIN.postDelayed(AaAccessibilityController::watchSession, 100L);
                        return;
                    }
                    return;
                }
                disarmLocked();
            }
        }
    }

    private static boolean needsAaSettings(SessionController.Snapshot current, long generation) {
        return current.generation == generation && current.state == SessionController.State.STARTING && current.stage == SessionController.Stage.CONNECTING && current.attempts > FAILED_AAP_ATTEMPTS_BEFORE_SETTINGS && current.serverReachedAt < 0;
    }

    private static void openAaSettings(Context context, long generation) {
        SessionController controller = SessionRuntime.controller();
        synchronized (controller) {
            if (needsAaSettings(controller.snapshot(), generation)) {
                synchronized (AaAccessibilityController.class) {
                    long now = SystemClock.elapsedRealtime();
                    if (generation != armedGeneration || now >= armedUntil
                            || !AaAccessibilityService.canInteract(context)
                            || openAttempts >= MAX_SETTINGS_OPENS
                            || (nextOpenAt >= 0 && now < nextOpenAt)) return;
                    // A logical request may still be marked open after a foreign
                    // single-task Activity returned. Close only our owned request.
                    if (settingsOpened && SessionDashboardActivity.isAaAutomationSettingsOpen(generation, false)) {
                        SessionDashboardActivity.finishAaAutomationSettings(generation, false);
                        return;
                    }
                    if (!SessionDashboardActivity.canOpenAutomationSettings()) {
                        if (AaAccessibilityStopController.dashboardRetryDue(now, dashboardRequestedAt, dashboardRequests)) {
                            dashboardRequestedAt = now;
                            dashboardRequests++;
                            AaAccessibilityService.returnToDashboard(context);
                        }
                        return;
                    }
                    openAttempts++;
                    nextOpenAt = now + SETTINGS_RETRY_MS;
                    settingsOpened = SessionDashboardActivity.openAaAutomationSettings(generation, false);
                    if (settingsOpened) {
                        dashboardRequestedAt = -1;
                        dashboardRequests = 0;
                    }
                    it.cpeb.teslaa.helpers.Log.d("WebAA-AA", "AA_START_OPEN_SETTINGS generation=" + generation
                            + " attempt=" + openAttempts + " requested=" + settingsOpened
                            + " remainingMs=" + Math.max(0, armedUntil - now));
                }
            }
        }
    }

    static boolean isArmed() {
        return generation() >= 0;
    }

    static boolean isArmed(long expected) {
        return expected >= 0 && generation() == expected;
    }

    static long generation() {
        long j;
        SessionController.Snapshot current = SessionRuntime.controller().snapshot();
        synchronized (AaAccessibilityController.class) {
            j = (armedGeneration < 0 || SystemClock.elapsedRealtime() >= armedUntil || current.generation != armedGeneration || current.state != SessionController.State.STARTING || current.serverReachedAt >= 0) ? -1L : armedGeneration;
        }
        return j;
    }

    static long actionGeneration() {
        long j;
        long current = generation();
        synchronized (AaAccessibilityController.class) {
            j = (app != null && AaAccessibilityService.canInteract(app)
                    && settingsOpened && current == armedGeneration
                    && SessionDashboardActivity.isAaAutomationSettingsOpen(current, false)) ? current : -1L;
        }
        return j;
    }

    /** One bounded menu retry budget per owned settings opening, not per scan. */
    static synchronized int openAttempt(long generation) {
        return generation == armedGeneration && settingsOpened ? openAttempts : 0;
    }

    static boolean completed(long generation) {
        SessionController controller = SessionRuntime.controller();
        synchronized (controller) {
            SessionController.Snapshot state = controller.snapshot();
            if (state.generation == generation && (state.state == SessionController.State.STARTING || state.state == SessionController.State.RUNNING)) {
                synchronized (AaAccessibilityController.class) {
                    if (armedGeneration == generation) {
                        disarmLocked();
                        MAIN.removeCallbacksAndMessages(null);
                    }
                }
                return true;
            }
            return false;
        }
    }

    public static synchronized void disarm() {
        disarmLocked();
        MAIN.removeCallbacksAndMessages(null);
    }

    private static synchronized void disarmGeneration(long generation) {
        if (armedGeneration != generation) {
            return;
        }
        disarmLocked();
        MAIN.removeCallbacksAndMessages(null);
    }

    private static void disarmLocked() {
        long previous = armedGeneration;
        armedGeneration = -1L;
        armedUntil = -1L;
        settingsOpened = false;
        dashboardRequests = openAttempts = 0;
        dashboardRequestedAt = nextOpenAt = -1;
        app = null;
        if (previous >= 0) SessionDashboardActivity.finishAaAutomationSettings(previous, false);
    }
}
