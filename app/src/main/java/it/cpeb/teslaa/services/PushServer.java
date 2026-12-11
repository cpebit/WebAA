package it.cpeb.teslaa.services;


import static it.cpeb.teslaa.helpers.Constants.FLAG_ALL;
import static it.cpeb.teslaa.helpers.Constants.SENORCHANNEL;
import static it.cpeb.teslaa.helpers.Constants.VIDEOCHANNEL;
import static it.cpeb.teslaa.helpers.messageprocessors.MediaMessage.acknowledgeIfStarted;
import static it.cpeb.teslaa.helpers.video.JpegDecoder.toogleVideoFocus;

import android.os.Handler;
import it.cpeb.teslaa.helpers.Log;

import org.greenrobot.eventbus.EventBus;
import org.java_websocket.WebSocket;
import org.java_websocket.WebSocketImpl;
import org.java_websocket.drafts.Draft;
import org.java_websocket.drafts.Draft_6455;
import org.java_websocket.enums.Opcode;
import org.java_websocket.exceptions.InvalidDataException;
import org.java_websocket.exceptions.LimitExceededException;
import org.java_websocket.framing.Framedata;
import org.java_websocket.handshake.ClientHandshake;
import org.java_websocket.server.DefaultSSLWebSocketServerFactory;
import org.json.JSONException;
import org.json.JSONObject;

import java.net.InetSocketAddress;
import java.nio.ByteBuffer;

import javax.net.ssl.SSLContext;

import it.cpeb.teslaa.helpers.AAMessage;
import it.cpeb.teslaa.helpers.messageprocessors.InputMessage;
import it.cpeb.teslaa.helpers.video.JpegDecoder;
import it.cpeb.teslaa.proto.LocationData;
import it.cpeb.teslaa.proto.NightModeData;
import it.cpeb.teslaa.proto.PointerAction;
import it.cpeb.teslaa.proto.SensorBatch;
import it.cpeb.teslaa.proto.SensorMessageId;
import it.cpeb.teslaa.proto.TouchEvent;


public class PushServer extends MediaSocketServer {


    // WebSocketServer.stop() holds its own monitor while joining the selector.
    // Connection callbacks must never acquire that monitor.
    private final Object connectionLock = new Object();
    private volatile WebSocket connection;
    private boolean touchDown;
    private int touchX, touchY;
    private long touchRevision = -1;
    private final String apiHostname;
    private final java.util.concurrent.atomic.AtomicBoolean firstHandshakeReported = new java.util.concurrent.atomic.AtomicBoolean();
    private final java.util.concurrent.atomic.AtomicBoolean rejectedOriginReported = new java.util.concurrent.atomic.AtomicBoolean();
    private final it.cpeb.teslaa.session.SessionController session = it.cpeb.teslaa.session.SessionRuntime.controller();
    private static final byte[] pong={0,0,0,0,31};
    private static final long BROWSER_HEARTBEAT_TIMEOUT_MS = 10000;
    private static final int MAX_CONTROL_MESSAGE_CHARS = 8192;
    private static final int VIDEO_QUEUE_WARNING = 32;
    private volatile boolean queueWarning;
    private volatile WebSocket overloadedClient;
    private static final long MAX_VIDEO_BACKLOG_BYTES = 32L * 1024 * 1024;
    private static final int MAX_VIDEO_BACKLOG_BUFFERS = 64;

    // Both media servers receive only compact control messages. Until the
    // upstream fragmentation fix is released, enforce aggregate bounds before
    // Java-WebSocket retains the next fragment (CVE-2026-90584).
    static java.util.List<Draft> inboundDrafts() {
        return java.util.Collections.singletonList(new BoundedControlDraft());
    }

    static final class BoundedControlDraft extends Draft_6455 {
        private static final int MAX_FRAGMENTS = 128;
        private static final int MAX_HEADER_BYTES = 14; // RFC 6455 frame header.
        private int fragmentBytes, fragmentCount;

        BoundedControlDraft() {
            super(java.util.Collections.emptyList(), MAX_CONTROL_MESSAGE_CHARS * 4);
        }

        @Override public Draft copyInstance() {
            // The library copies its configured draft for each connection.
            return new BoundedControlDraft();
        }

