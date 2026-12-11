package it.cpeb.teslaa;

import static android.content.Intent.FLAG_ACTIVITY_NEW_TASK;
import static androidx.core.app.NotificationCompat.EXTRA_NOTIFICATION_ID;
import static it.cpeb.teslaa.WifiReceiver.ACTION_EXIT;
import static it.cpeb.teslaa.helpers.Constants.CONTROLCHANNEL;
import static it.cpeb.teslaa.helpers.Constants.FLAG_ALL;
import static it.cpeb.teslaa.helpers.Constants.SENORCHANNEL;
import static it.cpeb.teslaa.helpers.Constants.startNight;
import static it.cpeb.teslaa.tethering.MyTether.startTether;

import android.annotation.SuppressLint;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.VpnService;
import android.net.wifi.WifiInfo;
import android.os.Binder;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import android.os.ParcelFileDescriptor;
import it.cpeb.teslaa.helpers.Log;
import static it.cpeb.teslaa.helpers.Constants.VIDEOCHANNEL;
import android.widget.Toast;

import androidx.annotation.Nullable;
import androidx.core.app.NotificationCompat;
import androidx.preference.PreferenceManager;

import com.topjohnwu.superuser.ipc.RootService;

import org.bouncycastle.jce.provider.BouncyCastleProvider;
import org.greenrobot.eventbus.EventBus;
import org.greenrobot.eventbus.Subscribe;
import org.greenrobot.eventbus.ThreadMode;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.security.Security;
import java.util.Random;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;

import javax.net.ssl.SSLEngine;

import it.cpeb.teslaa.activities.MicActivity;
import it.cpeb.teslaa.helpers.AAMessage;
import it.cpeb.teslaa.helpers.MessageProcessor;
import it.cpeb.teslaa.helpers.Messages;
import it.cpeb.teslaa.helpers.SettingConsts;
import it.cpeb.teslaa.helpers.messageprocessors.MediaMessage;
import it.cpeb.teslaa.helpers.eventbuscom.Exit;
import it.cpeb.teslaa.helpers.streams.InOutStream;
import it.cpeb.teslaa.proto.ByeByeReason;
import it.cpeb.teslaa.proto.ByeByeRequest;
import it.cpeb.teslaa.proto.ControlMessageType;
import it.cpeb.teslaa.proto.NightModeData;
import it.cpeb.teslaa.proto.PingRequest;
import it.cpeb.teslaa.proto.SensorBatch;
import it.cpeb.teslaa.proto.SensorMessageId;
import it.cpeb.teslaa.services.AudioSocket;
import it.cpeb.teslaa.services.JavaHTTPServer;
import it.cpeb.teslaa.services.MyVpnService;
import it.cpeb.teslaa.services.PushServer;
import it.cpeb.teslaa.services.RootConnectivityConnector;
import it.cpeb.teslaa.services.RootConnectivityService;
import it.cpeb.teslaa.sslhelpers.CertManager;
import it.cpeb.teslaa.sslhelpers.NioSSL;
import it.cpeb.teslaa.sslhelpers.sslEngineBuilder;


public class TransporterService extends Service {

    static {
        Security.removeProvider(BouncyCastleProvider.PROVIDER_NAME);
        // Confirm that positioning this provider at the end works for your needs!
        Security.addProvider(new BouncyCastleProvider());
    }


