package it.cpeb.teslaa.session;

/** Pure, synchronized business rules shared by launcher and transport service. */
public final class SessionController {
    public enum State { IDLE, AA_ACTION_REQUIRED, HOTSPOT_ACTION_REQUIRED, READY, STARTING, RUNNING, STOPPING, ERROR }
    public enum Stage { PREPARING, CONNECTING, HANDSHAKE, CREDENTIALS, HELLO, TLS, AUTHENTICATING, CONNECTED, WAITING_BROWSER }

    public static final class Snapshot {
        public final State state;
        public final long generation;
        public final String error;
        public final String errorType;
        public final boolean restartPending;
        public final boolean cleanupRequired;
        public final Stage stage;
        public final long startedAt, progressAt, errorAt, serverReachedAt;
        public final long browserHttpAt, browserWssAt, firstVideoAt, firstAckAt;
        // Generation-level evidence survives browser disconnects and reconnects.
        public final long sessionFirstVideoAt, sessionFirstAckAt;
        public final int attempts, browserClients;
        public final boolean vpnActive;
        private Snapshot(State state, long generation, String error, boolean restartPending, boolean cleanupRequired,
                Stage stage, long startedAt, long progressAt, long errorAt, int attempts, int browserClients, boolean vpnActive,
                long serverReachedAt, String errorType, long browserHttpAt, long browserWssAt, long firstVideoAt, long firstAckAt,
                long sessionFirstVideoAt, long sessionFirstAckAt) {
            this.state = state;
            this.generation = generation;
            this.error = error;
            this.restartPending = restartPending;
            this.cleanupRequired = cleanupRequired;
            this.stage = stage; this.startedAt = startedAt; this.progressAt = progressAt; this.errorAt = errorAt;
            this.attempts = attempts; this.browserClients = browserClients; this.vpnActive = vpnActive;
            this.serverReachedAt = serverReachedAt; this.errorType = errorType;
            this.browserHttpAt = browserHttpAt; this.browserWssAt = browserWssAt; this.firstVideoAt = firstVideoAt; this.firstAckAt = firstAckAt;
            this.sessionFirstVideoAt = sessionFirstVideoAt; this.sessionFirstAckAt = sessionFirstAckAt;
        }
        public boolean active() { return cleanupRequired || state == State.STARTING || state == State.RUNNING || state == State.STOPPING; }
    }

    private State state = State.IDLE;
    private long generation;
    private String error = "";
    private String errorType = "";
    private boolean restartPending;
    private boolean cleanupRequired;
    private final java.util.function.LongSupplier clock;
    private Stage stage = Stage.PREPARING;
    private long startedAt = -1, progressAt = -1, errorAt = -1;
    private long serverReachedAt = -1;
    private long browserHttpAt = -1, browserWssAt = -1, firstVideoAt = -1, firstAckAt = -1;
    private long sessionFirstVideoAt = -1, sessionFirstAckAt = -1;
    private int attempts, browserClients;
    private boolean vpnActive;
    private boolean browserConfigSent;
    private boolean videoSuspended;
    private long lastBrowserResumeAt = -1;

    public synchronized boolean noteBrowserResume(long owner) {
        if (!isActive(owner)) return false;
        long now = clock.getAsLong();
        if (lastBrowserResumeAt >= 0 && now - lastBrowserResumeAt < 5000) return false;
        lastBrowserResumeAt = now;
        return true;
    }

    public synchronized void browserVideoSuspended(long owner, boolean suspended) {
        if (!isActive(owner) || browserClients <= 0) return;
        videoSuspended = suspended;
        if (suspended) firstVideoAt = firstAckAt = -1;
    }
    public static final int MODERN_PROTOCOL = 79;
    public static final int LOW_LATENCY_PROTOCOL = 91;
    private int browserProtocol;
    private long projectionRevision;
    private Snapshot lastCompleted;

    public SessionController() { this(() -> System.nanoTime() / 1_000_000L); }
    public SessionController(java.util.function.LongSupplier clock) { this.clock = clock; }

