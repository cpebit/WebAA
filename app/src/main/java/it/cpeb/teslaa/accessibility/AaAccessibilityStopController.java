package it.cpeb.teslaa.accessibility;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.widget.Toast;
import it.cpeb.teslaa.session.SessionController;
import it.cpeb.teslaa.session.SessionLanguage;
import it.cpeb.teslaa.session.SessionRuntime;
import it.cpeb.teslaa.session.SessionDashboardActivity;
import it.cpeb.teslaa.R;

public final class AaAccessibilityStopController {
    private static Context app;
    private static boolean settingsOpened;
    private static long dashboardRequestedAt = -1;
    private static int dashboardRequests;
    private static long until;
    private static long nextOpenAt = -1;
    private static int reopens;
    private static boolean verifyingAcceptedStop;
    private static long waitingSince = -1;
    private static long verificationProbeAt = -1;
    private static boolean verificationMenuAttempted;
    private static long missingWindowSince = -1;
    // Transport shutdown and Android Auto settings have independent time budgets.
    // The existing watchdog must not consume all UI verification time in teardown.
    private static final long MAX_STOP_MS = 30_000L;
    private static final long VERIFY_UI_MS = 15_000L;
    // Give AA's asynchronous menu/server transition time before replacing its window.
    private static final long VERIFY_REOPEN_DELAY_MS = 2_000L;
    private static final long VERIFY_PROBE_DELAY_MS = 750L;
    private static final long DASHBOARD_RETRY_MS = 1_000L;
    private static final int MAX_DASHBOARD_REQUESTS = 3;
    private static final int MAX_VERIFY_REOPENS = 2;
    private static final long MISSING_WINDOW_RECOVERY_MS = 1_500L;
    private static final long MISSING_CONTROL_REOPEN_MS = 4_000L;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static long owner = -1;
    private static final String STATUS_PREFS = "webaa_session_confirmation";
    private static final String STOP_UNCONFIRMED = "aa_stop_unconfirmed"; // legacy migration
    private static final String STOP_STATUS = "aa_stop_status";

    private static android.content.SharedPreferences status(Context context) {
        return context.getApplicationContext().getSharedPreferences(STATUS_PREFS, Context.MODE_PRIVATE);
    }

    private static String stopStatus(Context context) {
        return status(context).getString(STOP_STATUS,
                status(context).getBoolean(STOP_UNCONFIRMED, false) ? "unconfirmed" : "");
    }

    public static boolean isConfirmed(Context context) {
        return "confirmed".equals(stopStatus(context));
    }

    /** Persist a failed verification so an IDLE WebAA screen cannot claim full Stop. */
    public static void markUnconfirmed(Context context, String reason) {
        status(context).edit().remove(STOP_UNCONFIRMED).putString(STOP_STATUS, "unconfirmed").apply();
        it.cpeb.teslaa.helpers.Log.d("WebAA-AA-Stop", "AA_STOP_UNCONFIRMED reason=" + reason);
    }

    public static boolean isUnconfirmed(Context context) {
        return "unconfirmed".equals(stopStatus(context));
    }

    /** A new successful connection supersedes an old Stop warning. */
    public static void clearUnconfirmed(Context context) {
        status(context).edit().remove(STOP_UNCONFIRMED).remove(STOP_STATUS).apply();
    }

    /** Observing Android Auto's actual START control proves the server is off. */
    static void manualStopObserved(Context context) {
        if (!isUnconfirmed(context)) return;
        AaServerOwnership.clear();
        recordConfirmed(context);
        it.cpeb.teslaa.helpers.Log.d("WebAA-AA-Stop", "AA_STOP_CONFIRMED_MANUAL");
    }

    /** Accessibility service interruptions must not silently erase the Stop warning. */
    static void interrupted(Context context) {
        long generation = SessionRuntime.controller().snapshot().generation;
        if (pendingFor(generation)) markUnconfirmed(context, "ACCESSIBILITY_INTERRUPTED");
        disarm();
    }

    private AaAccessibilityStopController() {
    }

    public static void begin(Context context, long generation) {
        if (generation < 0 || !AaServerOwnership.stopAuthorized(generation)) {
            return;
        }
        // Persist the unresolved server state *before* asynchronous UI navigation.
        // A process kill or Accessibility interruption must not present false success.
        markUnconfirmed(context, "AWAITING_UI_STOP_CONFIRMATION");
        if (!AaAccessibilityController.ready(context)) {
            AaServerOwnership.cancelStop(generation);
            unavailable(context);
            return;
        }
        synchronized (AaAccessibilityStopController.class) {
            if (owner == generation) {
                return;
            }
            app = context.getApplicationContext();
            owner = generation;
            until = SystemClock.elapsedRealtime() + MAX_STOP_MS;
            settingsOpened = false;
            dashboardRequestedAt = -1;
            dashboardRequests = 0;
            nextOpenAt = -1;
            reopens = 0;
            verifyingAcceptedStop = false;
            waitingSince = -1;
            verificationProbeAt = -1;
            verificationMenuAttempted = false;
            missingWindowSince = -1;
            MAIN.removeCallbacksAndMessages(null);
            MAIN.post(AaAccessibilityStopController::watch);
        }
    }

