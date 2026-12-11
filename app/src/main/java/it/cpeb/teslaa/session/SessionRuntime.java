package it.cpeb.teslaa.session;

import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;
import it.cpeb.teslaa.helpers.Log;
import it.cpeb.teslaa.TransporterService;
import it.cpeb.teslaa.accessibility.*;

/** One generation-checked session owner, shared by dashboard, Bluetooth and transport. */
public final class SessionRuntime {
    public static final String EXTRA_GENERATION = "it.cpeb.webaa.SESSION_GENERATION";
    public static final String EXTRA_LOCAL_SERVER = "it.cpeb.webaa.LOCAL_HEADUNIT_SERVER";
    public static final String EXTRA_AUTO_START = "it.cpeb.webaa.AUTO_START";
    public static final String EXTRA_MANUAL_AA_SETUP = "it.cpeb.webaa.MANUAL_AA_SETUP";
    private static final SessionController controller = new SessionController(android.os.SystemClock::elapsedRealtime);
    private static final Handler main = new Handler(Looper.getMainLooper());
    private static boolean localRoute;
    private static volatile long transportOwner = -1;
    private static final String EXTRA_START_TOKEN = "it.cpeb.webaa.START_TOKEN";
    private static final int START_NOTIFICATION = 10031;
    private static String launchToken;
    private static long launchExpires;
    public static final long LOCAL_CONNECT_TIMEOUT_MS = 30_000L;
    private static final long BROWSER_WAIT_MS = 5 * 60_000L;
    private static Runnable startTimeout;
    private static long startTimeoutOwner = -1;
    private SessionRuntime() {}
    public static SessionController controller() { return controller; }
    public static boolean active(long owner) {
        return controller.isActive(owner);
    }

    public static void startPrepared(Context context, boolean local) {
        SessionController.Snapshot s = controller.snapshot();
        if (s.active() || shutdownPending(s.generation)) return;
        it.cpeb.teslaa.WifiReceiver.prepareForStart(context, () -> admit(context, local));
    }
    public static boolean shutdownPending(long generation) {
        return AaAccessibilityStopController.pendingFor(generation)
                || HotspotAccessibilityController.pendingDisableFor(generation);
    }

    public static boolean deferredShutdown(long generation) {
        SessionController.Snapshot state = controller.snapshot();
        if (state.generation != generation || state.cleanupRequired || state.restartPending
                || (state.state != SessionController.State.IDLE && state.state != SessionController.State.ERROR))
            return false;
        boolean aa = AaAccessibilityStopController.pendingFor(generation);
        boolean hotspot = HotspotAccessibilityController.pendingDisableFor(generation);
        return (aa || hotspot)
                && (!aa || AaAccessibilityStopController.deferredFor(generation))
                && (!hotspot || HotspotAccessibilityController.deferredFor(generation));
    }

    /** Only a fresh explicit Start may supersede paused UI cleanup. */
    public static boolean supersedeDeferredShutdown(long generation) {
        if (!deferredShutdown(generation)) return false;
        // Cancel hotspot first: AA disarm also wakes hotspot progress.
        HotspotAccessibilityController.disarm();
        AaAccessibilityStopController.disarm();
        Log.i("WebAA-Session", "DEFERRED_STOP_SUPERSEDED generation=" + generation);
        return true;
    }

    private static void admit(Context context, boolean local) {
        if (shutdownPending(controller.snapshot().generation)) return;
        long owner = controller.requestStart();
        if (owner < 0) return;
        Log.openFile(context);
        Log.i("WebAA-Session", "START generation=" + owner + " localRequested=" + local);
        localRoute = local;
        AaServerOwnership.newSession(owner);
        AaAccessibilityStopController.disarm();
        HotspotAccessibilityController.disarm();
        Context app = context.getApplicationContext();
        try {
            app.startForegroundService(new Intent(app, TransporterService.class)
                    .putExtra(EXTRA_GENERATION, owner).putExtra(EXTRA_LOCAL_SERVER, local));
            WebaaStopTileService.requestRefresh(app);
            armStartTimeout(app, owner);
        } catch (RuntimeException failure) {
            cancelStartTimeout(owner);
            controller.fail(owner, SessionFailure.START_FAILED.name(), failure.getClass().getSimpleName());
            controller.stopped(owner);
        }
    }