        @Override public int checkAlloc(int bytes) throws InvalidDataException {
            // The same allocator also stores incomplete frames including headers.
            if (bytes > getMaxFrameSize() + MAX_HEADER_BYTES)
                throw new LimitExceededException("Control frame allocation limit", getMaxFrameSize());
            return super.checkAlloc(bytes);
        }

        @Override public void processFrame(WebSocketImpl socket, Framedata frame) throws InvalidDataException {
            Opcode opcode = frame.getOpcode();
            boolean fragmented = opcode == Opcode.CONTINUOUS
                    || (!frame.isFin() && (opcode == Opcode.TEXT || opcode == Opcode.BINARY));
            if (fragmented) {
                int bytes = frame.getPayloadData().limit();
                if (bytes > getMaxFrameSize() - fragmentBytes || fragmentCount >= MAX_FRAGMENTS)
                    throw new LimitExceededException("Control message fragmentation limit", getMaxFrameSize());
                fragmentBytes += bytes;
                fragmentCount++;
            }
            // Preserve all RFC validation, normal messages and interleaved
            // control frames in the existing library; no alternate parser.
            super.processFrame(socket, frame);
            if (fragmented && frame.isFin()) fragmentBytes = fragmentCount = 0;
        }

        @Override public void reset() {
            super.reset();
            fragmentBytes = fragmentCount = 0;
        }
    }

    public PushServer(InetSocketAddress address, SSLContext sslContext, String apiHostname,
                       java.util.function.Consumer<Exception> startupFailure) {
        super(address, inboundDrafts(), startupFailure);
        this.apiHostname = apiHostname;
        setTcpNoDelay(true);
        this.setWebSocketFactory(new DefaultSSLWebSocketServerFactory(sslContext));
    }


    @Override
    public org.java_websocket.handshake.ServerHandshakeBuilder onWebsocketHandshakeReceivedAsServer(
            WebSocket conn, org.java_websocket.drafts.Draft draft, ClientHandshake request)
            throws org.java_websocket.exceptions.InvalidDataException {
        if (!it.cpeb.teslaa.session.SessionRuntime.active(sessionOwner))
            throw new org.java_websocket.exceptions.InvalidDataException(1008, "Inactive session");
        if (!ResponseServer.authorizedSocket(sessionOwner, apiHostname, request)) {
            if (rejectedOriginReported.compareAndSet(false, true))
                Log.d("WebAA-Video", "BROWSER_WSS_ADMISSION_REJECTED generation=" + sessionOwner);
            throw new org.java_websocket.exceptions.InvalidDataException(1008, "Browser admission rejected");
        }
        if (firstHandshakeReported.compareAndSet(false, true))
            Log.d("WebAA-Video", "BROWSER_WSS_HANDSHAKE generation=" + sessionOwner);
        return super.onWebsocketHandshakeReceivedAsServer(conn, draft, request);
    }

    @Override
    public void onOpen(WebSocket conn, ClientHandshake handshake) {
        // onOpen precedes the first decoded message for this connection.
        // Publish ownership without blocking the socket worker.
        WebSocket previous = null;
        boolean accepted;
        synchronized (connectionLock) {
            accepted = conn.isOpen() && ResponseServer.authorizedSocket(sessionOwner, apiHostname, handshake)
                    && this == it.cpeb.teslaa.TransporterService.surfaceSocket;
            if (accepted) {
                cancelFocusCallbacks();
                browserStream = BrowserStream.WAITING_START;
                previous = connection;
                releaseBrowserTouch();
                connection = conn;
                queueWarning = false;
                inputReported = false;
                lastPerfReportAt = -1;
                overloadedClient = null;
                session.browser(sessionOwner, 1);
                it.cpeb.teslaa.session.SessionRuntime.browserConnected(sessionOwner);
                Log.d("WebAA-Video", "BROWSER_WSS_OPEN generation=" + sessionOwner);
                JpegDecoder.toogleVideoFocus(false);
            }
        }
        // Java-WebSocket invokes onClose under a connection lock. Never close
        // a socket while holding the server ownership monitor.
        if (!accepted) { conn.close(); return; }
        if (previous != null && previous != conn) previous.close();

    }

