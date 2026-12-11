package it.cpeb.teslaa.activities;

import static it.cpeb.teslaa.helpers.Constants.FLAG_ALL;
import static it.cpeb.teslaa.helpers.Constants.MICCHANNEL;
import static it.cpeb.teslaa.helpers.messageprocessors.MicMessage.FREQUENCY;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresPermission;
import org.greenrobot.eventbus.EventBus;
import java.nio.ByteBuffer;
import it.cpeb.teslaa.R;
import it.cpeb.teslaa.helpers.AAMessage;
import it.cpeb.teslaa.session.SessionRuntime;

/** The current AAP generation owns microphone requests and capture resources. */
public class MicActivity extends Activity {
    private static final String TAG = "MicActivity";
    private static final int MIC_PERMISSION = 2;
    private static final long ROUTE_TIMEOUT_MS = 8000;
    private static final String REQUEST = "mic_request";
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    public static volatile boolean micRunning;
    private static MicActivity active;
    // All request ownership and route transitions are confined to the main thread.
    private static long requestedOwner = -1, requestSequence;
    private static Runnable pendingOpen;

    private long owner = -1, request, projection;
    private AudioManager am;
    private volatile AudioRecord audiorecorder;
    private boolean communicationDeviceSet, scoRequested, receiverRegistered, permissionRequested, started, closed;
    private final Runnable routeTimeout = () -> { if (audiorecorder == null) stopRecording(); };

    public static void openForSession(Context context, long generation) {
        Context app = context.getApplicationContext();
        final long revision = SessionRuntime.controller().projectionRevision();
        MAIN.post(() -> {
            if (!SessionRuntime.active(generation) || revision != SessionRuntime.controller().projectionRevision()
                    || SessionRuntime.controller().snapshot().state != it.cpeb.teslaa.session.SessionController.State.RUNNING
                    || requestedOwner == generation) return;
            cancelPendingOpen();
            if (active != null) active.stopRecording();
            requestedOwner = generation;
            long token = ++requestSequence;
            try {
                app.startActivity(new Intent(app, MicActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        .putExtra(SessionRuntime.EXTRA_GENERATION, generation).putExtra(REQUEST, token));
                pendingOpen = () -> {
                    pendingOpen = null;
                    if (requestedOwner == generation && requestSequence == token && active == null)
                        requestedOwner = -1;
                };
                MAIN.postDelayed(pendingOpen, ROUTE_TIMEOUT_MS);
            } catch (RuntimeException unavailable) {
                requestedOwner = -1;
                Log.w(TAG, "Microphone activity unavailable", unavailable);
            }
        });
    }

    private static void cancelPendingOpen() {
        if (pendingOpen != null) MAIN.removeCallbacks(pendingOpen);
        pendingOpen = null;
    }

    public static void stopActive() {
        if (Looper.myLooper() != Looper.getMainLooper()) { MAIN.post(MicActivity::stopActive); return; }
        cancelPendingOpen();
        requestedOwner = -1;
        ++requestSequence;
        if (active != null) active.stopRecording();
    }

    public static void stopForSession(long generation) {
        MAIN.post(() -> {
            if (requestedOwner == generation) stopActive();
        });
    }

    private boolean valid() {
        return !closed && active == this && requestedOwner == owner
                && request == requestSequence && SessionRuntime.active(owner)
                && projection == SessionRuntime.controller().projectionRevision();
    }

    private final BroadcastReceiver receiver = new BroadcastReceiver() {
        @SuppressLint("MissingPermission")
        @Override public void onReceive(Context context, Intent intent) {
            if (valid() && intent.getIntExtra(AudioManager.EXTRA_SCO_AUDIO_STATE, -1)
                    == AudioManager.SCO_AUDIO_STATE_CONNECTED) {
                unregisterSco();
                if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)
                    startRecording(null);
                else stopRecording();
            }
        }
    };

