package it.cpeb.teslaa.helpers.streams;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import org.junit.Test;
import static org.junit.Assert.*;

public class InOutStreamTest {
    @Test public void preservesPacketOwnershipAndFirstFragmentHeader() throws Exception {
        byte[] first = {1, 9, 0, 2, 0, 0, 0, 6, 11, 12};
        byte[] second = {2, 3, 0, 1, 42};
        ByteArrayOutputStream source = new ByteArrayOutputStream();
        source.write(first); source.write(second);
        InOutStream stream = new InOutStream(new ByteArrayInputStream(source.toByteArray()), new ByteArrayOutputStream());
        byte[] readFirst = stream.read();
        assertArrayEquals(second, stream.read());
        assertArrayEquals(first, readFirst);
    }

    @Test(expected = IOException.class) public void propagatesWriteFailure() throws Exception {
        java.io.OutputStream failed = new java.io.OutputStream() {
            @Override public void write(int value) throws IOException { throw new IOException("closed"); }
        };
        new InOutStream(new ByteArrayInputStream(new byte[0]), failed).write(new byte[]{1});
    }

    @Test(expected = IOException.class) public void rejectsMissingOutboundPacket() throws Exception {
        new InOutStream(new ByteArrayInputStream(new byte[0]), new ByteArrayOutputStream()).write(null);
    }

    @Test(expected = IOException.class) public void rejectsOversizedPacket() throws Exception {
        new InOutStream(new ByteArrayInputStream(new byte[]{1, 3, (byte)255, (byte)255}), new ByteArrayOutputStream()).read();
    }
}