    @Override
    public void onClose(WebSocket conn, int code, String reason, boolean remote) {
        synchronized (connectionLock) {
            if (connection != conn) return;
            releaseBrowserTouch();
            cancelFocusCallbacks();
            browserStream = BrowserStream.WAITING_START;
            connection = null;
            overloadedClient = null;
            session.browser(sessionOwner, 0);
            if (this != it.cpeb.teslaa.TransporterService.surfaceSocket) return;
            Log.d("WebAA-Video", "BROWSER_WSS_CLOSE generation=" + sessionOwner + " code=" + code + " remote=" + remote
                    + " recovery=" + recoveryLabel(reason));
            JpegDecoder.toogleVideoFocus(false);
        }
    }



    static String recoveryLabel(String reason) {
        if (reason == null || reason.length() > 123) return "unspecified";
        int separator = reason.indexOf(";gap=");
        String label = separator < 0 ? reason : reason.substring(0, separator);
        String known = switch (label) {
            case "webaa:pong_timeout", "webaa:heartbeat_suspended", "webaa:resume_stale",
                 "webaa:decoder_stalled", "webaa:first_frame_timeout", "webaa:decoder_backlog",
                 "webaa:init_timeout", "webaa:worker_recovery", "webaa:heartbeat_expired" -> label;
            default -> "unspecified";
        };
        if (separator < 0 || "unspecified".equals(known)) return known;
        String gap = reason.substring(separator + 5);
        if (!gap.matches("[0-9]{1,8}")) return known;
        int ms = Integer.parseInt(gap);
        return ms <= 10_000_000 ? known + " heartbeatGapMax=" + ms : known;
    }

    private void sendTouch(PointerAction action, int x, int y, long revision) {
        InputMessage.sendBrowserInput(TouchEvent.newBuilder()
                .addPointerData(TouchEvent.Pointer.newBuilder().setX(x).setY(y).setPointerId(0))
                .setAction(action).setActionIndex(0), revision);
    }

    /** Called under connectionLock, before replacing the client or relinquishing focus. */
    private void releaseBrowserTouch() {
        if (!touchDown) return;
        touchDown = false;
        if (session.configReady(sessionOwner, touchRevision)) {
            sendTouch(PointerAction.ACTION_UP, touchX, touchY, touchRevision);
            Log.d("WebAA-Input", "BROWSER_TOUCH_RELEASED generation=" + sessionOwner);
        }
        touchRevision = -1;
    }

    private final Handler handler = new Handler(android.os.Looper.getMainLooper());
    // Deadlines and ownership share the existing connection lock. A callback
    // already dequeued when an old client closes must not affect its successor.
    private long heartbeatAt, reloadAt;
    private enum BrowserStream { WAITING_START, ACTIVE, STOPPED, HEARTBEAT_EXPIRED }
    private BrowserStream browserStream = BrowserStream.WAITING_START;
    private boolean inputReported;
    private long lastPerfReportAt = -1;

    private boolean currentClient(WebSocket client) {
        return client != null && client == connection && client != overloadedClient
                && this == it.cpeb.teslaa.TransporterService.surfaceSocket
                && it.cpeb.teslaa.session.SessionRuntime.active(sessionOwner);
    }

    private void cancelFocusCallbacks() {
        heartbeatAt = reloadAt = 0;
        handler.removeCallbacks(runnable);
        handler.removeCallbacks(reloadVideo);
    }

    private final Runnable reloadVideo = () -> {
        synchronized (connectionLock) {
            if (reloadAt == 0 || android.os.SystemClock.uptimeMillis() < reloadAt) return;
            reloadAt = 0;
            if (currentClient(connection) && hasBrowser()) {
                session.browserVideoSuspended(sessionOwner, false);
                toogleVideoFocus(true);
            }
        }
    };
    private final Runnable runnable = new Runnable() {
        @Override public void run() {
            synchronized (connectionLock) {
                if (heartbeatAt == 0) return;
                if (android.os.SystemClock.uptimeMillis() < heartbeatAt) {
                    // The latest PING extended the deadline. Keep only one callback.
                    handler.removeCallbacks(this);
                    handler.postAtTime(this, heartbeatAt);
                    return;
                }
                heartbeatAt = 0;
                if (currentClient(connection)) {
                    browserStream = BrowserStream.HEARTBEAT_EXPIRED;
                    Log.d("WebAA-Video", "BROWSER_HEARTBEAT_EXPIRED generation=" + sessionOwner);
                    releaseBrowserTouch();
                    session.browserVideoSuspended(sessionOwner, true);
                    toogleVideoFocus(false);
                }
            }
        }
    };