    @Override protected void onCreate(@Nullable Bundle saved) {
        super.onCreate(saved);
        owner = getIntent().getLongExtra(SessionRuntime.EXTRA_GENERATION, -1);
        request = getIntent().getLongExtra(REQUEST, -1);
        projection = SessionRuntime.controller().projectionRevision();
        if (requestedOwner != owner || requestSequence != request || !SessionRuntime.active(owner)) {
            finish(); return;
        }
        cancelPendingOpen();
        if (active != null && active != this) active.stopRecording();
        active = this;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true);
            setTurnScreenOn(true);
        } else {
            getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED
                    | android.view.WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON);
        }
        setContentView(R.layout.mic);
    }

    @Override protected void onResume() {
        super.onResume();
        if (!valid()) { finish(); return; }
        if (started || permissionRequested) return;
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            permissionRequested = true;
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, MIC_PERMISSION);
            return;
        }
        startRoute();
    }

    @Override public void onRequestPermissionsResult(int code, String[] permissions, int[] grants) {
        super.onRequestPermissionsResult(code, permissions, grants);
        if (code != MIC_PERMISSION) return;
        permissionRequested = false;
        if (!valid() || grants.length == 0 || grants[0] != PackageManager.PERMISSION_GRANTED) {
            stopRecording(); return;
        }
        startRoute();
    }

    @SuppressLint("MissingPermission")
    private void startRoute() {
        if (!valid() || started) return;
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            stopRecording(); return;
        }
        started = true;
        am = getSystemService(AudioManager.class);
        if (am == null) { stopRecording(); return; }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                for (AudioDeviceInfo device : am.getAvailableCommunicationDevices()) {
                    if (device.getType() == AudioDeviceInfo.TYPE_BLUETOOTH_SCO) {
                        if (am.setCommunicationDevice(device)) {
                            communicationDeviceSet = true;
                            startRecording(device);
                            return;
                        }
                        break;
                    }
                }
                Log.w(TAG, "Bluetooth communication route unavailable");
                stopRecording();
            } else {
                receiverRegistered = true;
                registerReceiver(receiver, new IntentFilter(AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED));
                scoRequested = true;
                am.startBluetoothSco();
                MAIN.postDelayed(routeTimeout, ROUTE_TIMEOUT_MS);
            }
        } catch (RuntimeException failure) {
            Log.w(TAG, "Microphone route failed", failure);
            stopRecording();
        }
    }

    private void unregisterSco() {
        if (!receiverRegistered) return;
        receiverRegistered = false;
        try { unregisterReceiver(receiver); } catch (IllegalArgumentException ignored) { }
    }

    @RequiresPermission(Manifest.permission.RECORD_AUDIO)
    private void startRecording(AudioDeviceInfo device) {
        if (!valid() || audiorecorder != null) return;
        MAIN.removeCallbacks(routeTimeout);
        int size = AudioRecord.getMinBufferSize(FREQUENCY, AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT);
        if (size <= 0) { stopRecording(); return; }
        try {
            AudioRecord recorder = new AudioRecord.Builder()
                    .setAudioSource(MediaRecorder.AudioSource.UNPROCESSED)
                    .setAudioFormat(new AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(FREQUENCY).setChannelMask(AudioFormat.CHANNEL_IN_MONO).build())
                    .setBufferSizeInBytes(size).build();
            audiorecorder = recorder;
            if (recorder.getState() != AudioRecord.STATE_INITIALIZED) { stopRecording(); return; }
            if (device != null) recorder.setPreferredDevice(device);
            Thread worker = new Thread(() -> record(recorder, size), "WebAA-microphone");
            worker.setPriority(Thread.MIN_PRIORITY);
            worker.start();
        } catch (RuntimeException failure) {
            Log.w(TAG, "Microphone capture failed", failure);
            stopRecording();
        }
    }

    private void record(AudioRecord recorder, int size) {
        try {
            if (audiorecorder != recorder || !SessionRuntime.active(owner)) return;
            recorder.startRecording();
            if (audiorecorder != recorder || !SessionRuntime.active(owner)) return;
            MAIN.post(() -> { if (audiorecorder == recorder && valid()) micRunning = true; });
            byte[] buffer = new byte[size];
            while (audiorecorder == recorder && SessionRuntime.active(owner)) {
                int read = recorder.read(buffer, 0, size);
                if (read < 0) break;
                if (read > 0 && audiorecorder == recorder && SessionRuntime.active(owner)) {
                    ByteBuffer packet = ByteBuffer.allocate(read + 10);
                    packet.putShort((short) 0).putLong(SystemClock.currentThreadTimeMillis()).put(buffer, 0, read);
                    EventBus.getDefault().post(new AAMessage(MICCHANNEL, FLAG_ALL, 0, packet.array()).forProjection(projection));
                }
            }
        } catch (RuntimeException failure) {
            if (audiorecorder == recorder) Log.w(TAG, "Microphone read failed", failure);
        } finally {
            MAIN.post(() -> { if (audiorecorder == recorder) stopRecording(); });
        }
    }

    private void releaseCapture() {
        if (closed) return;
        closed = true;
        MAIN.removeCallbacks(routeTimeout);
        unregisterSco();
        AudioRecord recorder = audiorecorder;
        audiorecorder = null;
        if (recorder != null) {
            try { recorder.stop(); } catch (RuntimeException ignored) { }
            try { recorder.release(); } catch (RuntimeException failure) { Log.w(TAG, "Microphone release failed", failure); }
        }
        if (am != null) {
            try {
                if (communicationDeviceSet && Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
                    am.clearCommunicationDevice();
                else if (scoRequested) am.stopBluetoothSco();
            } catch (RuntimeException failure) { Log.w(TAG, "Microphone route release failed", failure); }
        }
        communicationDeviceSet = scoRequested = false;
        if (active == this) { active = null; micRunning = false; }
        if (requestedOwner == owner && requestSequence == request) requestedOwner = -1;
    }

    private void stopRecording() { releaseCapture(); if (!isFinishing()) finish(); }

    @Override protected void onDestroy() {
        releaseCapture();
        super.onDestroy();
    }
}
