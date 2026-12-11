package it.cpeb.teslaa.helpers.messageprocessors;

import static it.cpeb.teslaa.TransporterService.mediaSocket;
import static it.cpeb.teslaa.TransporterService.notificationSocket;
import static it.cpeb.teslaa.helpers.Constants.AUDIO_MEDIA;
import static it.cpeb.teslaa.helpers.Constants.AUDIO_SYSTEM;
import static it.cpeb.teslaa.helpers.Constants.AUDIO_TTS;
import static it.cpeb.teslaa.helpers.Constants.FLAG_ALL;
import static it.cpeb.teslaa.helpers.Constants.VIDEOCHANNEL;



import it.cpeb.teslaa.helpers.AAMessage;
import it.cpeb.teslaa.helpers.video.JpegDecoder;
import it.cpeb.teslaa.proto.Ack;
import it.cpeb.teslaa.proto.Config;
import it.cpeb.teslaa.proto.MediaMessageId;
import it.cpeb.teslaa.proto.Start;


public class MediaMessage {

    private static final int MAX_UNACK = 1;
    // One immutable protobuf per channel/session. Each queued AAMessage
    // still owns its independent serialized payload.
    private static final java.util.concurrent.ConcurrentMap<Byte, Ack> sessionAcks = new java.util.concurrent.ConcurrentHashMap<>();
    private static final Ack UNKNOWN_ACK = createAck(-1);

    private static Ack createAck(int sessionId) {
        return Ack.newBuilder().setSessionId(sessionId).setAck(1).build();
    }

    public static void resetSessions() { sessionAcks.clear(); }
    public static int sessionId(byte channel) { return sessionAcks.getOrDefault(channel, UNKNOWN_ACK).getSessionId(); }

    public static AAMessage acknowledge(byte channel) {
        return ackMessage(channel, sessionAcks.getOrDefault(channel, UNKNOWN_ACK));
    }

    /** Browser ACK before MEDIA_START cannot acknowledge a real media session. */
    public static AAMessage acknowledgeIfStarted(byte channel) {
        Ack ack = sessionAcks.get(channel);
        return ack == null ? null : ackMessage(channel, ack);
    }

    private static AAMessage ackMessage(byte channel, Ack ack) {
        return new AAMessage(channel, FLAG_ALL, MediaMessageId.MEDIA_MESSAGE_ACK_VALUE, ack.toByteArray());
    }


    public static AAMessage mediaResponse(AAMessage received, int i) throws Exception {

        AAMessage resp;
        MediaMessageId msgtype = MediaMessageId.forNumber(received.getMessageID());


        if (msgtype == MediaMessageId.MEDIA_MESSAGE_STOP && received.getFlag() == FLAG_ALL) {
            sessionAcks.remove(received.getChannel());
            // Preserve the video assembler's existing STOP handling below.
            if (received.getChannel() != VIDEOCHANNEL) return null;
        }

        if (msgtype == MediaMessageId.MEDIA_MESSAGE_SETUP && received.getFlag() == FLAG_ALL) //Setup Request
        {

            Config.Builder avresp = Config.newBuilder();
            resp = new AAMessage(received.getChannel(), FLAG_ALL, MediaMessageId.MEDIA_MESSAGE_CONFIG_VALUE);
            avresp.setMaxUnacked(MAX_UNACK);

            avresp.setStatus(Config.Status.STATUS_READY);
            if (received.getChannel() == VIDEOCHANNEL) {
                avresp.setMaxUnacked(it.cpeb.teslaa.session.SessionRuntime.controller().videoAckWindow());
                avresp.addConfigurationIndices(i);
            }
            resp.setData(avresp);
            return resp;
        }
        if (msgtype == MediaMessageId.MEDIA_MESSAGE_START && received.getFlag() == FLAG_ALL) //Start Request
        {
            received.trim();
            Start start = Start.parseFrom(received.getData());
            sessionAcks.put(received.getChannel(), createAck(start.getSessionId()));
            if (received.getChannel() == VIDEOCHANNEL)
                it.cpeb.teslaa.helpers.Log.d("WebAA-Video", "AAP_MEDIA_START generation="
                        + it.cpeb.teslaa.TransporterService.currentSessionOwner());


            return null;
        }
        byte channel = received.getChannel();
        if (channel == AUDIO_MEDIA || channel == AUDIO_SYSTEM || channel == AUDIO_TTS) {
            it.cpeb.teslaa.services.AudioSocket target = channel == AUDIO_MEDIA ? mediaSocket : notificationSocket;
            int offset = msgtype == MediaMessageId.MEDIA_MESSAGE_DATA ? 10 : 2;
            if (target != null) target.PushToBrowser(received.getData(), offset);

            return acknowledge(channel);
        }
        JpegDecoder.buildNal(received.getFlag(), received.getData(), received.getPayload(), msgtype);
        return null;
    }
}