    @Override
    public void onMessage(WebSocket conn, String message) {
        if (!currentClient(conn) || !it.cpeb.teslaa.TransporterService.isRunning) return;

        if (!message.isEmpty() && message.length() <= MAX_CONTROL_MESSAGE_CHARS)
            try {
                JSONObject jsonObj = new JSONObject(message);
                String action = jsonObj.getString("action");
                if (action.equals("START")) {
                    synchronized (connectionLock) {
                        if (!currentClient(conn)) return;
                        cancelFocusCallbacks();
                        browserStream = BrowserStream.ACTIVE;
                        session.browserVideoSuspended(sessionOwner, false);
                        JpegDecoder.toogleVideoFocus(true);
                    }
                    return;
                }


                if ("UP".equals(action) || "DRAG".equals(action) || "DOWN".equals(action)) {
                    synchronized (connectionLock) {
                        if (!currentClient(conn) || browserStream != BrowserStream.ACTIVE || reloadAt != 0) return;
                        long revision = session.projectionRevision();
                        if (!session.configReady(sessionOwner, revision)) return;
                        if (touchDown && touchRevision != revision) releaseBrowserTouch();
                        PointerAction pointer = "UP".equals(action) ? PointerAction.ACTION_UP
                                : "DRAG".equals(action) ? PointerAction.ACTION_MOVED : PointerAction.ACTION_DOWN;
                        if (pointer == PointerAction.ACTION_DOWN ? touchDown : !touchDown) return;
                        int x = jsonObj.optInt("X", -1), y = jsonObj.optInt("Y", -1);
                        it.cpeb.teslaa.helpers.video.DisplaySettings.Snapshot display =
                                it.cpeb.teslaa.helpers.video.DisplaySettings.active();
                        if (display == null || x < 0 || y < 0 || x >= display.codedWidth || y >= display.codedHeight) {
                            // An out-of-bounds UP still terminates the current gesture at
                            // its last valid position; do not leave AA holding DOWN.
                            if (pointer == PointerAction.ACTION_UP) releaseBrowserTouch();
                            return;
                        }
                        if (pointer == PointerAction.ACTION_DOWN) {
                            touchDown = true;
                            touchRevision = revision;
                        } else if (pointer == PointerAction.ACTION_UP) {
                            touchDown = false;
                            touchRevision = -1;
                        }
                        if (touchDown) { touchX = x; touchY = y; }
                        sendTouch(pointer, x, y, revision);
                        if (!inputReported && pointer == PointerAction.ACTION_DOWN) {
                            inputReported = true;
                            String source = jsonObj.optString("input");
                            if (!"touch".equals(source) && !"pointer".equals(source) && !"mouse".equals(source))
                                source = "legacy";
                            Log.d("WebAA-Input", "BROWSER_INPUT_FORWARDED generation=" + sessionOwner + " source=" + source);
                        }
                    }
                    return;
                }
                if (action.equals("GPS")) {
                    synchronized (connectionLock) {
                    if (!currentClient(conn)) return;
                    SensorBatch.Builder sensordata = SensorBatch.newBuilder();
                    LocationData.Builder locationData = LocationData.newBuilder();


                    try {
                        locationData.setAccuracyE3((int) (jsonObj.getDouble("accuracy") * 1000));
                    } catch (JSONException e) {
                    }

                    try {
                        locationData.setLatitudeE7((int) (jsonObj.getDouble("latitude") * 10000000));
                    } catch (JSONException e) {
                    }
                    try {
                        locationData.setLongitudeE7((int) (jsonObj.getDouble("longitude") * 10000000));
                    } catch (JSONException e) {
                    }
                    try {
                        locationData.setAltitudeE2((int) (jsonObj.getDouble("altitude") * 100));
                    } catch (JSONException e) {
                    }
                    try {
                        locationData.setBearingE6((int) (jsonObj.getDouble("heading") * 1000000));
                    } catch (JSONException e) {
                    }
                    try {
                        locationData.setSpeedE3((int) (jsonObj.getDouble("speed") * 100));
                    } catch (JSONException e) {
                    }

                    sensordata.addLocationData(locationData);


                    AAMessage aaMessage = new AAMessage(SENORCHANNEL, FLAG_ALL, SensorMessageId.SENSOR_MESSAGE_BATCH_VALUE, sensordata);
                    EventBus.getDefault().post(aaMessage);
                    }
                    return;
                }
                if (action.equals("NIGHT")) {
                    synchronized (connectionLock) {
                    if (!currentClient(conn)) return;
                    SensorBatch.Builder sensordata = SensorBatch.newBuilder();
                    NightModeData.Builder night = NightModeData.newBuilder();
                    night.setNightMode(jsonObj.getBoolean("value"));
                    sensordata.addNightModeData(night);
                    AAMessage aaMessage = new AAMessage(SENORCHANNEL, FLAG_ALL, SensorMessageId.SENSOR_MESSAGE_BATCH_VALUE, sensordata);
                    EventBus.getDefault().post(aaMessage);
                    }
                    return;
                }
                if (action.equals("STOP")) {
                    synchronized (connectionLock) {
                        if (!currentClient(conn)) return;
                        cancelFocusCallbacks();
                        browserStream = BrowserStream.STOPPED;
                        releaseBrowserTouch();
                        session.browserVideoSuspended(sessionOwner, true);
                        toogleVideoFocus(false);
                    }
                    return;
                }
                if (action.equals("RELOAD")) {
                    synchronized (connectionLock) {
                        if (!currentClient(conn)) return;
                        cancelFocusCallbacks();
                        browserStream = BrowserStream.ACTIVE;
                        releaseBrowserTouch();
                        session.browserVideoSuspended(sessionOwner, true);
                        toogleVideoFocus(false);
                        reloadAt = android.os.SystemClock.uptimeMillis() + 100;
                        handler.postAtTime(reloadVideo, reloadAt);
                    }
                    return;
                }
                if (action.equals("ACK")) {
                    synchronized (connectionLock) {
                        if (!currentClient(conn)) return;
                        AAMessage ack = acknowledgeIfStarted(VIDEOCHANNEL);
                        if (ack == null) return;
                        if (session.firstAck(sessionOwner))
                            Log.d("WebAA-Video", "BROWSER_FIRST_ACK generation=" + sessionOwner);
                        EventBus.getDefault().post(ack);
                    }
                }
                else if (action.equals("PING")) {

                    // Socket send can acquire library locks; keep it outside connectionLock.
                    conn.send(pong);
                    boolean expired;
                    synchronized (connectionLock) {
                        if (!currentClient(conn)) return;
                        reportPerformance(jsonObj.optJSONObject("perf"));
                        // A heartbeat-expired decoder must not be resumed on the old
                        // socket: its AAP media session and queued frames may be stale.
                        if (browserStream != BrowserStream.ACTIVE
                                && browserStream != BrowserStream.HEARTBEAT_EXPIRED) return;
                        expired = browserStream == BrowserStream.HEARTBEAT_EXPIRED;
                        if (!expired) {
                            boolean arm = heartbeatAt == 0;
                            heartbeatAt = android.os.SystemClock.uptimeMillis() + BROWSER_HEARTBEAT_TIMEOUT_MS;
                            if (arm) handler.postAtTime(runnable, heartbeatAt);
                        }
                    }
                    // Only the timed-out peer is closed, outside the ownership lock.
                    // The existing browser recovery fetches current projection geometry.
                    if (expired && conn.isOpen()) conn.close(1012, "webaa:heartbeat_expired");
                }

                else
                {
                    // Ignore unknown actions; do not log arbitrary browser-supplied payloads.
                }


            } catch (JSONException invalid) {
                // Malformed external control messages must not flood logcat.
            }



    }

