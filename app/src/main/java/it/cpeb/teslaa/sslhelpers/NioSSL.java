package it.cpeb.teslaa.sslhelpers;


import java.io.IOException;
import java.nio.ByteBuffer;

import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLEngineResult;
import javax.net.ssl.SSLException;

import it.cpeb.teslaa.helpers.Log;
import it.cpeb.teslaa.helpers.streams.InOutStream;

public class NioSSL extends NioSslPeer {

    private static final String TAG = "AAGateWay";
    private final SSLEngine engine;
    private final ByteBuffer packetBuffer = ByteBuffer.allocate(16384);


    /**
     * Server is designed to apply an SSL/TLS protocol and listen to an IP address and port.
     *
     * @throws Exception
     */


    public NioSSL(SSLEngine engine, InOutStream stream, boolean client) throws Exception {
        this.engine = engine;
        this.inoutStram = stream;
        engine.setUseClientMode(client);
        engine.beginHandshake();
        Log.d("AAGateWay", "Begin handshake");
        if (!doHandshake(engine)) throw new SSLException("TLS handshake closed before completion");
    }


    public synchronized byte[] decrypt(byte[] encoded_data, int pos, int i) throws IOException {


        if (encoded_data == null || pos < 0 || i < 0 || pos > encoded_data.length - i
                || i > peerNetData.capacity()) throw new SSLException("Invalid AAP TLS payload bounds");
        // The input packet belongs to this synchronous read. View its encrypted
        // payload directly; unwrap does not retain the input after returning.
        ByteBuffer input = ByteBuffer.wrap(encoded_data, pos, i);
        peerAppData.clear();
        while (input.hasRemaining()) {
            SSLEngineResult result = engine.unwrap(input, peerAppData);

            switch (result.getStatus()) {
                case OK:
                    if (result.bytesConsumed() == 0 && result.bytesProduced() == 0)
                        throw new SSLException("TLS unwrap made no progress");
                    break;
                case BUFFER_OVERFLOW:
                    Log.d(TAG, "TLS application buffer overflow");
                    peerAppData = enlargeApplicationBuffer(engine, peerAppData);
                    break;
                case BUFFER_UNDERFLOW:
                    // AAP delivers a complete encrypted packet here; do not spin on unchanged input.
                    throw new SSLException("Incomplete TLS record in AAP packet");
                case CLOSED:
                    Log.d("AA_GATEWAY_SERVER", "Client wants to close connection...");
                    throw new SSLException("TLS peer closed");
                default:
                    throw new IllegalStateException("Invalid SSL status: " + result.getStatus());
            }
        }

        // One owned result, even when the AAP packet contains several TLS records.
        peerAppData.flip();
        byte[] response = new byte[peerAppData.remaining()];
        peerAppData.get(response);
        return response;
    }


    /** Reuse scratch space under the same lock as the TLS engine; returned bytes are independent. */
    public synchronized byte[] formatPacket(byte channel, byte flags, byte[] data, int messageId) throws Exception {
        packetBuffer.clear();
        packetBuffer.put(channel).put(flags);
        encrypt(data, messageId, packetBuffer);
        packetBuffer.flip();
        byte[] result = new byte[packetBuffer.remaining()];
        packetBuffer.get(result);
        return result;
    }

    //Must be synchronized, otherwise SSLENgine might fail on multi-thread.
    public synchronized void encrypt(byte[] message, int messageID, ByteBuffer formated) throws Exception {


        myAppData.clear();
        if (messageID != 0) {
            myAppData.put((byte) (messageID >> 8 & 0xFF));
            myAppData.put((byte) (messageID & 0xFF));
        }
        myAppData.put(message);
        myAppData.flip();
        myNetData.clear();


        SSLEngineResult result = engine.wrap(myAppData, myNetData);


        switch (result.getStatus()) {
            case OK:
                if (myAppData.hasRemaining() || myNetData.position() > formated.remaining() - 2)
                    throw new SSLException("TLS packet exceeds AAP output buffer");
                myNetData.flip();
                int coded = myNetData.remaining();
                formated.put((byte) (coded >> 8 & 0xFF));
                formated.put((byte) (coded & 0xFF));
                formated.put(myNetData.array(), 0, coded);
                break;
            case BUFFER_OVERFLOW:
                throw new SSLException("TLS wrap exceeds AAP output buffer");
            case BUFFER_UNDERFLOW:
                throw new SSLException("Buffer underflow occured after a wrap. I don't think we should ever get here.");
            case CLOSED:
                throw new SSLException("TLS peer closed");
            default:
                throw new IllegalStateException("Invalid SSL status: " + result.getStatus());
        }


    }

}