    public static void watch() {
        Context context;
        long generation;
        synchronized (AaAccessibilityStopController.class) {
            context = app;
            generation = owner;
        }
        if (context == null || generation < 0) {
            return;
        }
        if (!AaServerOwnership.stopAuthorized(generation)) {
            disarmGeneration(generation);
            return;
        }
        // Inspect stable windows before a missing-control reopen. After an
        // accepted Stop, inspect only the newly reopened window, not the
        // disappearing one; events use the same gate in the service.
        if (actionGeneration() == generation) AaAccessibilityService.scanAaWindow();
        synchronized (AaAccessibilityStopController.class) {
            if (owner != generation || app == null) return;
        }
        SessionController controller = SessionRuntime.controller();
        synchronized (controller) {
            SessionController.Snapshot current = controller.snapshot();
            if (!sameStoppedSession(current, generation)) {
                disarmGeneration(generation);
                return;
            }
            boolean uiReady = !current.cleanupRequired && (current.state == SessionController.State.IDLE
                    || current.state == SessionController.State.ERROR);
            synchronized (AaAccessibilityStopController.class) {
                if (owner != generation || app == null) return;
                if (uiReady && !AaAccessibilityService.canInteract(context)) {
                    if (waitingSince < 0) {
                        waitingSince = SystemClock.elapsedRealtime();
                        it.cpeb.teslaa.helpers.Log.i("WebAA-AA-Stop",
                                "AA_STOP_WAIT_INTERACTIVE generation=" + generation);
                    }
                    // No timer while the display is unavailable. The service's
                    // system broadcast receiver resumes this same request.
                    MAIN.removeCallbacksAndMessages(null);
                    return;
                }
                if (waitingSince >= 0) {
                    long now = SystemClock.elapsedRealtime();
                    until = resumeDeadline(until, waitingSince, now);
                    nextOpenAt = resumeDeadline(nextOpenAt, waitingSince, now);
                    dashboardRequestedAt = resumeDeadline(dashboardRequestedAt, waitingSince, now);
                    verificationProbeAt = resumeDeadline(verificationProbeAt, waitingSince, now);
                    missingWindowSince = resumeDeadline(missingWindowSince, waitingSince, now);
                    waitingSince = -1;
                    it.cpeb.teslaa.helpers.Log.i("WebAA-AA-Stop",
                            "AA_STOP_RESUME_INTERACTIVE generation=" + generation);
                }
            }
            if (SystemClock.elapsedRealtime() >= until) {
                if (disarmGeneration(generation)) {
                    // Never claim the AA server stopped unless its START button was observed.
                    // The app must not leave the user stranded in Android Auto settings.
                    unavailable(context);
                }
                return;
            }
            if (!current.cleanupRequired && (current.state == SessionController.State.IDLE
                    || current.state == SessionController.State.ERROR)) {
                synchronized (AaAccessibilityStopController.class) {
                    long now = SystemClock.elapsedRealtime();
                    boolean firstOpen = !settingsOpened;
                    // A launch request is not proof that the correct window appeared.
                    // Retry both missing controls and post-click verification, in one bounded loop.
                    long recoveryAt = recoverMissingWindowAt(now, missingWindowSince, nextOpenAt);
                    boolean missingWindow = missingWindowSince >= 0
                            && now - missingWindowSince >= MISSING_WINDOW_RECOVERY_MS;
                    boolean verifyAgain = settingsOpened && reopenDue(now, recoveryAt, reopens,
                            missingWindow || verifyingAcceptedStop);
                    if (owner == generation && AaServerOwnership.stopAuthorized(generation)
                            && (firstOpen || verifyAgain)) {
                        if (SessionDashboardActivity.isAaAutomationSettingsOpen(generation, true)) {
                            // Close our previous request first; the next watchdog tick waits for Dashboard resume.
                            it.cpeb.teslaa.helpers.Log.d("WebAA-AA-Stop",
                                "AA_STOP_REOPEN_CLOSE generation=" + generation + " nextAttempt=" + (reopens + 2));
                            SessionDashboardActivity.finishAaAutomationSettings(generation, true);
                        } else if (SessionDashboardActivity.canOpenAutomationSettings()) {
                            if (firstOpen) {
                                settingsOpened = true;
                                until = Math.min(until, now + VERIFY_UI_MS);
                            } else {
                                reopens++;
                                verifyingAcceptedStop = false;
                                verificationProbeAt = -1;
                                missingWindowSince = -1;
                                it.cpeb.teslaa.helpers.Log.d("WebAA-AA-Stop",
                                    "AA_STOP_UI_RECHECK generation=" + generation + " attempt=" + reopens);
                            }
                            nextOpenAt = now + MISSING_CONTROL_REOPEN_MS;
                            boolean launched = SessionDashboardActivity.openAaAutomationSettings(generation, true);
                            if (launched) {
                                dashboardRequestedAt = -1;
                                dashboardRequests = 0;
                            }
                            it.cpeb.teslaa.helpers.Log.d("WebAA-AA-Stop",
                                "AA_STOP_OPEN_SETTINGS generation=" + generation + " attempt=" + (reopens + 1)
                                    + " requested=" + launched + " serviceConnected=" + AaAccessibilityService.isConnected());
                        } else if (dashboardRetryDue(now, dashboardRequestedAt, dashboardRequests)) {
                            dashboardRequestedAt = now;
                            dashboardRequests++;
                            it.cpeb.teslaa.helpers.Log.d("WebAA-AA-Stop",
                                "AA_STOP_DASHBOARD_RECOVERY generation=" + generation + " attempt=" + dashboardRequests);
                            AaAccessibilityService.returnToDashboard(context);
                        } else if (dashboardRecoveryExhausted(now, dashboardRequestedAt, dashboardRequests)) {
                            it.cpeb.teslaa.helpers.Log.w("WebAA-AA-Stop",
                                    "AA_STOP_DASHBOARD_UNAVAILABLE generation=" + generation);
                            if (disarmGeneration(generation)) unavailable(context);
                            return;
                        }
                    }
                }
            }
            MAIN.postDelayed(AaAccessibilityStopController::watch, 200L);
        }
    }