    // Bounded aggregate diagnostics from the authorized browser only.
    private void reportPerformance(JSONObject report) {
        if (report == null) return;
        long now = android.os.SystemClock.uptimeMillis();
        if (lastPerfReportAt >= 0 && now - lastPerfReportAt < 4500) return;
        String decoder = report.optString("decoder");
        if (!"webcodecs".equals(decoder) && !"broadway".equals(decoder)) return;
        long interval = report.optLong("intervalMs", -1);
        if (interval < 4000 || interval > 60000) return;
        String[] keys = {"received","rendered","decodeMax","renderMax","queueMax",
                "inputMax","rttMax","decodeSum","renderSum","decodeSamples","renderSamples",
                "decodeP50Bound","decodeP95Bound","renderP50Bound","renderP95Bound","inputP50Bound","inputP95Bound",
                "outstandingMax","ackMax","ackP50Bound","ackP95Bound"};
        StringBuilder summary = new StringBuilder("BROWSER_PERF generation=").append(sessionOwner)
                .append(" decoder=").append(decoder).append(" intervalMs=").append(interval);
        for (String key : keys) {
            long value = report.optLong(key, -1);
            if (value < 0 || value > 10000000) return;
            summary.append(' ').append(key).append('=').append(value);
        }
        long heartbeatGap = report.optLong("heartbeatGapMax", -1);
        if (heartbeatGap >= 0 && heartbeatGap <= 10000000)
            summary.append(" heartbeatGapMax=").append(heartbeatGap);
        WebSocket client = connection;
        if (client instanceof org.java_websocket.WebSocketImpl impl)
            summary.append(" serverOutBuffers=").append(impl.outQueue.size());
        lastPerfReportAt = now;
        Log.i("WebAA-Performance", summary.toString());
    }

