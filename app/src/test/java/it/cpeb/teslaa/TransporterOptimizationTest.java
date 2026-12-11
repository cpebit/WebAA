package it.cpeb.teslaa;

import android.net.Network;
import android.os.Parcel;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import it.cpeb.teslaa.helpers.AAMessage;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 36, application = android.app.Application.class)
public class TransporterOptimizationTest {
    @Test public void journalExportKeepsSnapshotWhenFilesRotateAndAppend() throws Exception {
        android.content.Context context = org.robolectric.RuntimeEnvironment.getApplication();
        java.io.File current = new java.io.File(context.getFilesDir(), it.cpeb.teslaa.helpers.Constants.filename);
        java.io.File previous = new java.io.File(current.getParentFile(), current.getName() + ".previous");
        java.nio.file.Files.write(previous.toPath(), "older\n".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        java.nio.file.Files.write(current.toPath(), "current\n".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
        try {
            java.io.OutputStream rotateDuringExport = new java.io.OutputStream() {
                private boolean changed;
                @Override public void write(int value) { bytes.write(value); }
                @Override public void write(byte[] data, int offset, int count) throws java.io.IOException {
                    if (!changed) {
                        changed = true;
                        assertFalse(Thread.holdsLock(it.cpeb.teslaa.helpers.Log.class));
                        java.nio.file.Files.write(current.toPath(), "late\n".getBytes(java.nio.charset.StandardCharsets.UTF_8),
                                java.nio.file.StandardOpenOption.APPEND);
                        java.nio.file.Files.move(current.toPath(), previous.toPath(),
                                java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                        java.nio.file.Files.write(current.toPath(), "new\n".getBytes(java.nio.charset.StandardCharsets.UTF_8));
                    }
                    bytes.write(data, offset, count);
                }
            };
            it.cpeb.teslaa.helpers.Log.export(context, rotateDuringExport, "report");
            assertEquals("report\n\n--- WebAA journal ---\nolder\ncurrent\n", bytes.toString("UTF-8"));
        } finally {
            java.nio.file.Files.deleteIfExists(current.toPath());
            java.nio.file.Files.deleteIfExists(previous.toPath());
        }
    }

    @Test public void foregroundProjectionUsesConnectedDeviceType() throws Exception {
        android.content.Context context = org.robolectric.RuntimeEnvironment.getApplication();
        android.content.pm.ServiceInfo service = context.getPackageManager().getServiceInfo(
                new android.content.ComponentName(context, TransporterService.class), 0);
        assertEquals(android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
                service.getForegroundServiceType());
    }

    @Test public void legacyNetworkHintRoundTripsWithoutMockito() {
        Network hint = TransporterService.legacyNetworkHint();
        assertNotNull(hint);
        Parcel p = Parcel.obtain();
        try {
            hint.writeToParcel(p,0);
            p.setDataPosition(0);
            assertEquals(99999,p.readInt());
        } finally { p.recycle(); }
    }

    @Test public void pendingMoveCanBeReplacedOnlyBeforeTheWriterTakesIt() {
        AAMessage old = new AAMessage((byte)1,(byte)3,32769);
        AAMessage next = new AAMessage((byte)1,(byte)3,32769);
        TransporterService.PendingMove slot = new TransporterService.PendingMove(7,old,10);
        assertTrue(slot.replace(next,20));
        TransporterService.PendingMove.Move move = slot.take();
        assertSame(next,move.message());
        assertEquals(20,move.queuedAt());
        assertFalse(slot.replace(old,30));
        assertNull(slot.take());
    }
}
