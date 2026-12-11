package it.cpeb.teslaa.services;


import org.java_websocket.WebSocket;
import org.java_websocket.handshake.ClientHandshake;
import org.java_websocket.server.DefaultSSLWebSocketServerFactory;

import java.net.InetSocketAddress;
import java.nio.ByteBuffer;

import javax.net.ssl.SSLContext;


public class AudioSocket extends MediaSocketServer {


    // WebSocketServer.stop() holds its own monitor while joining the selector.
    // Connection callbacks must never acquire that monitor.
    private final Object connectionLock = new Object();
    private volatile WebSocket connection;
    private final String apiHostname;
    private volatile WebSocket overloadedClient;
    private static final long MAX_AUDIO_BACKLOG_BYTES = 768L * 1024;
    private static final int MAX_AUDIO_BACKLOG_BUFFERS = 128;
    private final android.os.Handler handler = new android.os.Handler(android.os.Looper.getMainLooper());


    public AudioSocket(InetSocketAddress address, SSLContext sslContext, String apiHostname,
                       java.util.function.Consumer<Exception> startupFailure) {
        super(address, PushServer.inboundDrafts(), startupFailure);
        this.apiHostname = apiHostname;
        setTcpNoDelay(true);
        this.setWebSocketFactory(new DefaultSSLWebSocketServerFactory(sslContext));
    }


    @Override
    public org.java_websocket.handshake.ServerHandshakeBuilder onWebsocketHandshakeReceivedAsServer(
            WebSocket conn, org.java_websocket.drafts.Draft draft, ClientHandshake request)
            throws org.java_websocket.exceptions.InvalidDataException {
        if (!ResponseServer.authorizedSocket(sessionOwner, apiHostname, request))
            throw new org.java_websocket.exceptions.InvalidDataException(1008, "Browser origin not allowed");
        return super.onWebsocketHandshakeReceivedAsServer(conn, draft, request);
    }

    @Override
    public void onOpen(WebSocket conn, ClientHandshake handshake) {
        // onOpen precedes the first decoded message for this connection.
        // Publish ownership without blocking the socket worker.
        WebSocket previous = null;
        boolean accepted;
        synchronized (connectionLock) {
            accepted = conn.isOpen() && ResponseServer.authorizedSocket(sessionOwner, apiHostname, handshake);
            if (accepted) {
                previous = connection;
                connection = conn;
                overloadedClient = null;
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
            if (connection == conn) { connection = null; overloadedClient = null; }
        }
    }


    @Override
    public void onMessage(WebSocket conn, String message) {


    }

    @Override
    public void onMessage(WebSocket conn, ByteBuffer message) {



    }

    public void disconnectBrowser() {
        WebSocket old;
        synchronized (connectionLock) {
            old = connection;
            connection = null;
            overloadedClient = null;
        }
        if (old != null) old.closeConnection(1012, "Projection restarting");
    }

    public void PushToBrowser(byte[] data, int offset) {
        WebSocket client = connection;
        if (client == null || client == overloadedClient || !client.isOpen()
                || data == null || offset < 0 || offset >= data.length) return;
        try {
            if (PushServer.backlogExceeded(client, data.length - offset,
                    MAX_AUDIO_BACKLOG_BYTES, MAX_AUDIO_BACKLOG_BUFFERS)) {
                overloadedClient = client;
                handler.post(() -> {
                    if (connection == client && overloadedClient == client)
                        client.closeConnection(1011, "Audio backlog exceeded");
                });
                return;
            }
            client.send(ByteBuffer.wrap(data, offset, data.length - offset).slice());
        } catch (RuntimeException disconnected) {
            // A concurrent browser disconnect must not stop AAP audio acknowledgments.
        }
    }
}
