package it.cpeb.teslaa.services;

import org.java_websocket.WebSocket;
import org.java_websocket.server.WebSocketServer;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import javax.net.ssl.SSLContext;
import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.net.URI;
import android.content.Context;
import android.os.Looper;
import org.greenrobot.eventbus.EventBus;
import org.greenrobot.eventbus.Subscribe;
import org.greenrobot.eventbus.ThreadMode;
import org.java_websocket.client.WebSocketClient;
import org.java_websocket.handshake.ClientHandshake;
import org.java_websocket.handshake.HandshakeImpl1Client;
import org.java_websocket.handshake.ServerHandshake;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.LooperMode;
import it.cpeb.teslaa.TransporterService;
import it.cpeb.teslaa.helpers.AAMessage;
import it.cpeb.teslaa.helpers.video.DisplaySettings;
import it.cpeb.teslaa.helpers.video.JpegDecoder;
import it.cpeb.teslaa.proto.InputReport;
import it.cpeb.teslaa.proto.PointerAction;
import it.cpeb.teslaa.session.SessionController;
import it.cpeb.teslaa.session.SessionRuntime;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 36, application = android.app.Application.class)
@LooperMode(LooperMode.Mode.PAUSED)
public class MediaSocketShutdownTest {
    @Test public void recoveryLabelsAreBoundedAndDoNotLogArbitraryPeerText() {
        org.junit.Assert.assertEquals("webaa:pong_timeout", PushServer.recoveryLabel("webaa:pong_timeout"));
        org.junit.Assert.assertEquals("unspecified", PushServer.recoveryLabel("untrusted\npeer input"));
        org.junit.Assert.assertEquals("unspecified", PushServer.recoveryLabel(null));
        assertEquals("webaa:heartbeat_suspended heartbeatGapMax=11000",
                PushServer.recoveryLabel("webaa:heartbeat_suspended;gap=11000"));
        assertEquals("webaa:heartbeat_suspended", PushServer.recoveryLabel("webaa:heartbeat_suspended;gap=10000001"));
        assertEquals("webaa:heartbeat_suspended", PushServer.recoveryLabel("webaa:heartbeat_suspended;gap=1\ninjected"));
        assertEquals("unspecified", PushServer.recoveryLabel("untrusted;gap=12"));
    }

    @Test public void bothListenersRetainActualWorkerReferencesAfterStop() throws Exception {
        InetSocketAddress address = new InetSocketAddress("127.0.0.1", 0);
        SSLContext tls = SSLContext.getDefault();
        assertWorkersStop(new PushServer(address, tls, "api.androidwheels.com", failure -> { throw new AssertionError(failure); }));
        assertWorkersStop(new AudioSocket(address, tls, "api.androidwheels.com", failure -> { throw new AssertionError(failure); }));
    }

    private static void assertWorkersStop(MediaSocketServer server) throws Exception {
        server.start();
        Thread selector = server.selectorWorker();
        org.junit.Assert.assertNotNull(selector);
        try {
            server.stop(1000);
            assertTerminated(server);
            org.junit.Assert.assertSame(selector, server.selectorWorker());
        } finally {
            server.stop(1000);
        }
    }

