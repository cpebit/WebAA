package it.cpeb.teslaa.helpers.messageprocessors;

import static it.cpeb.teslaa.helpers.Constants.FLAG_ALL;
import static it.cpeb.teslaa.helpers.Constants.MICCHANNEL;

import android.content.Context;
import com.google.protobuf.InvalidProtocolBufferException;
import it.cpeb.teslaa.TransporterService;
import it.cpeb.teslaa.activities.MicActivity;
import it.cpeb.teslaa.helpers.AAMessage;
import it.cpeb.teslaa.proto.MediaMessageId;
import it.cpeb.teslaa.proto.MicrophoneRequest;
import it.cpeb.teslaa.proto.MicrophoneResponse;
import it.cpeb.teslaa.session.SessionRuntime;

public class MicMessage {
    public static final int FREQUENCY = 16000;
    private final Context context;

    public MicMessage(Context context) { this.context = context; }

    public AAMessage processMessage(AAMessage received) throws InvalidProtocolBufferException {
        if (received.getMessageID() != MediaMessageId.MEDIA_MESSAGE_MICROPHONE_REQUEST_VALUE) return null;
        received.trim();
        MicrophoneRequest request = MicrophoneRequest.parseFrom(received.getData());
        long owner = TransporterService.currentSessionOwner();
        if (!SessionRuntime.active(owner)) return null;
        if (!request.getOpen()) {
            MicActivity.stopForSession(owner);
            return null;
        }
        MicActivity.openForSession(context, owner);
        return new AAMessage(MICCHANNEL, FLAG_ALL, MediaMessageId.MEDIA_MESSAGE_MICROPHONE_RESPONSE_VALUE,
                MicrophoneResponse.newBuilder().setSessionId(0).setStatus(0));
    }
}