    private static void armStartTimeout(Context context, long owner) {
        cancelStartTimeout(startTimeoutOwner);
        Context app = context.getApplicationContext();
        startTimeoutOwner = owner;
        startTimeout = () -> {
            cancelStartTimeout(owner);
            if (controller.acceptsStart(owner)) failAndStop(app, owner, SessionFailure.AA_TIMEOUT, null);
        };
        main.postDelayed(startTimeout, 45000);
    }

    /** These transitions are called by the transport on its main-thread lifecycle. */
    public static boolean waitForBrowser(Context context, long owner) {
        if (!controller.waitForBrowser(owner)) return false;
        Log.i("WebAA-Session", "BROWSER_WAIT_STARTED generation=" + owner);
        cancelStartTimeout(owner);
        Context app = context.getApplicationContext();
        startTimeoutOwner = owner;
        startTimeout = () -> {
            cancelStartTimeout(owner);
            SessionController.Snapshot state = controller.snapshot();
            if (state.generation == owner && state.state == SessionController.State.STARTING
                    && state.stage == SessionController.Stage.WAITING_BROWSER) {
                Log.i("WebAA-Session", "BROWSER_WAIT_EXPIRED generation=" + owner);
                stop(app, false);
            }
        };
        main.postDelayed(startTimeout, BROWSER_WAIT_MS);
        return true;
    }

    public static boolean beginProjection(Context context, long owner) {
        if (!controller.beginProjection(owner)) return false;
        Log.i("WebAA-Session", "AAP_ADMITTED generation=" + owner);
        armStartTimeout(context, owner);
        return true;
    }

    public static boolean beginReprojection(Context context, long owner) {
        if (!localRoute || !controller.requestReprojection(owner)) return false;
        Log.i("WebAA-Session", "AAP_REPROJECT_START generation=" + owner + " revision=" + controller.projectionRevision());
        armStartTimeout(context, owner);
        return true;
    }

    private static void armInitialWssTimeout(Context context, long owner) {
        cancelStartTimeout(owner);
        if (!localRoute || !controller.waitingForInitialBrowser(owner)) return;
        Context app = context.getApplicationContext();
        startTimeoutOwner = owner;
        startTimeout = () -> {
            cancelStartTimeout(owner);
            if (!controller.waitingForInitialBrowser(owner)) return;
            Log.i("WebAA-Session", "BROWSER_WSS_WAIT_EXPIRED generation=" + owner);
            // Same ownership-aware Stop as the pre-admission timeout. Never
            // claim authority over an AA server WebAA did not start.
            stop(app, false);
        };
        main.postDelayed(startTimeout, BROWSER_WAIT_MS);
    }

    public static void browserConnected(long owner) {
        final long revision = controller.projectionRevision();
        main.post(() -> {
            SessionController.Snapshot s = controller.snapshot();
            if (s.generation == owner && s.state == SessionController.State.RUNNING
                    && revision == controller.projectionRevision()
                    && s.browserWssAt >= 0) cancelStartTimeout(owner);
        });
    }

    private static void cancelStartTimeout(long owner) {
        if (startTimeout != null && startTimeoutOwner == owner) {
            main.removeCallbacks(startTimeout);
            startTimeout = null;
            startTimeoutOwner = -1;
        }
    }

    /** Publish the actually selected route before opening any AAP connection. */
    public static boolean selectTransportRoute(long owner, boolean local) {
        if (!controller.acceptsStart(owner)) return false;
        localRoute = local;
        return true;
    }

    public static boolean registerTransport(long owner) {
        if (!controller.acceptsStart(owner)) return false;
        transportOwner = owner;
        return true;
    }