    /** Exercise real TLS/WSS transport and actual callbacks; no deployed identity or car is needed. */
    @Test public void activeTlsClientAndWorkersStopWithoutAnotherSession() throws Exception {
        SSLContext tls = it.cpeb.teslaa.sslhelpers.IdentityProvisioningTest.loopbackIdentity();
        SessionController session = SessionRuntime.controller();
        session.prepare(true, false, true);
        long owner = session.requestStart();
        assertTrue(owner >= 0);
        assertTrue(session.running(owner));
        BrowserTrust.begin(RuntimeEnvironment.getApplication(), owner, false, null);
        CountDownLatch ready = new CountDownLatch(1), opened = new CountDownLatch(1),
                connected = new CountDownLatch(1), pong = new CountDownLatch(1);
        AtomicReference<Exception> error = new AtomicReference<>();
        PushServer server = new PushServer(new InetSocketAddress("127.0.0.1", 0), tls,
                "api.androidwheels.com", error::set) {
            @Override public void onStart() { super.onStart(); ready.countDown(); }
            @Override public void onOpen(WebSocket conn, ClientHandshake handshake) {
                super.onOpen(conn, handshake);
                if (hasBrowser()) opened.countDown();
            }
        };
        WebSocketClient client = null;
        TransporterService.surfaceSocket = server;
        TransporterService.isRunning = true;
        TransporterService.isConnected = false;
        server.setDaemon(true);
        try {
            server.start();
            assertTrue("WSS listener not ready", ready.await(5, TimeUnit.SECONDS));
            client = new WebSocketClient(URI.create("wss://127.0.0.1:" + server.getPort() + "/")) {
                @Override public void onOpen(ServerHandshake handshake) { connected.countDown(); }
                @Override public void onMessage(String message) {}
                @Override public void onMessage(java.nio.ByteBuffer message) {
                    if (message.remaining() == 5 && message.get(message.position() + 4) == 31) pong.countDown();
                }
                @Override public void onClose(int code, String reason, boolean remote) {}
                @Override public void onError(Exception failure) {
                    error.compareAndSet(null, failure);
                    connected.countDown();
                }
            };
            client.setDaemon(true);
            client.setSocketFactory(tls.getSocketFactory());
            client.addHeader("Origin", "https://api.androidwheels.com:8081");
            client.connect();
            assertTrue("TLS client did not connect", connected.await(8, TimeUnit.SECONDS));
            assertTrue("TLS client failed: " + error.get(), client.isOpen());
            assertTrue("Current client not admitted", opened.await(3, TimeUnit.SECONDS));
            client.send("{\"action\":\"START\"}");
            client.send("{\"action\":\"PING\"}");
            assertTrue("No active WSS PONG: " + error.get(), pong.await(3, TimeUnit.SECONDS));
            assertTrue(server.hasBrowser());
            assertTrue(client.isOpen());
            session.requestStop();
            server.stop(1000);
            assertTerminated(server);
        } finally {
            session.requestStop();
            try {
                server.stop(1000);
                if (client != null) {
                    client.closeConnection(1000, "test finished");
                    if (client.getSocket() != null) client.getSocket().close();
                }
                assertTerminated(server);
            } finally {
                TransporterService.surfaceSocket = null;
                TransporterService.isRunning = false;
                JpegDecoder.resetSession();
                BrowserTrust.end(owner);
                session.stopped(owner);
            }
        }
    }

    private static void assertTerminated(MediaSocketServer server) throws InterruptedException {
        Thread selector = server.selectorWorker();
        if (selector != null) {
            selector.join(3000);
            assertFalse("Selector still alive", selector.isAlive());
        }
        for (Thread worker : server.decoderWorkers()) {
            worker.join(3000);
            assertFalse("Decoder still alive", worker.isAlive());
        }
    }

    public static class TouchEvents {
        final java.util.List<PointerAction> actions = new java.util.ArrayList<>();
        @Subscribe(threadMode = ThreadMode.POSTING)
        public void onInput(AAMessage message) {
            if (message.getChannel() != it.cpeb.teslaa.helpers.Constants.INPUTCHANNEL) return;
            try {
                InputReport input = InputReport.parseFrom(message.getData());
                if (input.hasTouchEvent()) actions.add(input.getTouchEvent().getAction());
            } catch (com.google.protobuf.InvalidProtocolBufferException failure) {
                throw new AssertionError(failure);
            }
        }
    }

    private static class TestPeer implements java.lang.reflect.InvocationHandler {
        boolean open = true;
        int closeCode;
        String reason;
        final WebSocket socket = (WebSocket) Proxy.newProxyInstance(WebSocket.class.getClassLoader(),
                new Class<?>[]{WebSocket.class}, this);
        @Override public Object invoke(Object proxy, java.lang.reflect.Method method, Object[] args) {
            return switch (method.getName()) {
                case "isOpen" -> open;
                case "send" -> null;
                case "close" -> {
                    open = false;
                    if (args != null && args.length == 2) { closeCode = (int) args[0]; reason = (String) args[1]; }
                    yield null;
                }
                default -> throw new AssertionError("Unexpected socket call: " + method.getName());
            };
        }
    }

    private static void action(PushServer server, TestPeer peer, String name) {
        server.onMessage(peer.socket, "{\"action\":\"" + name + "\"}");
    }

    private static void touch(PushServer server, TestPeer peer, String name, int x, int y) {
        server.onMessage(peer.socket, "{\"action\":\"" + name + "\",\"X\":" + x + ",\"Y\":" + y + "}");
    }

