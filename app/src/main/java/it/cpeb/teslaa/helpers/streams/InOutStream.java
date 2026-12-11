package it.cpeb.teslaa.helpers.streams;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;


public class InOutStream {

    public static final int MAX_PACKET_PAYLOAD = 16380;
    private final DataInputStream inputStream;
    private final OutputStream outputStream;
    private final byte[] readHeader = new byte[4];


    public InOutStream(InputStream inputStream, OutputStream outputStream) {
        this.inputStream = new DataInputStream(inputStream);
        this.outputStream = outputStream;
    }

    public synchronized void write(byte[] data) throws IOException {
        if (data == null) throw new IOException("Missing outbound AAP packet");
        outputStream.write(data);
        outputStream.flush();
    }

    public byte[] read() throws IOException {

        // Single reader owns the header; each returned packet owns its exact-size array.
        inputStream.readFully(readHeader);
        int length = ((readHeader[2] & 0xff) << 8) | (readHeader[3] & 0xff);
        int extra = readHeader[1] == 9 || readHeader[1] == 1 ? 4 : 0;
        if (length + extra > MAX_PACKET_PAYLOAD) throw new IOException("Invalid AAP packet length");
        byte[] packet = new byte[4 + extra + length];
        System.arraycopy(readHeader, 0, packet, 0, 4);
        inputStream.readFully(packet, 4, extra + length);
        return packet;
    }


}