    public static boolean connected(Context context, long owner) {
        if (!controller.running(owner)) return false;
        Log.i("WebAA-Session", "AA_CONNECTED generation=" + owner);
        AaServerOwnership.connected(owner, localRoute);
        final long revision = controller.projectionRevision();
        main.post(() -> {
            if (revision != controller.projectionRevision()) return;
            cancelStartTimeout(owner);
            if (active(owner)) {
                AaAccessibilityController.disarm();
                armInitialWssTimeout(context, owner);
            }
        });
        AaAccessibilityStopController.clearUnconfirmed(context);
        WebaaStopTileService.requestRefresh(context);
        context.getSharedPreferences("webaa_session_confirmation", Context.MODE_PRIVATE)
                .edit().putLong("aa_verified_at", System.currentTimeMillis()).apply();
        return true;
    }

    public static void failAndStop(Context context, long owner, SessionFailure failure, Throwable error) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post(() -> failAndStop(context, owner, failure, error));
            return;
        }
        SessionController.Snapshot before = controller.snapshot();
        if (!controller.fail(owner, failure.name(), error == null ? "" : error.getClass().getSimpleName())) return;
        cancelStartTimeout(owner);
        Log.e("WebAA-Session", "FAIL generation=" + owner + " code=" + failure + " stage=" + before.stage, error);
        AaAccessibilityController.disarm();
        if (localRoute && AaServerOwnership.authorizeStop(before))
            AaAccessibilityStopController.begin(context, owner);
        finishStop(context, owner, true);
    }

    public static void stopFromUser(Context context) {
        stop(context, true);
    }

    public static void stopFromCarDisconnect(Context context) {
        stop(context, false);
    }

    private static void stop(Context context, boolean user) {
        if (Looper.myLooper() != Looper.getMainLooper()) { main.post(() -> stop(context, user)); return; }
        cancelPendingLaunch(context);
        if (user) it.cpeb.teslaa.WifiReceiver.userStopped();
        it.cpeb.teslaa.WifiReceiver.cancelPendingResolution();
        SessionController.Snapshot s = controller.snapshot();
        if (AaAccessibilityStopController.pendingFor(s.generation)) return;
        cancelStartTimeout(s.generation);
        AaAccessibilityController.disarm();
        HotspotAccessibilityController.cancelEnable();
        // Explicit Stop may shut down a server reached by this WebAA session;
        // failure cleanup still requires proof of ownership.
        boolean stopAa = localRoute && s.active()
                && (user ? AaServerOwnership.authorizeUserStop(s) : AaServerOwnership.authorizeStop(s));
        if (s.active()) Log.i("WebAA-Session", "STOP_REQUEST generation=" + s.generation
                + " stage=" + s.stage + " attempts=" + s.attempts + " serverReached=" + (s.serverReachedAt >= 0)
                + " localRoute=" + localRoute + " accessibilityReady=" + AaAccessibilityController.ready(context)
                + " stopAa=" + stopAa + " HTTP=" + (s.browserHttpAt >= 0) + " WSS=" + (s.browserWssAt >= 0)
                + " VIDEO=" + (s.sessionFirstVideoAt >= 0) + " ACK=" + (s.sessionFirstAckAt >= 0)
                + " LIVE_VIDEO=" + (s.firstVideoAt >= 0) + " LIVE_ACK=" + (s.firstAckAt >= 0)
                + " browserClients=" + s.browserClients);
        controller.requestStop();
        if (stopAa) AaAccessibilityStopController.begin(context, s.generation);
        else if (localRoute && s.active() && s.serverReachedAt >= 0)
            AaAccessibilityStopController.markUnconfirmed(context, "SERVER_LEFT_RUNNING");
        finishStop(context, s.generation, s.active());
    }

    private static void finishStop(Context context, long owner, boolean disableHotspot) {
        if (disableHotspot) HotspotAccessibilityController.beginDisable(context, owner);
        context.stopService(new Intent(context, TransporterService.class));
        if (transportOwner != owner) controller.stopped(owner);
        shutdownProgress(context, owner);
    }

    public static void shutdownProgress(Context context, long owner) {
        it.cpeb.teslaa.WifiReceiver.shutdownProgress(context, owner);
    }

    public static void stopped(Context context, long owner) {
        if (Looper.myLooper() == Looper.getMainLooper()) cancelStartTimeout(owner);
        else main.post(() -> cancelStartTimeout(owner));
        if (transportOwner == owner) transportOwner = -1;
        if (controller.stopped(owner)) {
            Log.i("WebAA-Session", "TRANSPORT_STOPPED generation=" + owner);
            HotspotAccessibilityController.wakeAfterStopProgress(owner);
            shutdownProgress(context, owner);
        }
        WebaaStopTileService.requestRefresh(context);
    }
    /** Only an in-process, user-configured Bluetooth/Tasker request may auto-start the exported launcher. */
    public static boolean consumeAutoStart(Context context, Intent intent) {
        String token = intent.getStringExtra(EXTRA_START_TOKEN);
        intent.removeExtra(EXTRA_START_TOKEN);
        intent.removeExtra(EXTRA_AUTO_START);
        if (token == null || !token.equals(launchToken) || android.os.SystemClock.elapsedRealtime() > launchExpires) return false;
        cancelPendingLaunch(context);
        return true;
    }

    public static boolean hasPendingLaunch() {
        return launchToken != null && android.os.SystemClock.elapsedRealtime() <= launchExpires;
    }

    public static void cancelPendingLaunch(Context context) {
        launchToken = null;
        android.app.NotificationManager manager = context.getSystemService(android.app.NotificationManager.class);
        if (manager != null) manager.cancel(START_NOTIFICATION);
    }

    public static void openLauncher(Context context, boolean autoStart) {
        if (Looper.myLooper() != Looper.getMainLooper()) { main.post(() -> openLauncher(context, autoStart)); return; }
        Context app = context.getApplicationContext();
        Intent intent = new Intent(app, SessionDashboardActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        if (!autoStart) intent.addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
        String token = null;
        if (autoStart) {
            SessionController.Snapshot current = controller.snapshot();
            if (current.active() || shutdownPending(current.generation)) return;
            launchToken = java.util.UUID.randomUUID().toString();
            launchExpires = android.os.SystemClock.elapsedRealtime() + 120000;
            token = launchToken;
            intent.putExtra(EXTRA_AUTO_START, true).putExtra(EXTRA_START_TOKEN, token);
        }
        try { context.startActivity(intent); }
        catch (RuntimeException unavailable) { Log.w("WebAA-Session", "Background launch restricted", unavailable); }
        if (token != null) {
            final String expected = token;
            main.postDelayed(() -> {
                if (!expected.equals(launchToken) || controller.snapshot().active()) return;
                if (android.os.Build.VERSION.SDK_INT >= 33 && app.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
                        != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                    controller.preparationFailed(SessionFailure.BACKGROUND_BLOCKED.name());
                    return;
                }
                android.app.NotificationManager manager = app.getSystemService(android.app.NotificationManager.class);
                if (manager == null) return;
                manager.createNotificationChannel(new android.app.NotificationChannel("webaa_start", "WebAA", android.app.NotificationManager.IMPORTANCE_DEFAULT));
                android.app.PendingIntent action = android.app.PendingIntent.getActivity(app, START_NOTIFICATION, intent,
                        android.app.PendingIntent.FLAG_IMMUTABLE | android.app.PendingIntent.FLAG_UPDATE_CURRENT);
                manager.notify(START_NOTIFICATION, new androidx.core.app.NotificationCompat.Builder(app, "webaa_start")
                        .setSmallIcon(it.cpeb.teslaa.R.drawable.ic_launcher_foreground)
                        .setContentTitle("WebAA")
                        .setContentText(app.getString(it.cpeb.teslaa.R.string.error_background_blocked))
                        .setAutoCancel(true).setContentIntent(action).build());
            }, 2000);
        }
    }
}
