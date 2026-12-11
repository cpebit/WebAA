package it.cpeb.teslaa.helpers.video;

import static it.cpeb.teslaa.TransporterService.surfaceSocket;
import static it.cpeb.teslaa.helpers.Constants.FLAG_ALL;
import static it.cpeb.teslaa.helpers.Constants.FLAG_FIRST;
import static it.cpeb.teslaa.helpers.Constants.FLAG_LAST;
import static it.cpeb.teslaa.helpers.Constants.FLAG_MIDDLE;
import static it.cpeb.teslaa.helpers.Constants.VIDEOCHANNEL;

import it.cpeb.teslaa.helpers.Log;


import org.greenrobot.eventbus.EventBus;

import java.io.ByteArrayOutputStream;
import java.io.IOException;

import it.cpeb.teslaa.TransporterService;
import it.cpeb.teslaa.helpers.AAMessage;
import it.cpeb.teslaa.proto.MediaMessageId;
import it.cpeb.teslaa.proto.VideoFocusMode;
import it.cpeb.teslaa.proto.VideoFocusNotification;


public class JpegDecoder {



    private static final int MAX_FRAME_BYTES = 16 * 1024 * 1024;
    private static final int MAX_RETAINED_FRAME_BYTES = 2 * 1024 * 1024;
    // The reader's frame buffer must not hold the video-focus monitor while sending a socket frame.
    private static final Object FRAME_LOCK = new Object();
    private static final FrameBuffer nalUnit = new FrameBuffer();

    private static final class FrameBuffer extends ByteArrayOutputStream {
        void send() {
            // Java-WebSocket 1.6.0 copies the payload into an owned wire buffer
            // synchronously in createBinaryFrame(), before send() returns.
            process(buf, 0, count);
        }
        void discard(boolean release) {
            if ((release || buf.length > MAX_RETAINED_FRAME_BYTES) && buf.length > 32)
                buf = new byte[32];
            reset();
        }
    }
    private static boolean collecting;
    private static boolean videoReady;
    private static it.cpeb.teslaa.services.PushServer pendingFocus;
    private static Boolean hasfocus;

    private static void resetFrame() {
        nalUnit.discard(false);
        collecting = false;
    }

    public static void resetSession() {
        // Never nest the focus and frame monitors.
        synchronized (JpegDecoder.class) {
            pendingFocus = null;
            videoReady = false;
            hasfocus = null;
        }
        synchronized (FRAME_LOCK) {
            nalUnit.discard(true);
            collecting = false;
        }
    }

    private static void process(byte[] data, int offset, int length) {
        it.cpeb.teslaa.services.PushServer socket = surfaceSocket;
        if (socket != null && socket.hasBrowser()) socket.PushToBrowser(data, offset, length);
    }

    static boolean hasAnnexBPrefix(byte[] bytes, int offset) {
        if (bytes == null || offset < 0 || offset > bytes.length - 4
                || bytes[offset] != 0 || bytes[offset + 1] != 0) return false;
        return bytes[offset + 2] == 1 || (bytes.length - offset >= 5
                && bytes[offset + 2] == 0 && bytes[offset + 3] == 1);
    }

    public static void buildNal(byte flag, byte[] decoded, int payload, MediaMessageId msgtype) throws IOException {
        synchronized (FRAME_LOCK) {
            if (decoded == null || surfaceSocket == null || !surfaceSocket.hasBrowser()) {
                nalUnit.discard(true);
                collecting = false;
                return;
            }
            // Keep the upstream framing semantics; do not trust its truncated declared payload.
            if (flag == FLAG_ALL || flag == 127) {
                resetFrame();
                int offset;
                if (flag == 127) offset = 0;
                else if (msgtype == MediaMessageId.MEDIA_MESSAGE_DATA) offset = 10;
                else if (msgtype == MediaMessageId.MEDIA_MESSAGE_CODEC_CONFIG
                        && hasAnnexBPrefix(decoded, 2)) offset = 2;
                else return;
                if (decoded.length >= offset && decoded.length - offset <= MAX_FRAME_BYTES)
                    process(decoded, offset, decoded.length - offset);
                return;
            }
            if (flag == FLAG_FIRST) {
                resetFrame();
                int offset = msgtype == MediaMessageId.MEDIA_MESSAGE_DATA ? 10
                        : msgtype == MediaMessageId.MEDIA_MESSAGE_CODEC_CONFIG ? 2 : -1;
                if (offset < 0 || decoded.length < offset || decoded.length - offset > MAX_FRAME_BYTES) return;
                nalUnit.write(decoded, offset, decoded.length - offset);
                collecting = true;
                return;
            }
            if ((flag != FLAG_MIDDLE && flag != FLAG_LAST) || !collecting
                    || (long) nalUnit.size() + decoded.length > MAX_FRAME_BYTES) {
                resetFrame();
                return;
            }
            nalUnit.write(decoded);
            if (flag == FLAG_LAST) {
                try {
                    nalUnit.send();
                } finally {
                    resetFrame();
                }
            }
        }
    }

    /** Called only after the video CONFIG response has entered the ordered AAP send queue. */
    public static synchronized void videoConfigured() {
        if (!TransporterService.isRunning) return;
        if (!videoReady) Log.d("WebAA-Video", "AAP_VIDEO_CONFIG_QUEUED generation=" + TransporterService.currentSessionOwner());
        videoReady = true;
        if (pendingFocus != null && pendingFocus == surfaceSocket && pendingFocus.hasBrowser())
            toogleVideoFocus(true);
        else pendingFocus = null;
    }

    public static synchronized void toogleVideoFocus(boolean focus) {
        if (!TransporterService.isRunning) { pendingFocus = null; return; }
        // Before CONFIG the writer cannot safely apply a focus change. Native
        // focus cancels a deferred START without publishing an unsent state.
        if (!videoReady || !TransporterService.isConnected) {
            if (focus && pendingFocus != surfaceSocket)
                Log.d("WebAA-Video", "BROWSER_START_DEFERRED generation=" + TransporterService.currentSessionOwner());
            pendingFocus = focus ? surfaceSocket : null;
            return;
        }
        pendingFocus = null;
        if (Boolean.valueOf(focus).equals(hasfocus)) return;
        hasfocus = focus;

        VideoFocusNotification.Builder videofocus = VideoFocusNotification.newBuilder();
        videofocus.setFocus(focus ? VideoFocusMode.VIDEO_FOCUS_PROJECTED : VideoFocusMode.VIDEO_FOCUS_NATIVE);
        videofocus.setUnsolicited(true);
        Log.d("WebAA-Video", "AAP_FOCUS_QUEUED generation=" + TransporterService.currentSessionOwner() + " projected=" + focus);
        AAMessage aa = new AAMessage(VIDEOCHANNEL, FLAG_ALL, MediaMessageId.MEDIA_MESSAGE_VIDEO_FOCUS_NOTIFICATION_VALUE, videofocus);
        EventBus.getDefault().post(aa);


    }


}
