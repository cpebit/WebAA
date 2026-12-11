package it.cpeb.teslaa.services;

import android.content.Intent;
import android.net.VpnService;
import android.os.ParcelFileDescriptor;
import android.util.Log;
import it.cpeb.teslaa.helpers.OwnedResources;
import it.cpeb.teslaa.session.SessionRuntime;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.channels.DatagramChannel;

/** Session ownership/cleanup around the retained legacy VPN configuration. */
public abstract class OwnedVpnService extends VpnService {
    private static final java.util.Map<Thread, Long> SESSION_WORKERS = new java.util.concurrent.ConcurrentHashMap<>();

    /** Stop has made this generation inactive before the cleanup worker takes the snapshot. */
    public static Thread[] sessionWorkers(long owner) {
        return SESSION_WORKERS.entrySet().stream().filter(entry -> entry.getValue() == owner)
                .map(java.util.Map.Entry::getKey).toArray(Thread[]::new);
    }
    private Thread worker;
    private OwnedResources resources;
    protected volatile long generation = -1;
    private java.util.concurrent.atomic.AtomicInteger workerStartId;

    protected abstract Builder configure(Builder builder) throws Exception;
    protected abstract int tunnelPort();
    protected void established(long owner) {}
    protected boolean expectedRevoke() { return false; }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        long owner = intent == null ? -1 : intent.getLongExtra(SessionRuntime.EXTRA_GENERATION, -1);
        if (!SessionRuntime.active(owner)) {
            // An obsolete intent still receives a new Android startId. Do not
            // let it terminate a newer, active worker.
            if (worker != null && worker.isAlive() && SessionRuntime.active(generation))
                workerStartId.set(startId);
            else stopSelfResult(startId);
            return START_NOT_STICKY;
        }
        if (worker != null && worker.isAlive() && generation == owner) {
            workerStartId.set(startId);
            return START_NOT_STICKY;
        }
        if (worker != null) worker.interrupt();
        close(resources);
        generation = owner;
        OwnedResources lease = new OwnedResources();
        resources = lease;
        java.util.concurrent.atomic.AtomicInteger leaseStartId = new java.util.concurrent.atomic.AtomicInteger(startId);
        workerStartId = leaseStartId;
        worker = new Thread(() -> {
            try {
                // Permit only explicitly network-bound traffic, such as the trusted
                // certificate renewal fetch, to bypass our local VPN. Existing
                // AA/browser traffic continues to use the configured routes.
                if (Thread.currentThread().isInterrupted() || !SessionRuntime.active(owner)) return;
                Builder builder = configure(new Builder().allowBypass());
                if (Thread.currentThread().isInterrupted() || !SessionRuntime.active(owner)) return;
                ParcelFileDescriptor descriptor = builder.establish();
                if (descriptor == null) throw new IOException("VPN consent is unavailable");
                lease.retain(descriptor);
                if (!SessionRuntime.active(owner)) return;
                DatagramChannel tunnel = lease.retain(DatagramChannel.open());
                tunnel.connect(new InetSocketAddress("127.0.0.1", tunnelPort()));
                protect(tunnel.socket());
                if (!SessionRuntime.active(owner)) return;
                it.cpeb.teslaa.helpers.Log.i("WebAA-Network",
                        "VPN_ESTABLISHED generation=" + owner + " stage=" + getClass().getSimpleName());
                established(owner);
                SessionRuntime.controller().awaitInactive(owner);
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
            } catch (Exception failure) {
                if (SessionRuntime.active(owner)) {
                    Log.e("WebAA-VPN", "VPN setup failed", failure);
                    SessionRuntime.failAndStop(this, owner, it.cpeb.teslaa.session.SessionFailure.VPN, failure);
                }
            } finally {
                try {
                    close(lease);
                    stopSelfResult(leaseStartId.get());
                } finally {
                    SESSION_WORKERS.remove(Thread.currentThread());
                }
            }
        }, getClass().getSimpleName() + "-" + owner);
        SESSION_WORKERS.put(worker, owner);
        try { worker.start(); }
        catch (RuntimeException failure) {
            SESSION_WORKERS.remove(worker);
            close(lease);
            SessionRuntime.failAndStop(this, owner, it.cpeb.teslaa.session.SessionFailure.VPN, failure);
        }
        return START_NOT_STICKY;
    }

    @Override public void onRevoke() {
        if (!expectedRevoke()) SessionRuntime.failAndStop(this, generation, it.cpeb.teslaa.session.SessionFailure.VPN_REVOKED, null);
        stopSelf();
        super.onRevoke();
    }

    @Override public void onDestroy() {
        if (worker != null) worker.interrupt();
        close(resources);
        super.onDestroy();
    }

    private static void close(OwnedResources lease) {
        if (lease == null) return;
        try { lease.close(); } catch (Exception failure) { Log.e("WebAA-VPN", "VPN resource cleanup failed", failure); }
    }
}