    @Test public void expiredHeartbeatRecoversOnlyItsPeerAndGesturesRemainBalanced() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        SessionController session = SessionRuntime.controller();
        session.prepare(true, false, true);
        long owner = session.requestStart();
        assertTrue(owner >= 0);
        assertTrue(session.running(owner));
        BrowserTrust.begin(context, owner, false, null);
        AtomicInteger listenerFailures = new AtomicInteger();
        PushServer server = new PushServer(new InetSocketAddress("127.0.0.1", 0),
                SSLContext.getDefault(), "api.androidwheels.com", failure -> listenerFailures.incrementAndGet());
        TransporterService.surfaceSocket = server;
        TransporterService.isRunning = true;
        TransporterService.isConnected = false;
        DisplaySettings.begin(context.getSharedPreferences("socket-gesture-test", Context.MODE_PRIVATE));
        TouchEvents events = new TouchEvents();
        EventBus.getDefault().register(events);
        HandshakeImpl1Client handshake = new HandshakeImpl1Client();
        handshake.setResourceDescriptor("/");
        handshake.put("Origin", "https://api.androidwheels.com:8081");
        TestPeer first = new TestPeer(), next = new TestPeer();
        try {
            server.onOpen(first.socket, handshake);
            action(server, first, "PING"); // no START yet: cannot arm the stream
            touch(server, first, "DOWN", 1, 1);
            assertTrue(events.actions.isEmpty());
            action(server, first, "START");
            touch(server, first, "DRAG", 1, 1); // orphan
            touch(server, first, "DOWN", 1, 1);
            touch(server, first, "DOWN", 2, 2); // duplicate
            touch(server, first, "DRAG", 3, 3);
            touch(server, first, "UP", -1, 3);  // release at the last valid coordinates
            touch(server, first, "UP", 3, 3);   // duplicate
            assertEquals(java.util.Arrays.asList(PointerAction.ACTION_DOWN, PointerAction.ACTION_MOVED,
                    PointerAction.ACTION_UP), events.actions);
            events.actions.clear();
            touch(server, first, "DOWN", 1, 1);
            action(server, first, "PING");
            org.robolectric.Shadows.shadowOf(Looper.getMainLooper()).idleFor(10_001, TimeUnit.MILLISECONDS);
            assertEquals(java.util.Arrays.asList(PointerAction.ACTION_DOWN, PointerAction.ACTION_UP), events.actions);
            assertTrue(first.open); // do not close a hidden peer until a late PING actually arrives
            touch(server, first, "DRAG", 3, 3);
            action(server, first, "PING");
            assertEquals(1012, first.closeCode);
            assertEquals("webaa:heartbeat_expired", first.reason);
            assertEquals(2, events.actions.size());
            server.onOpen(next.socket, handshake);
            action(server, next, "START");
            server.onClose(first.socket, 1012, first.reason, false);
            action(server, next, "PING");
            action(server, next, "STOP");
            org.robolectric.Shadows.shadowOf(Looper.getMainLooper()).idleFor(10_001, TimeUnit.MILLISECONDS);
            action(server, next, "PING");
            assertTrue(next.open); // explicit STOP is not heartbeat expiry
            touch(server, next, "DOWN", 1, 1);
            assertEquals(2, events.actions.size());
            server.onError(next.socket, new java.io.IOException("client"));
            assertEquals(0, listenerFailures.get());
            server.onError(null, new java.io.IOException("listener"));
            server.onError(null, new java.io.IOException("duplicate"));
            assertEquals(1, listenerFailures.get());
        } finally {
            server.onClose(next.socket, 1000, "", false);
            server.onClose(first.socket, 1000, "", false);
            EventBus.getDefault().unregister(events);
            session.requestStop();
            server.stop(1000);
            TransporterService.surfaceSocket = null;
            TransporterService.isRunning = false;
            JpegDecoder.resetSession();
            DisplaySettings.end();
            BrowserTrust.end(owner);
            session.stopped(owner);
        }
    }

    @Test public void closeCallbacksDoNotWaitForServerStopMonitor() throws Exception {
        InetSocketAddress address = new InetSocketAddress("127.0.0.1", 0);
        SSLContext tls = SSLContext.getDefault();
        assertCallbackIndependent(new PushServer(address, tls, "api.androidwheels.com", failure -> { throw new AssertionError(failure); }));
        assertCallbackIndependent(new AudioSocket(address, tls, "api.androidwheels.com", failure -> { throw new AssertionError(failure); }));
    }

    private static void assertCallbackIndependent(WebSocketServer server) throws Exception {
        // The library holds synchronized(server) while waiting for the selector
        // to terminate. A late close callback must still be able to finish.
        WebSocket stale = (WebSocket) Proxy.newProxyInstance(WebSocket.class.getClassLoader(),
                new Class<?>[]{WebSocket.class}, (proxy, method, args) -> {
                    throw new AssertionError("Unexpected socket call: " + method.getName());
                });
        FutureTask<Void> close = new FutureTask<>(() -> {
            server.onClose(stale, 1001, "", true);
            return null;
        });
        Thread callback = new Thread(close, "test-media-close");
        callback.setDaemon(true);
        synchronized (server) {
            callback.start();
            close.get(2, TimeUnit.SECONDS);
        }
    }
}