    private static boolean sameStoppedSession(SessionController.Snapshot current, long generation) {
        return current.generation == generation && !current.restartPending && (current.state == SessionController.State.STOPPING || current.state == SessionController.State.IDLE
            || current.state == SessionController.State.ERROR);
    }

    public static synchronized boolean pendingFor(long generation) {
        // Keep Start/hotspot automation blocked until the watchdog actually completes,
        // even if its deadline passed while the main thread was busy.
        return owner == generation && app != null && AaServerOwnership.stopAuthorized(generation);
    }

    /** The paused interval is not an active UI retry; never refill the budget. */
    static long resumeDeadline(long deadline, long pausedAt, long now) {
        return deadline < 0 || pausedAt < 0 ? deadline : deadline + Math.max(0L, now - pausedAt);
    }

    static synchronized void deviceStateChanged() {
        if (owner < 0 || app == null) return;
        MAIN.removeCallbacksAndMessages(null);
        MAIN.post(AaAccessibilityStopController::watch);
    }

    public static synchronized boolean deferredFor(long generation) {
        return waitingSince >= 0 && pendingFor(generation);
    }

    static long actionGeneration() {
        long j;
        SessionController.Snapshot current = SessionRuntime.controller().snapshot();
        synchronized (AaAccessibilityStopController.class) {
            j = (owner >= 0 && app != null && waitingSince < 0 && AaAccessibilityService.canInteract(app) && AaServerOwnership.stopAuthorized(owner) && settingsOpened && SessionDashboardActivity.isAaAutomationSettingsOpen(owner, true)
                && SystemClock.elapsedRealtime() < until && sameStoppedSession(current, owner) && !current.cleanupRequired && (current.state == SessionController.State.IDLE
            || current.state == SessionController.State.ERROR)) ? owner : -1L;
        }
        return j;
    }

    static boolean reopenDue(long now, long nextOpen, int alreadyReopened, boolean needsRecovery) {
        // Reserve one extra reopen for a missing window or actual post-click
        // verification, never increase the existing UI deadline.
        return nextOpen >= 0 && now >= nextOpen
                && alreadyReopened < MAX_VERIFY_REOPENS + (needsRecovery ? 1 : 0);
    }

    static synchronized int openAttempt(long generation) {
        return owner == generation && settingsOpened ? reopens + 1 : 0;
    }

    static long recoverMissingWindowAt(long now, long missingSince, long scheduled) {
        if (missingSince < 0 || now - missingSince < MISSING_WINDOW_RECOVERY_MS) return scheduled;
        return scheduled < 0 ? now : Math.min(scheduled, now);
    }