    @Override
    public void onMessage(WebSocket conn, ByteBuffer message) {
        //    System.out.println("received ByteBuffer from "	+ conn.getRemoteSocketAddress());

    }

    /** Invalidate the old decoder/control peer without stopping this listener. */
    public void disconnectBrowser() {
        WebSocket old;
        synchronized (connectionLock) {
            cancelFocusCallbacks();
            old = connection;
            releaseBrowserTouch();
            browserStream = BrowserStream.WAITING_START;
            connection = null;
            overloadedClient = null;
            session.browser(sessionOwner, 0);
        }
        if (old != null) old.closeConnection(1012, "Projection restarting");
    }

    public boolean hasBrowser() {
        WebSocket client = connection;
        return client != null && client != overloadedClient && client.isOpen();
    }

    /** Shared media backlog check for the library's outbound buffer queue. */
    static boolean backlogExceeded(WebSocket client, int incoming, long maxBytes, int maxBuffers) {
        if (incoming >= maxBytes) return true;
        if (!(client instanceof org.java_websocket.WebSocketImpl impl) || impl.outQueue.isEmpty()) return false;
        if (impl.outQueue.size() >= maxBuffers) return true;
        long queuedBytes = incoming;
        for (ByteBuffer buffer : impl.outQueue) {
            queuedBytes += buffer.remaining();
            if (queuedBytes >= maxBytes) return true;
        }
        return false;
    }

    public void PushToBrowser(byte[] data, int offset, int length) {

        try {
            WebSocket client = connection;
            if (client == null || client == overloadedClient || !client.isOpen()
                    || data == null || offset < 0 || length <= 0 || offset > data.length - length) return;
            if (backlogExceeded(client, length, MAX_VIDEO_BACKLOG_BYTES, MAX_VIDEO_BACKLOG_BUFFERS)) {
                overloadedClient = client;
                Log.w("WebAA-Video", "Closing overloaded browser video stream; generation=" + sessionOwner);
                // Close outside the AAP decoder lock. Never trim individual H.264 frames.
                handler.post(() -> {
                    if (connection == client && overloadedClient == client)
                        client.closeConnection(1011, "Video backlog exceeded");
                });
                return;
            }
            client.send(ByteBuffer.wrap(data, offset, length).slice());
            if (connection == client && session.firstVideo(sessionOwner))
                Log.d("WebAA-Video", "BROWSER_FIRST_VIDEO generation=" + sessionOwner);
            if (!queueWarning && client instanceof org.java_websocket.WebSocketImpl impl
                    && impl.outQueue.size() >= VIDEO_QUEUE_WARNING) {
                queueWarning = true;
                Log.w("WebAA-Video", "Video send queue reached " + impl.outQueue.size()
                        + " buffers; generation=" + sessionOwner);
            }
        } catch (RuntimeException disconnected) {
            // A concurrent disconnect is handled by onClose / the existing heartbeat.
        }

    }


}