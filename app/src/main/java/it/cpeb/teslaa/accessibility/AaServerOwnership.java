package it.cpeb.teslaa.accessibility;

import it.cpeb.teslaa.session.SessionController;
import it.cpeb.teslaa.session.SessionRuntime;

public final class AaServerOwnership {
    private static long ownedGeneration = -1;
    private static long reconnectCandidate = -1;
    private static boolean preserveForRestart;
    private static boolean startAccepted;
    private static long pendingStart = -1;
    private static long stopPermit = -1;

    private AaServerOwnership() {
    }

    static boolean beginStartAction(long generation) {
        SessionController controller = SessionRuntime.controller();
        synchronized (controller) {
            SessionController.Snapshot state = controller.snapshot();
            if (state.generation == generation && state.state == SessionController.State.STARTING && state.serverReachedAt < 0 && AaAccessibilityController.actionGeneration() == generation) {
                trackStart(generation);
                return true;
            }
            return false;
        }
    }

    // Called only after beginStartAction verifies the active, owned AA START control path.
    static synchronized void trackStart(long generation) {
        ownedGeneration = -1;
        reconnectCandidate = -1;
        preserveForRestart = false;
        pendingStart = generation;
        startAccepted = false;
    }

    static boolean finishStartAction(long generation, boolean accepted) {
        SessionController controller = SessionRuntime.controller();
        synchronized (controller) {
            SessionController.Snapshot state = controller.snapshot();
            synchronized (AaServerOwnership.class) {
                if (pendingStart != generation) {
                    return false;
                }
                if (accepted && state.generation == generation && (state.state == SessionController.State.STARTING || state.state == SessionController.State.RUNNING)) {
                    startAccepted = true;
                    promoteIfReached(state);
                    return true;
                }
                pendingStart = -1L;
                startAccepted = false;
                return false;
            }
        }
    }

    public static synchronized void connected(long generation, boolean local) {
        if (!local) {
            if (reconnectCandidate == generation) reconnectCandidate = -1;
            if (ownedGeneration == generation) ownedGeneration = -1;
            if (pendingStart == generation) { pendingStart = -1; startAccepted = false; }
            return;
        }
        if ((pendingStart == generation && startAccepted) || reconnectCandidate == generation) {
            if (reconnectCandidate == generation)
                it.cpeb.teslaa.helpers.Log.i("WebAA-AA", "AA_OWNERSHIP_CONTINUED generation=" + generation);
            ownedGeneration = generation;
            reconnectCandidate = -1;
            pendingStart = -1L;
            startAccepted = false;
        }
    }

    public static synchronized boolean authorizeStop(SessionController.Snapshot before) {
        if (before.generation < 0) return false;
        if (stopPermit == before.generation) {
            return true;
        }
        promoteIfReached(before);
        // A click accepted by Android Auto may start its server before the AAP socket
        // connects. Preserve that claim through an immediate user Stop; the UI stop
        // controller still verifies that the actual STOP control is present.
        boolean acceptedStart = pendingStart == before.generation && startAccepted;
        if (pendingStart == before.generation) {
            pendingStart = -1L;
            startAccepted = false;
        }
        if (ownedGeneration != before.generation && !acceptedStart) {
            return false;
        }
        // Retain proven ownership until the UI actually accepts STOP or observes START.
        // A dashboard launch failure before a click is not proof of a server shutdown.
        preserveForRestart = false;
        stopPermit = before.generation;
        return true;
    }

    /**
     * Explicit user Stop owns the active WebAA *connection*, even when Android
     * Auto's head-unit server was already enabled before WebAA connected.
     * Background/automatic cleanup remains restricted to a server WebAA started.
     */
    public static synchronized boolean authorizeUserStop(SessionController.Snapshot before) {
        if (authorizeStop(before)) return true;
        if ((before.state != SessionController.State.RUNNING
                && before.state != SessionController.State.STARTING)
                || before.serverReachedAt < 0) return false;
        // The current AAP connection was negotiated by WebAA and user pressed Stop.
        // Only this generation may attempt the existing UI-verified AA shutdown.
        stopPermit = before.generation;
        return true;
    }

    public static synchronized boolean stopAuthorized(long generation) {
        return generation >= 0 && stopPermit == generation;
    }

    public static synchronized void cancelStop(long generation) {
        if (generation >= 0 && stopPermit == generation) {
            stopPermit = -1L;
            // Only a previously proven WebAA-started server, and only when no STOP
            // click was accepted, can be considered for the next local connection.
            preserveForRestart = ownedGeneration == generation;
        }
    }

    static synchronized void stopClickAccepted(long generation) {
        if (generation >= 0 && stopPermit == generation) {
            ownedGeneration = -1;
            reconnectCandidate = -1;
            preserveForRestart = false;
        }
    }

    static synchronized void stopConfirmed(long generation) {
        if (stopPermit == generation) stopClickAccepted(generation);
    }

    public static synchronized void prepareRestart(SessionController.Snapshot before) {
        promoteIfReached(before);
        pendingStart = -1L;
        startAccepted = false;
        preserveForRestart = ownedGeneration == before.generation;
    }

    public static synchronized void newSession(long generation) {
        reconnectCandidate = preserveForRestart && ownedGeneration >= 0
                && ownedGeneration + 1 == generation ? generation : -1;
        ownedGeneration = -1;
        preserveForRestart = false;
        pendingStart = -1L;
        startAccepted = false;
        stopPermit = -1L;
    }

    public static synchronized void clear() {
        stopPermit = -1L;
        pendingStart = -1L;
        preserveForRestart = false;
        ownedGeneration = -1;
        reconnectCandidate = -1;
        startAccepted = false;
    }

    private static void promoteIfReached(SessionController.Snapshot state) {
        if (pendingStart == state.generation && startAccepted && state.serverReachedAt >= 0) {
            ownedGeneration = state.generation;
            pendingStart = -1L;
            startAccepted = false;
        }
    }
}
