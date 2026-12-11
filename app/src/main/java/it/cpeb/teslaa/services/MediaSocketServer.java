package it.cpeb.teslaa.services;

import java.net.InetSocketAddress;
import java.io.IOException;
import java.util.List;
import java.util.function.Consumer;
import org.java_websocket.WebSocket;
import org.java_websocket.drafts.Draft;
import it.cpeb.teslaa.helpers.Log;
import java.util.concurrent.atomic.AtomicBoolean;
import org.java_websocket.server.WebSocketServer;
import it.cpeb.teslaa.TransporterService;
import it.cpeb.teslaa.session.SessionRuntime;

/** Shared lifecycle for the existing video and audio WebSocket listeners. */
public abstract class MediaSocketServer extends WebSocketServer {
    private final Consumer<Exception> startupFailure;
    private final AtomicBoolean listenerFailureReported = new AtomicBoolean();
    private final AtomicBoolean clientFailureReported = new AtomicBoolean();
    protected final long sessionOwner = TransporterService.currentSessionOwner();
    private volatile boolean listening;
    private volatile Thread selectorThread;

    protected MediaSocketServer(InetSocketAddress address, List<Draft> drafts,
                                Consumer<Exception> startupFailure) {
        super(address, 2, drafts);
        this.startupFailure = startupFailure;
    }

    @Override public synchronized void start() {
        if (selectorThread != null) throw new IllegalStateException("Media listener can only start once");
        Thread thread = new Thread(this);
        thread.setDaemon(isDaemon());
        selectorThread = thread;
        thread.start();
    }

    @Override public void run() {
        synchronized (this) {
            if (selectorThread == null) selectorThread = Thread.currentThread();
        }
        try {
            super.run();
        } finally {
            if (listening) reportListenerFailure(new IOException("WSS listener exited"));
        }
    }

    @Override public final void onError(WebSocket conn, Exception ex) {
        if (!SessionRuntime.active(sessionOwner)) return;
        if (conn == null) {
            reportListenerFailure(ex);
        } else if (clientFailureReported.compareAndSet(false, true)) {
            Log.w("WebAA-WSS", "WSS_ERROR generation=" + sessionOwner + " port=" + getPort()
                    + " scope=client type=" + ex.getClass().getSimpleName(), null);
        }
    }

    private void reportListenerFailure(Exception failure) {
        if (!SessionRuntime.active(sessionOwner) || !listenerFailureReported.compareAndSet(false, true)) return;
        Log.e("WebAA-WSS", (listening ? "LISTENER_FAILED" : "LISTENER_START_FAILED") + " generation=" + sessionOwner
                + " port=" + getPort() + " type=" + failure.getClass().getSimpleName());
        startupFailure.accept(failure);
    }

    @Override public void onStart() {
        listening = true;
        if (SessionRuntime.active(sessionOwner))
            Log.i("WebAA-WSS", "LISTENER_READY generation=" + sessionOwner + " port=" + getPort());
    }

    @Override public void stop(int timeout, String closeMessage) throws InterruptedException {
        super.stop(timeout == 0 && Thread.currentThread() == selectorThread ? 1 : timeout, closeMessage);
    }

    /** Transport cleanup joins outside the library monitor, including Stop-before-run. */
    public final Thread selectorWorker() { return selectorThread; }

    /** Query after selector exit, when the library has interrupted its workers. */
    public final Thread[] decoderWorkers() { return decoders.toArray(new Thread[0]); }
}