    public ParcelFileDescriptor mInterface;
    public static volatile boolean isRunning = false;
    public static volatile boolean isConnected = false;
    private static volatile boolean cleanupInProgress;
    private volatile boolean stopping, transportFailed;
    private boolean startRequested, ownsSession, localHeadunit;
    private final Handler lifecycleHandler = new Handler(Looper.getMainLooper());
    private volatile Thread connectThread;
    private volatile Thread certificateThread;
    private volatile Thread reprojectionThread;
    private volatile boolean projectionClosing;
    private static final String ACTION_REPROJECT = "it.cpeb.teslaa.REPROJECT";
    private long sessionOwner = -1;
    private long cpuStartedAt, elapsedStartedAt;
    private ConnectivityManager.NetworkCallback networkObserver, internetObserver;
    private String lastNetworkSummary, lastNetworkLinkSummary;
    // All updates run on the existing lifecycle handler. Do not count VPN
    // validation as a physical internet connection or as a tether upstream.
    private void observePhysicalInternet(ConnectivityManager manager) {
        if (internetObserver != null) return;
        ConnectivityManager.NetworkCallback observer = new ConnectivityManager.NetworkCallback() {
            private final java.util.Set<Network> validated = new java.util.HashSet<>();
            private Boolean available;
            private void report() {
                boolean present = !validated.isEmpty();
                if (available == null || available != present) {
                    available = present;
                    Log.i("WebAA-Network","PHONE_NONVPN_INTERNET generation=" + sessionOwner + " validatedAvailable=" + present);
                }
            }
            @Override public void onCapabilitiesChanged(Network network, android.net.NetworkCapabilities caps) {
                if (stopping || internetObserver != this) return;
                if (caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                        && caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_VPN)) {
                    validated.add(network);
                } else validated.remove(network);
                report();
            }
            @Override public void onLost(Network network) {
                if (stopping || internetObserver != this) return;
                validated.remove(network);
                report();
            }
        };
        try {
            internetObserver = observer;
            android.net.NetworkRequest request = new android.net.NetworkRequest.Builder()
                    .addCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .addCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_VPN).build();
            manager.registerNetworkCallback(request,observer,lifecycleHandler);
            // If no matching networks are available there is no callback.
            // Log registration, not a guessed initial offline state.
            Log.i("WebAA-Network","PHONE_NONVPN_OBSERVATION generation=" + sessionOwner + " active=true");
        } catch (RuntimeException unavailable) {
            internetObserver = null;
            Log.w("WebAA-Network","Non-VPN internet observation unavailable");
        }
    }
    private android.net.TetheringManager.TetheringEventCallback tetherObserver;

    // Tether interface availability is a public SDK 36 signal. The upstream
    // callback is not in the public SDK; do not call hidden APIs or infer
    // Tesla's association from the state of this interface.
    @androidx.annotation.RequiresApi(36)
    private void observeTethering() {
        android.net.TetheringManager manager = getSystemService(android.net.TetheringManager.class);
        if (manager == null || tetherObserver != null) return;
        android.net.TetheringManager.TetheringEventCallback observer =
                new android.net.TetheringManager.TetheringEventCallback() {
            private Boolean wifiTethered;
            @Override public void onTetheredInterfacesChanged(java.util.Set<android.net.TetheringInterface> interfaces) {
                if (stopping || tetherObserver != this) return;
                boolean wifi = interfaces.stream().anyMatch(iface -> iface != null
                        && iface.getType() == android.net.TetheringManager.TETHERING_WIFI);
                if (wifiTethered == null || wifiTethered != wifi) {
                    wifiTethered = wifi;
                    Log.i("WebAA-Network", "TETHER_WIFI generation=" + sessionOwner + " active=" + wifi);
                }
            }
        };
        try {
            tetherObserver = observer;
            manager.registerTetheringEventCallback(command -> lifecycleHandler.post(command), observer);
        } catch (RuntimeException unavailable) {
            tetherObserver = null;
            Log.w("WebAA-Network","Tethering observation unavailable");
        }
    }

    @androidx.annotation.RequiresApi(36)
    private void stopTetherObservation() {
        android.net.TetheringManager.TetheringEventCallback observer = tetherObserver;
        tetherObserver = null;
        if (observer == null) return;
        try {
            android.net.TetheringManager manager = getSystemService(android.net.TetheringManager.class);
            if (manager != null) manager.unregisterTetheringEventCallback(observer);
        } catch (RuntimeException ignored) { /* already unregistered */ }
    }

    // Observe the phone's default network, not the car's DNS. No probes,
    // private addresses, SSIDs, persistent polling or new permission.
    private void observeNetwork() {
        ConnectivityManager manager = getSystemService(ConnectivityManager.class);
        if (manager == null || networkObserver != null) return;
        observePhysicalInternet(manager);
        ConnectivityManager.NetworkCallback observer = new ConnectivityManager.NetworkCallback() {
            @Override public void onCapabilitiesChanged(Network network, android.net.NetworkCapabilities caps) {
                if (stopping || networkObserver != this) return;
                String summary = "cellular=" + caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR)
                        + " wifi=" + caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI)
                        + " vpn=" + caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)
                        + " internet=" + caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
                        + " validated=" + caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED);
                if (!summary.equals(lastNetworkSummary)) {
                    lastNetworkSummary = summary;
                    Log.i("WebAA-Network","PHONE_DEFAULT_NETWORK generation=" + sessionOwner + " " + summary);
                }
            }
            @Override public void onLinkPropertiesChanged(Network network, android.net.LinkProperties link) {
                if (stopping || networkObserver != this) return;
                String summary = "dnsServers=" + link.getDnsServers().size()
                        + " privateDns=" + (android.os.Build.VERSION.SDK_INT >= 28 && link.isPrivateDnsActive());
                if (!summary.equals(lastNetworkLinkSummary)) {
                    lastNetworkLinkSummary = summary;
                    Log.i("WebAA-Network","PHONE_DEFAULT_LINK generation=" + sessionOwner + " " + summary);
                }
            }
            @Override public void onLost(Network network) {
                if (stopping || networkObserver != this) return;
                lastNetworkSummary = lastNetworkLinkSummary = null;
                Log.i("WebAA-Network","PHONE_DEFAULT_NETWORK_LOST generation=" + sessionOwner);
            }
        };
        try {
            networkObserver = observer;
            manager.registerDefaultNetworkCallback(observer,lifecycleHandler);
        } catch (RuntimeException unavailable) {
            networkObserver = null;
            Log.w("WebAA-Network","Default-network observation unavailable");
        }
    }

    private void stopNetworkObservation() {
        ConnectivityManager.NetworkCallback defaultNetwork = networkObserver, physicalNetwork = internetObserver;
        networkObserver = internetObserver = null;
        ConnectivityManager manager = getSystemService(ConnectivityManager.class);
        if (manager == null) return;
        for (ConnectivityManager.NetworkCallback observer : new ConnectivityManager.NetworkCallback[]{defaultNetwork,physicalNetwork}) {
            if (observer == null) continue;
            try { manager.unregisterNetworkCallback(observer); }
            catch (RuntimeException ignored) { /* already unregistered */ }
        }
    }
    private final it.cpeb.teslaa.session.SessionController session = it.cpeb.teslaa.session.SessionRuntime.controller();
    public static long currentSessionOwner() { return it.cpeb.teslaa.session.SessionRuntime.controller().snapshot().generation; }
    private static final int MAX_PENDING_AAP_MESSAGES = 512;
    private volatile long maxAapQueueWaitMs;
    private volatile int maxAapQueueDepth;
    private long coalescedBrowserMoves;
    private PendingMove tailMove;

    // Only a not-yet-started, adjacent browser MOVE may be replaced. An ACK,
    // DOWN, UP or any other AAP message closes the replacement boundary.
    static final class PendingMove {
        final long revision;
        private AAMessage message;
        private long queuedAt;
        PendingMove(long revision, AAMessage message, long queuedAt) {
            this.revision = revision;
            this.message = message;
            this.queuedAt = queuedAt;
        }
        synchronized boolean replace(AAMessage next, long when) {
            if (message == null) return false;
            message = next;
            queuedAt = when;
            return true;
        }
        synchronized Move take() {
            if (message == null) return null;
            Move move = new Move(message, queuedAt);
            message = null;
            return move;
        }
        record Move(AAMessage message, long queuedAt) {}
    }
    private final ThreadPoolExecutor outThread = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(MAX_PENDING_AAP_MESSAGES),
            work -> new Thread(work, "WebAA-AAP-write"));

    private static final String PACKAGE_NAME_ANDROID_AUTO_WIRELESS = "com.google.android.projection.gearhead";
    private static final String CLASS_NAME_ANDROID_AUTO_WIRELESS = "com.google.android.apps.auto.wireless.setup.service.impl.WirelessStartupActivity";

    private static final String PARAM_HOST_ADDRESS_EXTRA_NAME = "PARAM_HOST_ADDRESS";
    private static final String PARAM_SERVICE_PORT_EXTRA_NAME = "PARAM_SERVICE_PORT";


    private static String TAG = "HU-TransportService";
    private static final int IPTOS_LOWDELAY = 0x10;
    public NotificationManager mNotificationManager;
    public static int websockport;
    public Notification mynotification;

    public boolean isnightset = false;
    public PendingIntent pendingIntent;
    private final IBinder mBinder = new LocalBinder();
    private NotificationCompat.Builder navnotification;
    private NioSSL ssl;
    private SSLEngine preparedAaEngine;

    private InOutStream inoutstream;
    private volatile Socket transportSocket;
    private MessageProcessor messageProcessor;
    private volatile Thread pollthread;

    private String day = null;
    public static volatile PushServer surfaceSocket;
    public static volatile AudioSocket mediaSocket;
    public static volatile AudioSocket notificationSocket;

    private volatile ServerSocket server;
    private boolean stopTether;
    private RootConnectivityConnector rootConnectivityConnector = null;

    private JavaHTTPServer webserver = null;

    //public static AudioRecord recorder=null;

    @Nullable
    @Override
    public IBinder onBind(Intent intent) {
        Log.d(TAG, "Service binder called");

        return mBinder;
    }

    @Override
    public void onRebind(Intent intent) {

        Log.d(TAG, "Service re-binded!");
    }

    @Override
    public boolean onUnbind(Intent intent) {
        Log.d(TAG, "Service unbided, no more clients");
        return true;
    }

    @SuppressLint("MissingPermission")
    @Override
    public void onCreate() {
        super.onCreate();
        Log.openFile(this);

        TAG = "HU-TransportService_" + BuildConfig.VERSION_NAME;
        mNotificationManager = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        Log.d(TAG, "Service created!: ");
        EventBus.getDefault().register(TransporterService.this);


        createChannel("main_notification", "WebAA Service", "WebAA - Web Interface for Android Auto™");


        Intent exitIntent = new Intent(this, TransporterService.class);
        exitIntent.setAction(ACTION_EXIT);
        exitIntent.putExtra(EXTRA_NOTIFICATION_ID, 0);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
            pendingIntent = PendingIntent.getService(this, 0, exitIntent, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        else
            pendingIntent =
                    PendingIntent.getService(this, 0, exitIntent, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);

        mynotification = new NotificationCompat.Builder(this, "main_notification")
                .setContentTitle("WebAA")
                .setContentText("Web interface for Android Auto")
                .setSmallIcon(R.drawable.ic_launcher_foreground)

                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setAutoCancel(false)

                .addAction(
                        new NotificationCompat.Action.Builder(R.drawable.ic_exit,
                                getString(R.string.exit),
                                pendingIntent).build())

                .build();


        startForeground(1, mynotification);
        // Display geometry is frozen only when an actual session starts.


    }

    private void rootConnectivityServer(boolean turnOn) {
        if (rootConnectivityConnector == null) {
            rootConnectivityConnector = new RootConnectivityConnector(this);
            Intent intent = new Intent(this, RootConnectivityService.class);
            RootService.bind(intent, rootConnectivityConnector);
        } else {
            if (turnOn) {
                rootConnectivityConnector.startService();
            } else {
                rootConnectivityConnector.stopService();
            }
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        Log.d(TAG, "On Start Command");

        super.onStartCommand(intent, flags, startId);
        if (intent == null || ACTION_EXIT.equals(intent.getAction())) {
            if (intent != null) it.cpeb.teslaa.session.SessionRuntime.stopFromUser(this);
            stopSelf();
            return START_NOT_STICKY;
        }
        if (ACTION_REPROJECT.equals(intent.getAction())) {
            if (ownsSession && intent.getLongExtra(it.cpeb.teslaa.session.SessionRuntime.EXTRA_GENERATION, -1) == sessionOwner)
                reprojectDpi();
            else if (!ownsSession) stopSelf();
            return START_NOT_STICKY;
        }
        if (startRequested) return START_NOT_STICKY;
        if (cleanupInProgress) {
            Toast.makeText(this, "Previous WebAA session is stopping. Try again.", Toast.LENGTH_SHORT).show();
            stopSelf();
            return START_NOT_STICKY;
        }
        sessionOwner = intent.getLongExtra(it.cpeb.teslaa.session.SessionRuntime.EXTRA_GENERATION, -1);
        if (!it.cpeb.teslaa.session.SessionRuntime.registerTransport(sessionOwner)) {
            stopSelf(); return START_NOT_STICKY;
        }
        SharedPreferences sp = PreferenceManager.getDefaultSharedPreferences(this);
        it.cpeb.teslaa.helpers.video.DisplaySettings.begin(sp);
        it.cpeb.teslaa.helpers.video.DisplaySettings.Snapshot display =
                it.cpeb.teslaa.helpers.video.DisplaySettings.current(sp);
        Log.i(TAG, "Display mode=" + display.mode + " render=" + display.width + "x" + display.height
                + " initialCodec=" + display.resolution);
        startRequested = true;
        ownsSession = true;
        cpuStartedAt = android.os.Process.getElapsedCpuTime();
        elapsedStartedAt = android.os.SystemClock.elapsedRealtime();
        isRunning = true;
        isConnected = false;
        MediaMessage.resetSessions();
        it.cpeb.teslaa.helpers.video.JpegDecoder.resetSession();
        localHeadunit = intent.getBooleanExtra(it.cpeb.teslaa.session.SessionRuntime.EXTRA_LOCAL_SERVER, true);
        certificateThread = new Thread(() -> {
            try {
                // Read only the installed AA manifest; this is not a projection probe.
                it.cpeb.teslaa.session.AaBootstrapCapabilities.Snapshot capabilities =
                        it.cpeb.teslaa.session.AaBootstrapCapabilities.inspect(this);
                boolean preferLocal = localHeadunit;
                localHeadunit = it.cpeb.teslaa.session.AaBootstrapCapabilities.useLocalServer(
                        preferLocal, capabilities, CLASS_NAME_ANDROID_AUTO_WIRELESS);
                Log.i(TAG, "AA_BOOTSTRAP version=" + capabilities.version()
                        + " code=" + capabilities.versionCode() + " readable=" + capabilities.readable()
                        + " route=" + (localHeadunit ? "LOCAL_5277" : "LEGACY_5288")
                        + " legacyFallback=" + (!preferLocal && localHeadunit));
                if (sp.getBoolean("enabledebug", false)) for (it.cpeb.teslaa.session.AaBootstrapCapabilities.Entry entry : capabilities.entries()) {
                    Log.i(TAG, "AA_COMPONENT role=" + entry.role()
                            + " state=" + entry.state() + " component=" + entry.component());
                }
                if (stopping) return;
                session.progress(sessionOwner, it.cpeb.teslaa.session.SessionController.Stage.CREDENTIALS);
                if (!sslEngineBuilder.hasAaIdentity(this)) {
                    credentialFailure(it.cpeb.teslaa.session.SessionFailure.AA_CERT_MISSING, null);
                    return;
                }
                // Legacy must prepare its engine before launching external AA.
                // The local route has no AAP peer until the browser reports its viewport.
                if (!localHeadunit && !prepareAaEngine()) return;
                final javax.net.ssl.SSLContext browserTls;
                try {
                    browserTls = sslEngineBuilder.browserContext(this);
                } catch (Exception invalid) {
                    credentialFailure(CertManager.hasBrowserIdentity(this)
                            ? it.cpeb.teslaa.session.SessionFailure.BROWSER_CERT_INVALID
                            : it.cpeb.teslaa.session.SessionFailure.BROWSER_CERT_MISSING, invalid);
                    return;
                }
                if (stopping) return;
                try { it.cpeb.teslaa.sslhelpers.CertUpdateWorker.schedule(this); }
                catch (RuntimeException unavailable) { Log.w(TAG, "Background certificate refresh scheduling failed", unavailable); }
                lifecycleHandler.post(() -> {
                    if (!stopping) {
                        try { finishStartup(browserTls); }
                        catch (RuntimeException failure) { startupFailed(failure); }
                    }
                });
            } catch (Exception failure) {
                lifecycleHandler.post(() -> { if (!stopping) startupFailed(failure); });
            }
        }, "WebAA-certificate-start");
        certificateThread.start();
        return START_NOT_STICKY;
    }

    private boolean prepareAaEngine() {
        try {
            preparedAaEngine = sslEngineBuilder.Builder(this);
            return !stopping;
        } catch (Exception invalid) {
            credentialFailure(it.cpeb.teslaa.session.SessionFailure.AA_CERT_INVALID, invalid);
            return false;
        }
    }

    private void credentialFailure(it.cpeb.teslaa.session.SessionFailure code, Throwable failure) {
        lifecycleHandler.post(() -> {
            if (stopping) return;
            transportFailed = true;
            Log.e(TAG, code.name(), failure);
            it.cpeb.teslaa.session.SessionRuntime.failAndStop(this, sessionOwner, code, failure);
            stopSelf();
        });
    }

    private void startupFailed(Exception failure) {
        transportFailed = true;
        Log.e(TAG, "WebAA startup failed", failure);
        it.cpeb.teslaa.session.SessionController.Snapshot now = session.snapshot();
        it.cpeb.teslaa.session.SessionRuntime.failAndStop(this, sessionOwner,
                now.stage == it.cpeb.teslaa.session.SessionController.Stage.CONNECTING ? it.cpeb.teslaa.session.SessionFailure.AA_TIMEOUT
                : now.serverReachedAt >= 0 ? it.cpeb.teslaa.session.SessionFailure.HANDSHAKE : it.cpeb.teslaa.session.SessionFailure.START_FAILED, failure);
        stopSelf();
    }

    private void finishStartup(javax.net.ssl.SSLContext browserTls) {
        if (!it.cpeb.teslaa.session.SessionRuntime.selectTransportRoute(sessionOwner, localHeadunit)) return;
        SharedPreferences sp = PreferenceManager.getDefaultSharedPreferences(this);
        String apiHostname = sp.getString(SettingConsts.API_HOSTNAME_KEY, SettingConsts.DEFAULT_API_HOSTNAME);
        boolean trustRequired = sp.getBoolean(it.cpeb.teslaa.services.BrowserTrust.ENABLED, false);
        String matchedCar = WifiReceiver.matchedCarForSession(this);
        if (trustRequired && matchedCar == null && !localHeadunit) {
            credentialFailure(it.cpeb.teslaa.session.SessionFailure.BROWSER_CAR_REQUIRED, null);
            return;
        }
        it.cpeb.teslaa.services.BrowserTrust.begin(this, sessionOwner, trustRequired, matchedCar);
        Random r = new Random();
        websockport = r.nextInt(9998 - 8082) + 8082;

        observeNetwork();
        if (Build.VERSION.SDK_INT >= 36) observeTethering();
        Log.d(TAG, "Use VPN: " + sp.getBoolean("usevpn", true));
        if (sp.getBoolean("usevpn", true)) {
            if (VpnService.prepare(getApplicationContext()) != null)
                throw new IllegalStateException("VPN permission required");
            Intent intent1 = new Intent(this, MyVpnService.class);
            intent1.putExtra(it.cpeb.teslaa.session.SessionRuntime.EXTRA_GENERATION, sessionOwner);
            startService(intent1);
        }

        if (localHeadunit && !it.cpeb.teslaa.session.SessionRuntime.waitForBrowser(this, sessionOwner)) return;

        try {
            webserver = new JavaHTTPServer(getApplicationContext(), browserTls, sessionOwner, apiHostname,
                    localHeadunit, () -> lifecycleHandler.post(() -> startLocalProjection(browserTls, apiHostname)));
        } catch (Exception e) {
            throw new IllegalStateException("Failed to set up HTTP server", e);
        }
        if (localHeadunit) {
            WifiReceiver.refreshPendingCar(this, sessionOwner);
            return; // The first valid browser viewport admits AAP discovery.
        }
        startMediaServers(browserTls, apiHostname);
        stopTether = true;
        startTether(getApplicationContext(), true);
        connect(false);

        Log.d(TAG, "Use HTTP Connectivity: " + sp.getBoolean("rootconnectivity", true));
        if (sp.getBoolean("rootconnectivity", true)) {
            rootConnectivityServer(true);
        }


        // The legacy extra previously used a mock Network(99999) solely to
        // obtain its Parcelable representation. No dynamic mock is needed.
        Network ns = legacyNetworkHint();
        if (ns == null) {
            ConnectivityManager connectivity = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
            ns = connectivity.getActiveNetwork();
        }

        Intent androidAutoWirelessIntent = new Intent();
        WifiInfo wifiinfo = null;

        try {
            Class<?> cl = Class.forName("android.net.wifi.WifiInfo");
            wifiinfo = (WifiInfo) cl.newInstance();
        } catch (Exception e) {
            e.printStackTrace();
        }


        Log.d(TAG, "Wi-Fi information obtained");
        androidAutoWirelessIntent.setClassName(PACKAGE_NAME_ANDROID_AUTO_WIRELESS, CLASS_NAME_ANDROID_AUTO_WIRELESS);
        androidAutoWirelessIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        androidAutoWirelessIntent
                .putExtra(PARAM_HOST_ADDRESS_EXTRA_NAME, "127.0.0.1")
                .putExtra(PARAM_SERVICE_PORT_EXTRA_NAME, 5288)
                .putExtra("wifi_info", wifiinfo)
                .putExtra("PARAM_SERVICE_WIFI_NETWORK", ns);
        try {
            startActivity(androidAutoWirelessIntent);
        } catch (Exception e) {
            it.cpeb.teslaa.session.SessionRuntime.failAndStop(this, sessionOwner, it.cpeb.teslaa.session.SessionFailure.LEGACY, e);
            stopSelf();
            return;
        }
        System.out.println("Start intent sent");




    }


    static Network legacyNetworkHint() {
        Parcel parcel = Parcel.obtain();
        try {
            // AOSP Network Parcelable contains one int netId. Verify the
            // format by round trip; fall back on incompatible OEM implementations.
            parcel.writeInt(99999);
            parcel.setDataPosition(0);
            Network hint = Network.CREATOR.createFromParcel(parcel);
            if (hint == null || parcel.dataPosition() != parcel.dataSize()) return null;
            parcel.setDataSize(0);
            parcel.setDataPosition(0);
            hint.writeToParcel(parcel, 0);
            if (parcel.dataSize() != 4) return null;
            parcel.setDataPosition(0);
            return parcel.readInt() == 99999 ? hint : null;
        } catch (RuntimeException incompatible) {
            return null;
        } finally {
            parcel.recycle();
        }
    }

    private void startMediaServers(javax.net.ssl.SSLContext browserTls, String apiHostname) {
        java.util.function.Consumer<Exception> failure = error -> credentialFailure(
                it.cpeb.teslaa.session.SessionFailure.WEBSOCKET, error);
        surfaceSocket = new PushServer(new InetSocketAddress(websockport), browserTls, apiHostname, failure);
        mediaSocket = new AudioSocket(new InetSocketAddress(websockport + 1), browserTls, apiHostname, failure);
        notificationSocket = new AudioSocket(new InetSocketAddress(websockport + 2), browserTls, apiHostname, failure);
        surfaceSocket.start();
        mediaSocket.start();
        notificationSocket.start();
    }

    private void startLocalProjection(javax.net.ssl.SSLContext browserTls, String apiHostname) {
        if (stopping || !localHeadunit
                || !it.cpeb.teslaa.session.SessionRuntime.beginProjection(this, sessionOwner)) return;
        try {
            startMediaServers(browserTls, apiHostname);
            it.cpeb.teslaa.accessibility.AaAccessibilityController.begin(this, sessionOwner);
            connect(true);
        } catch (RuntimeException failure) {
            startupFailed(failure);
        }
    }

    /** Explicit DPI edit only; unchanged/unsupported sessions retain the next-Start behavior. */
    public static void applySavedDpi(Context context) {
        it.cpeb.teslaa.session.SessionController controller = it.cpeb.teslaa.session.SessionRuntime.controller();
        long owner = controller.snapshot().generation;
        if (!controller.canReproject(owner)) return;
        try {
            context.startService(new Intent(context, TransporterService.class).setAction(ACTION_REPROJECT)
                    .putExtra(it.cpeb.teslaa.session.SessionRuntime.EXTRA_GENERATION, owner));
        } catch (RuntimeException unavailable) {
            Log.w(TAG, "DPI will apply at next Start", unavailable);
        }
    }

    private void reprojectDpi() {
        if (stopping || projectionClosing || !localHeadunit || !isConnected || transportFailed) return;
        SharedPreferences prefs = PreferenceManager.getDefaultSharedPreferences(this);
        it.cpeb.teslaa.helpers.video.DisplaySettings.Snapshot geometry =
                it.cpeb.teslaa.helpers.video.DisplaySettings.active();
        if (geometry == null || !geometry.profile.equals(it.cpeb.teslaa.helpers.video.DisplaySettings.profile(prefs))
                || geometry.dpi == it.cpeb.teslaa.helpers.video.DisplaySettings.dpi(prefs)) return;
        synchronized (this) {
            if (!it.cpeb.teslaa.session.SessionRuntime.beginReprojection(this, sessionOwner)) return;
            projectionClosing = true;
            tailMove = null;
            isConnected = false;
        }
        final Socket oldSocket = transportSocket;
        final NioSSL oldSsl = ssl;
        final InOutStream oldStream = inoutstream;
        final Thread oldReader = pollthread;
        final Thread oldConnector = connectThread;
        final PushServer oldVideo = surfaceSocket;
        final AudioSocket oldMedia = mediaSocket, oldNotification = notificationSocket;
        final long revision = session.projectionRevision();
        // No old media/control peer may submit commands to a new AAP writer.
        MicActivity.stopActive();
        reprojectionThread = new Thread(() -> {
            try {
                if (oldVideo != null) oldVideo.disconnectBrowser();
                if (oldMedia != null) oldMedia.disconnectBrowser();
                if (oldNotification != null) oldNotification.disconnectBrowser();
                if (stopping) return;
                outThread.getQueue().clear();
                java.util.concurrent.Future<?> goodbye = queueGoodbye(oldStream, oldSsl);
                try {
                    if (goodbye != null) goodbye.get(250, TimeUnit.MILLISECONDS);
                } catch (java.util.concurrent.TimeoutException timeout) {
                    // Closing the socket below releases a blocked write.
                } finally {
                    if (oldSocket != null) oldSocket.close();
                }
                if (oldReader != null) { oldReader.interrupt(); oldReader.join(1500); }
                if (oldConnector != null) oldConnector.join(500);
                if ((oldReader != null && oldReader.isAlive()) || (oldConnector != null && oldConnector.isAlive()))
                    throw new IOException("Previous AAP worker still active");
                // Barrier on the existing ordered writer, not a second executor.
                outThread.submit(() -> {}).get(1500, TimeUnit.MILLISECONDS);
                if (stopping) return;
                lifecycleHandler.post(() -> {
                    if (stopping || !session.acceptsStart(sessionOwner) || session.projectionRevision() != revision) return;
                    MicActivity.stopActive();
                    MediaMessage.resetSessions();
                    it.cpeb.teslaa.helpers.video.JpegDecoder.resetSession();
                    if (!it.cpeb.teslaa.helpers.video.DisplaySettings.applySavedDpi(prefs, geometry)) {
                        startupFailed(new IOException("DPI profile changed during reprojection"));
                        return;
                    }
                    transportSocket = null; inoutstream = null; ssl = null; preparedAaEngine = null;
                    messageProcessor = null; pollthread = null; connectThread = null;
                    projectionClosing = false;
                    Log.i("WebAA-Session", "AAP_REPROJECT_CONNECT generation=" + sessionOwner + " revision=" + revision);
                    connect(true);
                });
            } catch (Exception failure) {
                if (!stopping) lifecycleHandler.post(() -> { if (!stopping) startupFailed(failure); });
            }
        }, "WebAA-reproject");
        reprojectionThread.start();
    }

    /** Shared orderly AAP goodbye for full Stop and projection-only reconnect. */
    private java.util.concurrent.Future<?> queueGoodbye(InOutStream stream, NioSSL engine) {
        if (stream == null || engine == null || outThread.isShutdown()) return null;
        try {
            return outThread.submit(() -> {
                try {
                    AAMessage message = new AAMessage(CONTROLCHANNEL, FLAG_ALL,
                            ControlMessageType.MESSAGE_BYEBYE_REQUEST_VALUE,
                            ByeByeRequest.newBuilder().setReason(ByeByeReason.USER_SELECTION));
                    stream.write(message.getFormated(engine));
                } catch (Exception e) { Log.d(TAG, "Goodbye not delivered: " + e.getClass().getSimpleName()); }
            });
        } catch (RejectedExecutionException unavailable) {
            Log.d(TAG, "Goodbye not queued: transport closing or overloaded");
            return null;
        }
    }

    public void updateNight(boolean night) {
        isnightset = night;
        SensorBatch.Builder sensordata = SensorBatch.newBuilder();
        sensordata.addNightModeData(NightModeData.newBuilder().setNightMode(night).build());
        AAMessage aaMessage = new AAMessage(SENORCHANNEL, FLAG_ALL, SensorMessageId.SENSOR_MESSAGE_BATCH_VALUE, sensordata);
        EventBus.getDefault().post(aaMessage);
    }

    @Override
    public void onDestroy() {
        stopping = true;
        stopNetworkObservation();
        if (Build.VERSION.SDK_INT >= 36) stopTetherObservation();
        lifecycleHandler.removeCallbacksAndMessages(null);
        if (!ownsSession) {
            outThread.shutdownNow();
            if (EventBus.getDefault().isRegistered(this)) EventBus.getDefault().unregister(this);
            if (sessionOwner >= 0) it.cpeb.teslaa.session.SessionRuntime.stopped(this, sessionOwner);
            super.onDestroy();
            return;
        }
        cleanupInProgress = true;
        final Runnable cleanupWarning = () -> {
            if (cleanupInProgress && session.cleanupDelayed(sessionOwner))
                Log.w(TAG, "STOP_CLEANUP_DELAYED generation=" + sessionOwner);
        };
        lifecycleHandler.postDelayed(cleanupWarning, 10_000L);
        if (session.snapshot().state != it.cpeb.teslaa.session.SessionController.State.ERROR) session.requestStop();
        boolean goodbye = isConnected && !transportFailed;
        isRunning = false;
        isConnected = false;
        // Decoder reset belongs to the cleanup worker, after the old reader exits.
        try { MicActivity.stopActive(); }
        catch (RuntimeException failure) { Log.w(TAG, "Microphone cleanup failed", failure); }
        final Socket closingSocket = transportSocket;
        final NioSSL closingSsl = ssl;
        final InOutStream closingStream = inoutstream;
        final PushServer closingVideo = surfaceSocket;
        final AudioSocket closingMedia = mediaSocket;
        final AudioSocket closingNotification = notificationSocket;
        final JavaHTTPServer closingHttp = webserver;
        if (EventBus.getDefault().isRegistered(this)) EventBus.getDefault().unregister(this);
        try { if (server != null) server.close(); } catch (IOException e) { Log.w(TAG, "Listener close failed", e); }
        if (connectThread != null) connectThread.interrupt();
        if (certificateThread != null) certificateThread.interrupt();
        // Every queued ordinary task already rejects stopping; discard those
        // cancelled tasks before the single best-effort Goodbye.
        outThread.getQueue().clear();
        if (goodbye) queueGoodbye(closingStream, closingSsl);
        outThread.shutdown();
        try { stopService(new Intent(this, MyVpnService.class)); }
        catch (RuntimeException failure) { Log.w(TAG, "VPN stage 1 cleanup failed", failure); }
        try { stopService(new Intent(this, it.cpeb.teslaa.services.NewVpnService.class)); }
        catch (RuntimeException failure) { Log.w(TAG, "VPN stage 2 cleanup failed", failure); }
        try { if (mInterface != null) mInterface.close(); } catch (IOException e) { Log.w(TAG, "VPN close failed", e); }
        mInterface = null;
        if (stopTether) {
            try { startTether(this, false); } catch (RuntimeException e) { Log.w(TAG, "Hotspot stop failed", e); }
        }
        if (rootConnectivityConnector != null) {
            try { rootConnectivityConnector.stopService(); } catch (RuntimeException e) { Log.w(TAG, "Root connectivity stop failed", e); }
        }
        new Thread(() -> {
            boolean released = true;
            try {
                try { outThread.awaitTermination(250, TimeUnit.MILLISECONDS); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                finally {
                    try { if (closingSocket != null) closingSocket.close(); }
                    catch (IOException e) {
                        released = closingSocket != null && closingSocket.isClosed();
                        Log.w(TAG, "Transport close failed", e);
                    }
                    outThread.shutdownNow();
                }
                // Release the external sockets before waiting for their producer.
                // A cancelled reader must not retain the shared decoder for a new session.
                if (reprojectionThread != null) reprojectionThread.interrupt();
                if (pollthread != null) pollthread.interrupt();
                try { if (closingHttp != null) closingHttp.stop(); }
                catch (RuntimeException e) { released = false; Log.w(TAG, "HTTP cleanup failed", e); }
                released &= stopWebSocket(closingVideo);
                released &= stopWebSocket(closingMedia);
                released &= stopWebSocket(closingNotification);
                joinWorker(certificateThread);
                joinWorker(reprojectionThread);
                joinWorker(connectThread);
                joinWorker(pollthread);
                awaitWriterStopped();
                for (Thread vpnWorker : it.cpeb.teslaa.services.OwnedVpnService.sessionWorkers(sessionOwner))
                    joinWorker(vpnWorker);
                preparedAaEngine = null;
                it.cpeb.teslaa.helpers.video.JpegDecoder.resetSession();
                MediaMessage.resetSessions();
            } catch (RuntimeException failure) {
                released = false;
                Log.e(TAG, "Transport resource cleanup failed", failure);
            } finally {
                if (!released) {
                    session.cleanupFailed(sessionOwner, "ResourceCleanupFailed");
                    lifecycleHandler.removeCallbacks(cleanupWarning);
                    Log.e(TAG, "STOP_CLEANUP_FAILED generation=" + sessionOwner);
                }
            }
            if (released) {
                surfaceSocket = null;
                mediaSocket = null;
                notificationSocket = null;
                it.cpeb.teslaa.services.BrowserTrust.end(sessionOwner);
                it.cpeb.teslaa.helpers.video.DisplaySettings.end();
                long elapsed = android.os.SystemClock.elapsedRealtime() - elapsedStartedAt;
                long cpu = android.os.Process.getElapsedCpuTime() - cpuStartedAt;
                Runtime runtime = Runtime.getRuntime();
                Log.i("WebAA-Performance", "SESSION_RESOURCES generation=" + sessionOwner
                        + " wallMs=" + elapsed + " processCpuMs=" + cpu
                        + " javaHeapUsedBytes=" + (runtime.totalMemory() - runtime.freeMemory())
                        + " nativeHeapAllocatedBytes=" + android.os.Debug.getNativeHeapAllocatedSize()
                        + " aapQueueMaxDepth=" + maxAapQueueDepth + " aapQueueMaxWaitMs=" + maxAapQueueWaitMs
                        + " coalescedBrowserMoves=" + coalescedBrowserMoves);
                cleanupInProgress = false;
                lifecycleHandler.removeCallbacks(cleanupWarning);
                new Handler(Looper.getMainLooper()).post(() -> it.cpeb.teslaa.session.SessionRuntime.stopped(this, sessionOwner));
            }
        }, "WebAA-stop-resources").start();
        mNotificationManager.cancel(1);
        stopForeground(true);
        super.onDestroy();
    }

    private void joinWorker(Thread worker) {
        if (worker == null) return;
        // The cleanup worker, never the UI, waits for actual termination.
        // A slow cancelled certificate request must not open the next generation.
        boolean interrupted = false;
        boolean warned = false;
        while (worker.isAlive()) {
            try {
                if (warned) worker.join();
                else worker.join(500);
                if (worker.isAlive() && !warned) {
                    warned = true;
                    Log.w(TAG, "STOP_WAIT_WORKER generation=" + sessionOwner + " worker=" + worker.getName());
                }
            } catch (InterruptedException e) { interrupted = true; }
        }
        if (interrupted) Thread.currentThread().interrupt();
    }

    private void awaitWriterStopped() {
        boolean interrupted = false;
        boolean warned = false;
        while (!outThread.isTerminated()) {
            try {
                if (!outThread.awaitTermination(warned ? 1 : 500, warned ? TimeUnit.DAYS : TimeUnit.MILLISECONDS)
                        && !warned) {
                    warned = true;
                    Log.w(TAG, "STOP_WAIT_WRITER generation=" + sessionOwner);
                }
            } catch (InterruptedException e) { interrupted = true; }
        }
        if (interrupted) Thread.currentThread().interrupt();
    }

    private boolean stopWebSocket(it.cpeb.teslaa.services.MediaSocketServer socket) {
        if (socket == null) return true;
        long started = android.os.SystemClock.elapsedRealtime();
        try {
            socket.stop(1000);
            joinWorker(socket.selectorWorker());
            for (Thread decoder : socket.decoderWorkers()) joinWorker(decoder);
            return true;
        }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); return false; }
        catch (RuntimeException e) { Log.w(TAG, "WebSocket stop failed", e); return false; }
        finally {
            long elapsed = android.os.SystemClock.elapsedRealtime() - started;
            if (elapsed >= 100) Log.w(TAG, "WS_STOP_SLOW generation=" + sessionOwner
                    + " port=" + socket.getPort() + " ms=" + elapsed);
        }
    }

    public void createChannel(String id, CharSequence name, String description) {
        int importance = NotificationManager.IMPORTANCE_LOW;
        NotificationChannel mChannel = new NotificationChannel(id, name, importance);
        // Configure the notification channel.
        mChannel.setDescription(description);
        mChannel.setShowBadge(false);
        mChannel.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
        mNotificationManager.createNotificationChannel(mChannel);
    }

    @Subscribe(threadMode = ThreadMode.MAIN)
    public void onMessage(Exit exit) {
        // Never schedule a hidden restart. The next Start uses saved geometry.
        it.cpeb.teslaa.session.SessionRuntime.stopFromUser(this);
    }

    @Subscribe(threadMode = ThreadMode.POSTING)
    public synchronized void onMessage(final AAMessage aaMessage) {
        if (!isConnected || stopping || projectionClosing || transportFailed || outThread.isShutdown()) return;
        final long revision = session.projectionRevision();
        if (aaMessage.projectionRevision() >= 0 && aaMessage.projectionRevision() != revision) return;
        final InOutStream stream = inoutstream;
        final NioSSL engine = ssl;
        final long queuedAt = android.os.SystemClock.elapsedRealtime();
        if (aaMessage.replaceableBrowserMove() && tailMove != null && tailMove.revision == revision
                && tailMove.replace(aaMessage, queuedAt)) {
            coalescedBrowserMoves++;
            return;
        }
        final PendingMove slot = aaMessage.replaceableBrowserMove() ? new PendingMove(revision, aaMessage, queuedAt) : null;
        tailMove = slot;
        maxAapQueueDepth = Math.max(maxAapQueueDepth, outThread.getQueue().size());
        try {
            outThread.execute(() -> {
                AAMessage outgoing = aaMessage;
                long enqueued = queuedAt;
                if (slot != null) {
                    PendingMove.Move latest = slot.take();
                    if (latest == null) return;
                    outgoing = latest.message();
                    enqueued = latest.queuedAt();
                }
                if (stopping || projectionClosing || transportFailed || revision != session.projectionRevision()) return;
                maxAapQueueWaitMs = Math.max(maxAapQueueWaitMs, android.os.SystemClock.elapsedRealtime() - enqueued);
                try {
                    stream.write(outgoing.getFormated(engine));
                    if (outgoing.getChannel() == VIDEOCHANNEL && outgoing.getMessageID()
                            == it.cpeb.teslaa.proto.MediaMessageId.MEDIA_MESSAGE_VIDEO_FOCUS_NOTIFICATION_VALUE)
                        Log.d("WebAA-Video", "AAP_FOCUS_WRITTEN generation=" + sessionOwner);
                } catch (Exception failure) {
                    if (!projectionClosing && revision == session.projectionRevision()) outboundFailed(failure);
                }
            });
        } catch (RejectedExecutionException unavailable) {
            if (!outThread.isShutdown()) outboundFailed(unavailable);
        }
    }

    private synchronized void outboundFailed(Exception failure) {
        if (stopping || projectionClosing || transportFailed) return;
        transportFailed = true;
        it.cpeb.teslaa.session.SessionRuntime.failAndStop(this, sessionOwner,
                it.cpeb.teslaa.session.SessionFailure.TRANSPORT, failure);
    }


    public class LocalBinder extends Binder {
        public TransporterService getService() {
            return TransporterService.this;
        }
    }


    private void connect(boolean local) {
        connectThread = new Thread(() -> {
            try {
                if (local) {
                    if (stopping || !prepareAaEngine()) return;
                    long deadline = android.os.SystemClock.elapsedRealtime()
                            + it.cpeb.teslaa.session.SessionRuntime.LOCAL_CONNECT_TIMEOUT_MS;
                    while (!stopping) {
                        session.progress(sessionOwner, it.cpeb.teslaa.session.SessionController.Stage.CONNECTING);
                        Socket candidate = new Socket();
                        transportSocket = candidate;
                        if (stopping) { candidate.close(); return; }
                        try {
                            candidate.connect(new InetSocketAddress("127.0.0.1", 5277), 1000);
                            break;
                        } catch (IOException unavailable) {
                            candidate.close();
                            if (android.os.SystemClock.elapsedRealtime() >= deadline)
                                throw new IOException("Android Auto Headunit Server not reachable. Start it in Android Auto developer settings.", unavailable);
                            Thread.sleep(500);
                        }
                    }
                } else {
                    session.progress(sessionOwner, it.cpeb.teslaa.session.SessionController.Stage.CONNECTING);
                    ServerSocket listener = new ServerSocket();
                    server = listener;
                    if (stopping) { listener.close(); return; }
                    listener.setReuseAddress(true);
                    listener.bind(new InetSocketAddress("127.0.0.1", 5288));
                    listener.setSoTimeout(30000);
                    transportSocket = listener.accept();
                }
                if (stopping) {
                    if (transportSocket != null) transportSocket.close();
                    return;
                }
                session.progress(sessionOwner, it.cpeb.teslaa.session.SessionController.Stage.HANDSHAKE);
                connected();
            } catch (Exception failure) {
                if (!stopping) lifecycleHandler.post(() -> { if (!stopping) startupFailed(failure); });
            }
        }, "WebAA-transport-connect");
        connectThread.start();
    }

    private void connected() throws IOException {

        transportSocket.setSoTimeout(10000);
        transportSocket.setTcpNoDelay(true);
        transportSocket.setKeepAlive(true);
        transportSocket.setReuseAddress(true);
        transportSocket.setTrafficClass(IPTOS_LOWDELAY);
        inoutstream = new InOutStream(transportSocket.getInputStream(), transportSocket.getOutputStream());

        pollthread = new Thread(new pollThread());
        pollthread.start();
    }

    private void sendPingToPhone() {
        final long revision = session.projectionRevision();
        PingRequest.Builder ping = PingRequest.newBuilder();
        ping.setTimestamp(System.currentTimeMillis());
        EventBus.getDefault().post(new AAMessage(CONTROLCHANNEL, FLAG_ALL, ControlMessageType.MESSAGE_PING_REQUEST_VALUE, ping));
        lifecycleHandler.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (!stopping && isRunning && isConnected && !projectionClosing
                        && revision == session.projectionRevision()) {
                    sendPingToPhone();
                }
            }
        }, 2000);
    }


    class pollThread implements Runnable {
        public void run() {
            Log.d(TAG, "Thread started");
            final long revision = session.projectionRevision();
            Looper.prepare();
            try {

                SSLEngine engine = preparedAaEngine;
                preparedAaEngine = null;
                if (engine == null) throw new IOException("Android Auto TLS engine not prepared");
                session.progress(sessionOwner, it.cpeb.teslaa.session.SessionController.Stage.HELLO);
                Log.d(TAG, "Send Car hello: ");
                inoutstream.write(new byte[]{0, 3, 0, 6, 0, 1, 0, 1, 0, 6});
                Log.d(TAG, "Read phone hello: ");
                inoutstream.read();
                Log.d(TAG, "Phone hello: ");
                session.progress(sessionOwner, it.cpeb.teslaa.session.SessionController.Stage.TLS);
                ssl = new NioSSL(engine, inoutstream, true);
                session.progress(sessionOwner, it.cpeb.teslaa.session.SessionController.Stage.AUTHENTICATING);
                messageProcessor = new MessageProcessor(getBaseContext());
                Log.d(TAG, "Sending cleartext");
                inoutstream.write(new byte[]{0, 3, 0, 4, 0, 4, 8, 0}); // Auth Complete, must be sent in plaintext

            } catch (Exception e) {
                transportFailed = true;
                if (!stopping) lifecycleHandler.post(() -> { if (!stopping) startupFailed(e); });
                return;
            }
            if (stopping || !session.acceptsStart(sessionOwner)) return;
            // running() releases waiting HTTP clients; the AAP writer must already
            // accept messages when that state becomes visible to the browser.
            isConnected = true;
            if (!it.cpeb.teslaa.session.SessionRuntime.connected(TransporterService.this, sessionOwner)) {
                isConnected = false;
                return;
            }


            sendPingToPhone();
            try {
                while (!stopping && !projectionClosing && isRunning) {
                    byte[] packet = inoutstream.read();
                    if (stopping || projectionClosing || revision != session.projectionRevision()) break;
                    messageProcessor.process(new AAMessage(packet, ssl));
                }
            } catch (Exception e) {
                if (!stopping && !projectionClosing && revision == session.projectionRevision()) {
                    transportFailed = true;
                    Log.e(TAG, "Android Auto disconnected", e);
                    lifecycleHandler.post(() -> {
                        if (!stopping && !projectionClosing && revision == session.projectionRevision())
                            it.cpeb.teslaa.session.SessionRuntime.failAndStop(TransporterService.this, sessionOwner,
                                    it.cpeb.teslaa.session.SessionFailure.DISCONNECTED, e);
                    });
                }
            } finally {
                if (!stopping && !projectionClosing) lifecycleHandler.post(() -> {
                    if (!stopping && !projectionClosing && revision == session.projectionRevision()) stopSelf();
                });
            }
        }

    }


    @Subscribe(threadMode = ThreadMode.MAIN)
    public void onMessage(String aaMessage) {

        switch (aaMessage) {

            case startNight:
                day = getResources().getString(R.string.daynight);
                updateNight(!day.equalsIgnoreCase("day"));
                break;

        }
    }
}