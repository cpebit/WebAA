package it.cpeb.teslaa.services;

import android.content.Context;

import java.net.ServerSocket;

import it.cpeb.teslaa.helpers.Log;

public class JavaHTTPServer implements Runnable {


    private final Context context;
    private final String apiHostname;
    private final long sessionOwner;
    private final boolean browserFirst;
    private final Runnable viewportReady;
    private final javax.net.ssl.SSLContext sslContext;
    private final java.util.Map<java.net.Socket, ResponseServer> clients = new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.concurrent.atomic.AtomicBoolean firstTcp = new java.util.concurrent.atomic.AtomicBoolean();
    private final java.util.concurrent.atomic.AtomicBoolean firstHeaders = new java.util.concurrent.atomic.AtomicBoolean();
    private final java.util.concurrent.atomic.AtomicBoolean firstEarlyFailure = new java.util.concurrent.atomic.AtomicBoolean();
    private final java.util.concurrent.atomic.AtomicBoolean firstRequestFailure = new java.util.concurrent.atomic.AtomicBoolean();

    // port to listen connection
    static final int PORT = 8080;
    private static final int MAX_HTTP_CLIENTS = 32;

    private final Thread httpThread;
    private volatile ServerSocket serverConnect;
    private volatile boolean stopping;

    private static final String TAG = "HTTP";


    // Client Connection via Socket Class


    public JavaHTTPServer(Context context, javax.net.ssl.SSLContext sslContext, long sessionOwner,
                          String apiHostname, boolean browserFirst, Runnable viewportReady) {
        this.context = context;
        this.apiHostname = apiHostname;
        this.sslContext = sslContext;
        this.sessionOwner = sessionOwner;
        this.browserFirst = browserFirst;
        this.viewportReady = viewportReady;

        httpThread = new Thread(this, "WebAA-HTTPS-listener");
        httpThread.start();


    }

    @Override
    public void run() {
        // we manage our particular client connection
        try {
            serverConnect = sslContext.getServerSocketFactory().createServerSocket(PORT + 1);

            if (stopping) { serverConnect.close(); return; }
            Log.i("WebAA-Network", "HTTPS_LISTENER_READY generation=" + sessionOwner + " port=" + (PORT + 1));
            while (!stopping && !serverConnect.isClosed()) {
                // Listener failure is terminal for this session, not a client
                // error to retry indefinitely. The outer catch owns cleanup.
                final java.net.Socket client = serverConnect.accept();
                java.net.Socket accepted = client;
                try {
                    if (stopping || clients.size() >= MAX_HTTP_CLIENTS) {
                        client.close();
                        continue;
                    }
                    if (firstTcp.compareAndSet(false, true))
                        Log.i("WebAA-HTTP", "HTTPS_TCP_ACCEPTED generation=" + sessionOwner);
                    client.setSoTimeout(5000);
                    ResponseServer worker = new ResponseServer(client, context, apiHostname, () -> clients.remove(client),
                            sessionOwner, browserFirst, viewportReady, this::reportHeaders, this::reportFailure);
                    clients.put(client, worker);
                    if (stopping) { clients.remove(client); client.close(); break; }
                    worker.start();
                    accepted = null;
                } catch (Exception e) {
                    if (accepted != null) {
                        clients.remove(accepted);
                        try { accepted.close(); } catch (java.io.IOException ignored) { }
                    }
                    if (!stopping) Log.e(TAG, "failed to handle http request", e);
                }

            }
        } catch (Exception e) {
            if (!stopping)
                it.cpeb.teslaa.session.SessionRuntime.failAndStop(context, sessionOwner,
                        it.cpeb.teslaa.session.SessionFailure.HTTP, e);
        }

        if (serverConnect != null) {
            try { serverConnect.close(); }
            catch (java.io.IOException failure) {
                if (!stopping) Log.w(TAG, "HTTP listener close failed", failure);
            }
        }
    }

    public void stop(){
        stopping = true;
        if(serverConnect != null){
            try {
                serverConnect.close();
            } catch (Exception e){
                Log.e(TAG, "failed to stop HTTP",e);
            }
        }
        closeClients();
        httpThread.interrupt();
        // The listener must exit before draining handlers; no new registration after this.
        awaitStopped(httpThread);
        closeClients();
        java.util.List<ResponseServer> workers = new java.util.ArrayList<>(clients.values());
        // Signal every handler before waiting on any one handler.
        for (ResponseServer worker : workers) worker.interrupt();
        for (ResponseServer worker : workers) awaitStopped(worker);
        clients.clear();
    }

    private void closeClients() {
        for (java.net.Socket client : clients.keySet()) {
            try { client.close(); } catch (java.io.IOException ignored) { }
        }
    }

    private void awaitStopped(Thread worker) {
        boolean interrupted = false, warned = false;
        while (worker.isAlive()) {
            try {
                if (warned) worker.join();
                else worker.join(500);
                if (worker.isAlive() && !warned) {
                    warned = true;
                    Log.w(TAG, "HTTPS_STOP_WAIT generation=" + sessionOwner);
                }
            } catch (InterruptedException cancelled) { interrupted = true; }
        }
        if (interrupted) Thread.currentThread().interrupt();
    }

    private void reportHeaders() {
        if (!stopping && firstHeaders.compareAndSet(false, true))
            Log.i("WebAA-HTTP", "HTTPS_REQUEST_HEADERS generation=" + sessionOwner);
    }

    private void reportFailure(boolean headersRead, String type) {
        java.util.concurrent.atomic.AtomicBoolean first = headersRead ? firstRequestFailure : firstEarlyFailure;
        if (!stopping && first.compareAndSet(false, true))
            Log.w("WebAA-HTTP", (headersRead ? "HTTPS_REQUEST_FAILURE" : "HTTPS_EARLY_FAILURE")
                    + " generation=" + sessionOwner + " type=" + type);
    }
}