    public synchronized Snapshot snapshot() {
        return new Snapshot(state, generation, error, restartPending, cleanupRequired,
            stage, startedAt, progressAt, errorAt, attempts, browserClients, vpnActive, serverReachedAt, errorType, browserHttpAt, browserWssAt, firstVideoAt, firstAckAt,
            sessionFirstVideoAt, sessionFirstAckAt);
    }

    public synchronized Snapshot lastCompleted() { return lastCompleted; }

    public synchronized boolean isActive(long owner) {
        return owner == generation && (state == State.STARTING || state == State.RUNNING);
    }

    /** Wait for the existing generation to leave its active states, without periodic wakeups. */
    public synchronized void awaitInactive(long owner) throws InterruptedException {
        while (isActive(owner)) wait();
    }

    public synchronized void prepare(boolean aaInstalled, boolean serverConfirmationRequired, boolean hotspotReady) {
        if (snapshot().active()) return;
        restartPending = false;
        error = "";
        errorType = "";
        if (!aaInstalled) { state = State.ERROR; error = it.cpeb.teslaa.session.SessionFailure.AA_MISSING.name(); }
        else if (serverConfirmationRequired) state = State.AA_ACTION_REQUIRED;
        else if (!hotspotReady) state = State.HOTSPOT_ACTION_REQUIRED;
        else state = State.READY;
    }

    public synchronized long requestStart() {
        if (state != State.READY || cleanupRequired) return -1;
        state = State.STARTING;
        error = "";
        restartPending = false;
        cleanupRequired = true;
        stage = Stage.PREPARING; attempts = 0; browserClients = 0; vpnActive = false;
        browserConfigSent = false;
        videoSuspended = false;
        lastBrowserResumeAt = -1;
        browserProtocol = 0;
        projectionRevision = 0;
        startedAt = progressAt = clock.getAsLong(); errorAt = -1;
        serverReachedAt = browserHttpAt = browserWssAt = firstVideoAt = firstAckAt = -1;
        sessionFirstVideoAt = sessionFirstAckAt = -1; errorType = "";
        return ++generation;
    }

    public synchronized boolean acceptsStart(long owner) {
        return owner == generation && state == State.STARTING;
    }

    public synchronized boolean waitForBrowser(long owner) {
        if (!acceptsStart(owner) || stage != Stage.CREDENTIALS) return false;
        stage = Stage.WAITING_BROWSER;
        progressAt = clock.getAsLong();
        return true;
    }

    /** Admit exactly one AAP start, and start its timeout only after a viewport arrived. */
    public synchronized boolean beginProjection(long owner) {
        if (!acceptsStart(owner) || stage != Stage.WAITING_BROWSER || browserHttpAt < 0) return false;
        stage = Stage.CONNECTING;
        startedAt = progressAt = clock.getAsLong();
        return true;
    }

