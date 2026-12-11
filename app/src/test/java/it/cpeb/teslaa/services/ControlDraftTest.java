package it.cpeb.teslaa.services;

import java.lang.reflect.Proxy;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.java_websocket.WebSocketImpl;
import org.java_websocket.WebSocketListener;
import org.java_websocket.drafts.Draft_6455;
import org.java_websocket.exceptions.LimitExceededException;
import org.java_websocket.framing.ContinuousFrame;
import org.java_websocket.framing.TextFrame;
import org.junit.Test;
import static org.junit.Assert.*;

public class ControlDraftTest {
    @Test public void encodedServerFrameOwnsPayloadBeforeSourceReuse() throws Exception {
        Draft_6455 d = draft();
        d.setParseMode(org.java_websocket.enums.Role.SERVER);
        byte[] source = {10, 20, 30, 40, 50};
        org.java_websocket.framing.BinaryFrame frame = new org.java_websocket.framing.BinaryFrame();
        frame.setPayload(ByteBuffer.wrap(source, 1, 3).slice());
        ByteBuffer wire = d.createBinaryFrame(frame);
        java.util.Arrays.fill(source, (byte) 0);
        assertEquals(0x82, wire.get() & 0xff);
        assertEquals(3, wire.get() & 0xff);
        assertEquals(20, wire.get() & 0xff);
        assertEquals(30, wire.get() & 0xff);
        assertEquals(40, wire.get() & 0xff);
        assertFalse(wire.hasRemaining());
    }

    private static Draft_6455 draft() {
        return (Draft_6455) PushServer.inboundDrafts().get(0).copyInstance();
    }

    private static TextFrame first(String text) {
        TextFrame frame = new TextFrame();
        frame.setFin(false);
        frame.setPayload(ByteBuffer.wrap(text.getBytes(StandardCharsets.UTF_8)));
        return frame;
    }

    private static ContinuousFrame continuation(byte[] bytes, boolean fin) {
        ContinuousFrame frame = new ContinuousFrame();
        frame.setFin(fin);
        frame.setPayload(ByteBuffer.wrap(bytes));
        return frame;
    }

    @Test public void normalFragmentedControlMessageAndNextMessageWork() throws Exception {
        List<String> messages = new ArrayList<>();
        WebSocketListener listener = (WebSocketListener) Proxy.newProxyInstance(
                WebSocketListener.class.getClassLoader(), new Class<?>[]{WebSocketListener.class},
                (proxy, method, args) -> {
                    if (method.getName().equals("onWebsocketMessage") && args[1] instanceof String)
                        messages.add((String) args[1]);
                    return null;
                });
        Draft_6455 d = draft();
        WebSocketImpl socket = new WebSocketImpl(listener, d);
        for (int i = 0; i < 2; i++) {
            d.processFrame(socket, first("{\"action\":"));
            d.processFrame(socket, continuation("\"PING\"}".getBytes(StandardCharsets.UTF_8), true));
        }
        assertEquals(java.util.Arrays.asList("{\"action\":\"PING\"}", "{\"action\":\"PING\"}"), messages);
    }

    @Test(expected = LimitExceededException.class) public void rejectsAggregateLimitBeforeFinalFragment() throws Exception {
        Draft_6455 d = draft();
        d.processFrame(null, first("x"));
        d.processFrame(null, continuation(new byte[d.getMaxFrameSize()], false));
    }

    @Test(expected = LimitExceededException.class) public void rejectsTooManyEmptyFragments() throws Exception {
        Draft_6455 d = draft();
        d.processFrame(null, first("x"));
        for (int i = 0; i < 128; i++) d.processFrame(null, continuation(new byte[0], false));
    }

    @Test public void allocationLimitPreservesFrameHeaderAndDraftCopies() throws Exception {
        Draft_6455 d = draft();
        assertTrue(d instanceof PushServer.BoundedControlDraft);
        assertEquals(d.getMaxFrameSize() + 14, d.checkAlloc(d.getMaxFrameSize() + 14));
        try {
            d.checkAlloc(d.getMaxFrameSize() + 15);
            fail("Oversized incomplete frame allocation accepted");
        } catch (LimitExceededException expected) {
            assertEquals(d.getMaxFrameSize(), expected.getLimit());
        }
    }
}