    static synchronized void windowObserved(long generation, boolean aaVisible) {
        if (owner != generation || verifyingAcceptedStop) return;
        if (aaVisible) {
            missingWindowSince = -1;
            return;
        }
        long now = SystemClock.elapsedRealtime();
        if (missingWindowSince < 0) missingWindowSince = now;
        // Do not mutate the normal reopen schedule: if AA becomes visible
        // before the watchdog acts, conditional recovery must disappear.
    }

    static boolean dashboardRetryDue(long now, long lastRequest, int requests) {
        return requests < MAX_DASHBOARD_REQUESTS
                && (lastRequest < 0 || now - lastRequest >= DASHBOARD_RETRY_MS);
    }

    static boolean dashboardRecoveryExhausted(long now, long lastRequest, int requests) {
        return requests >= MAX_DASHBOARD_REQUESTS && lastRequest >= 0
                && now - lastRequest >= DASHBOARD_RETRY_MS;
    }

    /** A successful click accelerates the same bounded verification loop. */
    static synchronized void stopClicked(long generation) {
        if (owner == generation && settingsOpened && AaServerOwnership.stopAuthorized(generation)
                && !verifyingAcceptedStop) {
            AaServerOwnership.stopClickAccepted(generation);
            verifyingAcceptedStop = true;
            long now = SystemClock.elapsedRealtime();
            verificationMenuAttempted = false;
            verificationProbeAt = now + VERIFY_PROBE_DELAY_MS;
            long verifyAt = now + VERIFY_REOPEN_DELAY_MS;
            nextOpenAt = nextOpenAt < 0 ? verifyAt : Math.min(nextOpenAt, verifyAt);
        }
    }

    static boolean verificationProbeDue(long now, long probeAt) { return probeAt >= 0 && now >= probeAt; }

    static synchronized boolean verificationProbeReady(long generation) {
        return owner == generation && verifyingAcceptedStop
                && verificationProbeDue(SystemClock.elapsedRealtime(), verificationProbeAt);
    }

    static synchronized boolean takeVerificationProbe(long generation) {
        if (!verificationProbeReady(generation)) return false;
        verificationProbeAt = -1;
        return true;
    }

    /** One verification-only menu opening if STOP dismissed the popup. */
    static synchronized boolean takeVerificationMenuAttempt(long generation) {
        if (owner != generation || !verifyingAcceptedStop || verificationMenuAttempted) return false;
        verificationMenuAttempted = true;
        return true;
    }

    static synchronized void verificationMenuOpened(long generation) {
        if (owner == generation && verifyingAcceptedStop && verificationMenuAttempted)
            verificationProbeAt = SystemClock.elapsedRealtime() + 200L;
    }

    /** After accepted STOP, verify START; do not click STOP again in this opening. */
    static synchronized boolean awaitingVerificationReopen(long generation) {
        return owner == generation && verifyingAcceptedStop;
    }

    static void completed(Context context) {
        long generation = actionGeneration();
        if (generation < 0) return;
        AaServerOwnership.stopConfirmed(generation);
        recordConfirmed(context);
        it.cpeb.teslaa.helpers.Log.d("WebAA-AA-Stop", "AA_STOP_CONFIRMED generation=" + owner);
        disarm();
    }

    private static void recordConfirmed(Context context) {
        status(context).edit().remove("aa_confirmed_boot").remove("aa_confirmed_version")
            .remove(STOP_UNCONFIRMED).putString(STOP_STATUS, "confirmed").apply();
    }

    public static synchronized void disarm() {
        long previous = owner;
        Context previousApp = app;
        AaServerOwnership.cancelStop(previous);
        owner = -1L;
        app = null;
        settingsOpened = false;
        dashboardRequestedAt = -1;
        dashboardRequests = 0;
        nextOpenAt = -1;
        reopens = 0;
        verifyingAcceptedStop = false;
        waitingSince = -1;
        verificationProbeAt = -1;
        verificationMenuAttempted = false;
        missingWindowSince = -1;
        MAIN.removeCallbacksAndMessages(null);
        if (previous >= 0) {
            SessionDashboardActivity.finishAaAutomationSettings(previous, true);
            HotspotAccessibilityController.wakeAfterStopProgress(previous);
            if (previousApp != null) SessionRuntime.shutdownProgress(previousApp, previous);
        }
    }

    private static synchronized boolean disarmGeneration(long generation) {
        if (owner != generation) {
            return false;
        }
        disarm();
        return true;
    }

    private static void unavailable(final Context context) {
        markUnconfirmed(context, "UI_STOP_NOT_CONFIRMED");
        MAIN.post(new Runnable() { 
            @Override // java.lang.Runnable
            public final void run() {
                Toast.makeText(SessionLanguage.context(context), R.string.accessibility_stop_unconfirmed, Toast.LENGTH_LONG).show();
            }
        });
    }
}