    /** HTTP clients may retry without receiving an obsolete or premature socket config. */
    public synchronized boolean awaitProjection(long owner, long timeoutMs) throws InterruptedException {
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (acceptsStart(owner)) {
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) return false;
            java.util.concurrent.TimeUnit.NANOSECONDS.timedWait(this, remaining);
        }
        return owner == generation && state == State.RUNNING;
    }

    public synchronized boolean running(long owner) {
        if (!acceptsStart(owner)) return false;
        state = State.RUNNING;
        stage = Stage.CONNECTED; progressAt = clock.getAsLong();
        if (serverReachedAt < 0) serverReachedAt = progressAt;
        notifyAll();
        return true;
    }

    public synchronized boolean progress(long owner, Stage next) {
        if (!acceptsStart(owner)) return false;
        stage = next; progressAt = clock.getAsLong();
        if (next == Stage.CONNECTING) attempts++;
        if (next == Stage.HANDSHAKE && serverReachedAt < 0) serverReachedAt = progressAt;
        return true;
    }

    public synchronized void vpn(long owner, boolean established) {
        if (owner == generation && (state == State.STARTING || state == State.RUNNING)) vpnActive = established;
    }

    public synchronized void browser(long owner, int clients) {
        if (owner == generation && (state == State.STARTING || state == State.RUNNING)) {
            browserClients = Math.max(0, clients);
            videoSuspended = false;
            firstVideoAt = firstAckAt = -1;
            if (clients > 0) browserWssAt = clock.getAsLong();
        }
    }

    public synchronized boolean admitBrowserProtocol(long owner, boolean modern) {
        return admitBrowserProtocol(owner, modern ? MODERN_PROTOCOL : 0);
    }

    public synchronized boolean admitBrowserProtocol(long owner, int protocol) {
        if (!isActive(owner) || (protocol != 0 && protocol != MODERN_PROTOCOL
                && protocol != LOW_LATENCY_PROTOCOL)) return false;
        if (browserHttpAt < 0) browserProtocol = protocol;
        return browserProtocol == protocol;
    }

    public synchronized int videoAckWindow() {
        return browserProtocol == LOW_LATENCY_PROTOCOL ? 2 : 1;
    }

    public synchronized long projectionRevision() { return projectionRevision; }

    public synchronized boolean canReproject(long owner) {
        return owner == generation && state == State.RUNNING && browserProtocol != 0 && browserClients > 0;
    }

    /** Same network generation and ownership; only the projection changes.
     * Old HTTP responses and websocket upgrades must carry the old revision. */
    public synchronized boolean requestReprojection(long owner) {
        if (!canReproject(owner)) return false;
        projectionRevision++;
        state = State.STARTING;
        stage = Stage.CONNECTING;
        attempts = 0;
        progressAt = clock.getAsLong();
        browserClients = 0;
        browserWssAt = firstVideoAt = firstAckAt = -1;
        browserConfigSent = false;
        notifyAll();
        return true;
    }

    public synchronized boolean acceptsBrowserSocket(long owner, String revision) {
        if (!isActive(owner)) return false;
        if (browserProtocol == 0) return projectionRevision == 0 && revision == null;
        return state == State.RUNNING && Long.toString(projectionRevision).equals(revision);
    }

    public synchronized boolean configReady(long owner, long revision) {
        return owner == generation && state == State.RUNNING && revision == projectionRevision;
    }

    public synchronized void browserHttp(long owner) {
        if (owner == generation && (state == State.STARTING || state == State.RUNNING))
            browserHttpAt = clock.getAsLong();
    }

    public synchronized long browserHttpAgeMs(long owner) {
        return owner == generation && browserHttpAt >= 0
            ? Math.max(0L, clock.getAsLong() - browserHttpAt) : Long.MAX_VALUE;
    }

    /** Only the initial WSS admission is time-bounded, not an established
     * browser's later reconnect or temporary suspension. */
    public synchronized boolean waitingForInitialBrowser(long owner) {
        return owner == generation && state == State.RUNNING && browserWssAt < 0;
    }

    public synchronized boolean markBrowserConfigSent(long owner) {
        if (!isActive(owner) || browserConfigSent) return false;
        browserConfigSent = true;
        return true;
    }

    public synchronized boolean firstVideo(long owner) {
        if (!isActive(owner) || videoSuspended || firstVideoAt >= 0 || browserClients <= 0) return false;
        firstVideoAt = clock.getAsLong();
        if (sessionFirstVideoAt < 0) sessionFirstVideoAt = firstVideoAt;
        return true;
    }

    public synchronized boolean firstAck(long owner) {
        if (!isActive(owner) || videoSuspended || firstAckAt >= 0 || firstVideoAt < 0 || browserClients <= 0) return false;
        firstAckAt = clock.getAsLong();
        if (sessionFirstAckAt < 0) sessionFirstAckAt = firstAckAt;
        return true;
    }

    public synchronized void requestStop() {
        if (cleanupRequired && state == State.ERROR && (SessionFailure.CLEANUP_TIMEOUT.name().equals(error)
                || SessionFailure.CLEANUP_FAILED.name().equals(error))) return;
        restartPending = false;
        error = "";
        if (cleanupRequired || state == State.STARTING || state == State.RUNNING) state = State.STOPPING;
        else if (state != State.STOPPING) { state = State.IDLE; error = ""; }
        notifyAll();
    }

    public synchronized boolean requestRestart() {
        if (state != State.RUNNING && state != State.STARTING) return false;
        restartPending = true;
        state = State.STOPPING;
        notifyAll();
        return true;
    }

    /** Report delayed cleanup without surrendering ownership or allowing another Start. */
    public synchronized boolean cleanupDelayed(long owner) {
        if (owner != generation || !cleanupRequired || state != State.STOPPING) return false;
        state = State.ERROR;
        restartPending = false;
        error = SessionFailure.CLEANUP_TIMEOUT.name();
        errorType = "CleanupTimeout";
        errorAt = clock.getAsLong();
        notifyAll();
        return true;
    }

    /** An unsuccessful teardown must not advertise an idle transport. */
    public synchronized boolean cleanupFailed(long owner, String type) {
        if (owner != generation || !cleanupRequired) return false;
        state = State.ERROR;
        restartPending = false;
        error = SessionFailure.CLEANUP_FAILED.name();
        errorType = type == null ? "" : type;
        errorAt = clock.getAsLong();
        notifyAll();
        return true;
    }

    public synchronized boolean stopped(long owner) {
        if (owner != generation) return false;
        if (cleanupRequired) lastCompleted = snapshot();
        cleanupRequired = false;
        vpnActive = false; browserClients = 0;
        browserHttpAt = browserWssAt = firstVideoAt = firstAckAt = -1;
        sessionFirstVideoAt = sessionFirstAckAt = -1;
        notifyAll();
        // Preserve failed-stage evidence until the user retries, but clear live AAP
        // progress after every normal teardown so IDLE/READY cannot report stale CONNECTED.
        if (state == State.ERROR) {
            if (!SessionFailure.CLEANUP_TIMEOUT.name().equals(error)) return true;
            error = "";
            state = State.STOPPING;
        }
        if (state == State.STOPPING || state == State.STARTING || state == State.RUNNING) {
            state = restartPending ? State.READY : State.IDLE;
            stage = Stage.PREPARING;
            attempts = 0;
            startedAt = progressAt = serverReachedAt = -1;
            errorAt = -1;
            errorType = "";
        }
        return true;
    }

    public synchronized boolean fail(long owner, String message) {
        return fail(owner, message, "");
    }

    public synchronized boolean fail(long owner, String message, String type) {
        if (owner != generation || state != State.STARTING && state != State.RUNNING) return false;
        state = State.ERROR;
        restartPending = false;
        error = message == null || message.isEmpty() ? it.cpeb.teslaa.session.SessionFailure.START_FAILED.name() : message;
        errorAt = clock.getAsLong();
        errorType = type == null ? "" : type;
        notifyAll();
        return true;
    }

    public synchronized void preparationFailed(String message) {
        if (snapshot().active()) return;
        state = State.ERROR;
        restartPending = false;
        error = message;
        errorType = "";
        errorAt = clock.getAsLong();
    }

    public static boolean usesHeadUnitServer(String version) {
        try {
            String[] pieces = version.split("\\.");
            int major = Integer.parseInt(pieces[0].replaceAll("[^0-9]", ""));
            int minor = pieces.length > 1 ? Integer.parseInt(pieces[1].replaceAll("[^0-9]", "")) : 0;
            return major > 17 || major == 17 && minor >= 4;
        } catch (RuntimeException unknownVersion) {
            return true;
        }
    }

    public static boolean confirmationMatches(int boot, String version, int confirmedBoot, String confirmedVersion) {
        return boot >= 0 && boot == confirmedBoot && version != null && !version.isEmpty()
            && !"unknown".equals(version) && version.equals(confirmedVersion);
    }
}
