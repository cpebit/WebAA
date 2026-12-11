package it.cpeb.teslaa.helpers.messageprocessors;

import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import it.cpeb.teslaa.helpers.AAMessage;
import it.cpeb.teslaa.proto.Ack;
import it.cpeb.teslaa.proto.MediaMessageId;
import it.cpeb.teslaa.proto.Start;
import static it.cpeb.teslaa.helpers.Constants.*;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 36, application = android.app.Application.class)
public class MediaAcknowledgmentTest {
    @After public void clear() { MediaMessage.resetSessions(); }

    private static void start(byte channel, int id) throws Exception {
        byte[] payload = Start.newBuilder().setSessionId(id).setConfigurationIndex(0).build().toByteArray();
        byte[] received = new byte[payload.length + 2];
        System.arraycopy(payload, 0, received, 2, payload.length);
        MediaMessage.mediaResponse(new AAMessage(channel, FLAG_ALL,
                MediaMessageId.MEDIA_MESSAGE_START_VALUE, received), 0);
    }

    @Test public void liteBuilderKeepsExactProto2WireFormat() throws Exception {
        AAMessage packet = new AAMessage(VIDEOCHANNEL, FLAG_ALL,
                MediaMessageId.MEDIA_MESSAGE_ACK_VALUE, Ack.newBuilder().setSessionId(7).setAck(1));
        byte[] expected = {8, 7, 16, 1};
        assertArrayEquals(expected, packet.getData());
        assertArrayEquals(expected, Ack.parseFrom(expected).toByteArray());
        assertFalse(Ack.newBuilder().setAck(1).buildPartial().isInitialized());
        assertEquals(7, Ack.parseFrom(packet.getData()).getSessionId());
    }

    @Test public void browserAckRequiresMediaStartAndUsesExistingWireFormat() throws Exception {
        assertNull(MediaMessage.acknowledgeIfStarted(VIDEOCHANNEL));
        start(VIDEOCHANNEL, 7);
        assertArrayEquals(new byte[]{8, 7, 16, 1}, MediaMessage.acknowledgeIfStarted(VIDEOCHANNEL).getData());
        MediaMessage.resetSessions();
        assertNull(MediaMessage.acknowledgeIfStarted(VIDEOCHANNEL));
    }

    @Test public void stoppedMediaChannelCannotAcknowledgeUntilNextStart() throws Exception {
        start(VIDEOCHANNEL, 7);
        start(AUDIO_MEDIA, 19);
        MediaMessage.mediaResponse(new AAMessage(VIDEOCHANNEL, FLAG_ALL,
                MediaMessageId.MEDIA_MESSAGE_STOP_VALUE, new byte[2]), 0);
        assertNull(MediaMessage.acknowledgeIfStarted(VIDEOCHANNEL));
        assertEquals(19, MediaMessage.sessionId(AUDIO_MEDIA));
        start(VIDEOCHANNEL, 8);
        assertEquals(8, Ack.parseFrom(MediaMessage.acknowledgeIfStarted(VIDEOCHANNEL).getData()).getSessionId());
        MediaMessage.mediaResponse(new AAMessage(AUDIO_MEDIA, FLAG_ALL,
                MediaMessageId.MEDIA_MESSAGE_STOP_VALUE, new byte[2]), 0);
        assertNull(MediaMessage.acknowledgeIfStarted(AUDIO_MEDIA));
        assertEquals(8, MediaMessage.sessionId(VIDEOCHANNEL));
    }

    @Test public void separateChannelsAndReplacementSessionsKeepExactAckPayload() throws Exception {
        start(VIDEOCHANNEL, 7);
        start(AUDIO_MEDIA, 19);
        AAMessage old = MediaMessage.acknowledge(VIDEOCHANNEL);
        AAMessage next = MediaMessage.acknowledge(VIDEOCHANNEL);
        assertNotSame(old, next);
        assertNotSame(old.getData(), next.getData());
        assertEquals(7, Ack.parseFrom(old.getData()).getSessionId());
        assertEquals(1, Ack.parseFrom(old.getData()).getAck());
        assertEquals(19, Ack.parseFrom(MediaMessage.acknowledge(AUDIO_MEDIA).getData()).getSessionId());
        start(VIDEOCHANNEL, 8);
        assertEquals(8, Ack.parseFrom(MediaMessage.acknowledge(VIDEOCHANNEL).getData()).getSessionId());
        assertEquals(7, Ack.parseFrom(old.getData()).getSessionId());
        MediaMessage.resetSessions();
        assertEquals(-1, Ack.parseFrom(MediaMessage.acknowledge(VIDEOCHANNEL).getData()).getSessionId());
    }
}
