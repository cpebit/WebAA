package it.cpeb.teslaa.sslhelpers;

import java.io.IOException;
import java.nio.ByteBuffer;

import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLEngineResult;
import javax.net.ssl.SSLEngineResult.HandshakeStatus;
import javax.net.ssl.SSLException;

import it.cpeb.teslaa.helpers.Log;
import it.cpeb.teslaa.helpers.streams.InOutStream;

/** AAP TLS handshake and reusable scratch buffers, owned by the transport. */
public abstract class NioSslPeer {
    private static final int MAX_BUFFER_BYTES = 1024 * 1024;
    private static final int MAX_HANDSHAKE_STEPS = 512;
    protected InOutStream inoutStram;
    ByteBuffer myAppData = ByteBuffer.allocate(4 * 16384);
    ByteBuffer myNetData = ByteBuffer.allocate(4 * 16384);
    ByteBuffer peerAppData = ByteBuffer.allocate(4 * 16384);
    ByteBuffer peerNetData = ByteBuffer.allocate(4 * 16384);

    boolean doHandshake(SSLEngine engine) throws IOException {
        myAppData.clear();
        myAppData.flip(); // Handshake messages carry no application plaintext.
        myNetData.clear();
        peerNetData.clear(); // Write mode: retain incomplete encrypted records.
        boolean needsInput = true;
        HandshakeStatus status = engine.getHandshakeStatus();
        for (int step = 0; step < MAX_HANDSHAKE_STEPS; step++) {
            if (Thread.currentThread().isInterrupted()) throw new IOException("TLS handshake interrupted");
            SSLEngineResult result;
            HandshakeStatus previous = status;
            switch (status) {
                case FINISHED:
                case NOT_HANDSHAKING:
                    Log.i("AAGateWay", "TLS handshake completed");
                    return true;
                case NEED_TASK:
                    Runnable task;
                    boolean ran = false;
                    while ((task = engine.getDelegatedTask()) != null) {
                        task.run();
                        ran = true;
                    }
                    status = engine.getHandshakeStatus();
                    if (!ran && status == previous) throw new SSLException("TLS delegated task made no progress");
                    break;
                case NEED_UNWRAP:
                    if (needsInput || peerNetData.position() == 0) {
                        byte[] frame = inoutStram.read();
                        if (frame.length <= 6) throw new SSLException("Missing AAP TLS handshake payload");
                        int length = frame.length - 6;
                        if (peerNetData.remaining() < length)
                            peerNetData = enlargeBuffer(peerNetData, peerNetData.position() + length);
                        peerNetData.put(frame, 6, length);
                    }
                    needsInput = false;
                    peerNetData.flip();
                    peerAppData.clear();
                    result = engine.unwrap(peerNetData, peerAppData);
                    peerNetData.compact();
                    status = result.getHandshakeStatus();
                    switch (result.getStatus()) {
                        case OK:
                            requireProgress(result, previous);
                            break;
                        case BUFFER_UNDERFLOW:
                            needsInput = true;
                            // The next AAP frame supplies more bytes; never spin on
                            // the same incomplete TLS record or discard its prefix.
                            if (!peerNetData.hasRemaining()
                                    || peerNetData.capacity() < engine.getSession().getPacketBufferSize())
                                peerNetData = enlargePacketBuffer(engine, peerNetData);
                            break;
                        case BUFFER_OVERFLOW:
                            peerAppData = enlargeApplicationBuffer(engine, peerAppData);
                            break;
                        case CLOSED:
                            return false;
                        default:
                            throw new SSLException("Unexpected TLS unwrap status");
                    }
                    break;
                case NEED_WRAP:
                    myNetData.clear();
                    result = engine.wrap(myAppData, myNetData);
                    status = result.getHandshakeStatus();
                    switch (result.getStatus()) {
                        case OK:
                            requireProgress(result, previous);
                            myNetData.flip();
                            while (myNetData.hasRemaining()) {
                                int length = Math.min(myNetData.remaining(), InOutStream.MAX_PACKET_PAYLOAD - 2);
                                byte[] frame = new byte[length + 6];
                                frame[1] = 3;
                                frame[2] = (byte) ((length + 2) >> 8);
                                frame[3] = (byte) (length + 2);
                                frame[5] = 3;
                                myNetData.get(frame, 6, length);
                                inoutStram.write(frame);
                            }
                            break;
                        case BUFFER_OVERFLOW:
                            myNetData = enlargePacketBuffer(engine, myNetData);
                            break;
                        case BUFFER_UNDERFLOW:
                            throw new SSLException("TLS wrap underflow");
                        case CLOSED:
                            return false;
                        default:
                            throw new SSLException("Unexpected TLS wrap status");
                    }
                    break;
                default:
                    throw new SSLException("Unsupported TLS handshake state: " + status);
            }
        }
        throw new SSLException("TLS handshake step limit exceeded");
    }

    static void requireProgress(SSLEngineResult result, HandshakeStatus previous) throws SSLException {
        if (result.bytesConsumed() == 0 && result.bytesProduced() == 0
                && result.getHandshakeStatus() == previous)
            throw new SSLException("TLS handshake made no progress");
    }

    protected ByteBuffer enlargePacketBuffer(SSLEngine engine, ByteBuffer buffer) throws SSLException {
        return enlargeBuffer(buffer, engine.getSession().getPacketBufferSize());
    }

    protected ByteBuffer enlargeApplicationBuffer(SSLEngine engine, ByteBuffer buffer) throws SSLException {
        return enlargeBuffer(buffer, engine.getSession().getApplicationBufferSize());
    }

    /** Grow a write-mode buffer without losing bytes already received. */
    protected ByteBuffer enlargeBuffer(ByteBuffer buffer, int required) throws SSLException {
        long capacity = Math.max((long) required, (long) buffer.capacity() * 2);
        if (capacity > MAX_BUFFER_BYTES) throw new SSLException("TLS buffer limit exceeded");
        ByteBuffer replacement = ByteBuffer.allocate((int) capacity);
        buffer.flip();
        replacement.put(buffer);
        return replacement;
    }
}
