package it.cpeb.teslaa;

import android.Manifest;
import android.bluetooth.BluetoothA2dp;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothHeadset;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import androidx.core.content.ContextCompat;
import androidx.preference.PreferenceManager;
import it.cpeb.teslaa.helpers.video.DisplaySettings;
import it.cpeb.teslaa.session.SessionController;
import it.cpeb.teslaa.session.SessionRuntime;
import java.util.HashSet;
import java.util.Set;
import java.util.function.Consumer;

/** Selected car identity, Bluetooth reconnect and start-only display-profile admission. */
public class WifiReceiver extends BroadcastReceiver {
    public static final String ACTION_EXIT = "it.cpeb.teslaa.exit";
    private static final long DISCONNECT_GRACE_MS = 6500L;
    private static final long LAUNCH_DEBOUNCE_MS = 2000L;
    private static final long PROFILE_QUERY_TIMEOUT_MS = 900L;
    private static final long PROFILE_SETTLE_MS = 500L;
    private static final long ACL_HINT_MAX_MS = 30_000L;
    private static final String KEY_OWNER = "webaa_car_owner";
    private static final String KEY_STATE = "webaa_car_state";
    private static final String KEY_EVIDENCE = "webaa_car_evidence";
    private static final String KEY_NAME = "webaa_car_name";
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    // Live observations are process-local; never treat a saved MAC address as proof of connection.
    private static final java.util.Map<String, Long> classicAcl = new java.util.HashMap<>();
    private static String activeCar;
    private static String manuallyStoppedCar;
    private static String disconnectingCar;
    private static Runnable disconnectCheck;
    // The launcher token lifetime belongs to SessionRuntime; this timestamp
    // only debounces repeated Bluetooth events before preparation starts.
    private static long lastLaunch = -1L;
    private static String lastLaunchedCar;
    private static int resolutionToken;
    private static int disconnectToken;
    private static int eventToken;
    private static boolean resolvingStart;
    private static boolean activeProfileVerified;
    private static long recheckGeneration = -1;
    private static boolean recheckPosted;

    private static Set<String> selected(SharedPreferences prefs) {
        Set<String> stored = prefs.getStringSet("selected_bluetooth_devices", java.util.Collections.emptySet());
        return stored == null ? java.util.Collections.emptySet() : new HashSet<>(stored);
    }

    private static boolean followsCar(SharedPreferences prefs) {
        return prefs.getBoolean(it.cpeb.teslaa.services.BrowserTrust.ENABLED, false)
                || prefs.getBoolean("display_follow_car", true);
    }

    private static SharedPreferences preferences(Context context) {
        return PreferenceManager.getDefaultSharedPreferences(context);
    }

    private static boolean permission(Context context) {
        return Build.VERSION.SDK_INT < 31 || ContextCompat.checkSelfPermission(context,
            Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED;
    }

    @Override public void onReceive(Context context, Intent intent) {
        if (intent == null || intent.getAction() == null || !permission(context)) return;
        Context app = context.getApplicationContext();
        SharedPreferences prefs = preferences(app);
        String action = intent.getAction();
        if (BluetoothAdapter.ACTION_STATE_CHANGED.equals(action)) {
            if (intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1) == BluetoothAdapter.STATE_OFF) {
                eventToken++;
                classicAcl.clear();
                recheckGeneration = -1;
                if (activeCar != null) {
                    cancelPendingDisconnect(activeCar);
                    confirmedDisconnect(app, prefs, activeCar);
                }
                manuallyStoppedCar = null;
                recheckGeneration = -1;
                SessionRuntime.cancelPendingLaunch(app);
            }
            return;
        }
        BluetoothDevice device;
        String address;
        try {
            device = Build.VERSION.SDK_INT >= 33
                ? intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice.class)
                : intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
            if (device == null) return;
            address = device.getAddress();
        } catch (RuntimeException invalid) { return; }
        Set<String> allowed = selected(prefs);
        if (!allowed.contains(address) && !address.equals(activeCar)) return;
        boolean profile = BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED.equals(action)
                || BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED.equals(action);
        boolean aggregate = BluetoothAdapter.ACTION_CONNECTION_STATE_CHANGED.equals(action);
        boolean acl = BluetoothDevice.ACTION_ACL_CONNECTED.equals(action)
                || BluetoothDevice.ACTION_ACL_DISCONNECTED.equals(action);
        if (!profile && !aggregate && !acl) return;
        boolean connected;
        if (acl) {
            int transport = intent.getIntExtra(BluetoothDevice.EXTRA_TRANSPORT, BluetoothDevice.TRANSPORT_AUTO);
            // Tesla's BLE phone key is not evidence of a classical audio connection.
            if (transport == BluetoothDevice.TRANSPORT_LE) return;
            connected = BluetoothDevice.ACTION_ACL_CONNECTED.equals(action);
            if (!connected) classicAcl.remove(address);
            else if (transport == BluetoothDevice.TRANSPORT_BREDR)
                classicAcl.put(address, SystemClock.elapsedRealtime());
        } else {
            int state = intent.getIntExtra(profile ? BluetoothProfile.EXTRA_STATE
                    : BluetoothAdapter.EXTRA_CONNECTION_STATE, -1);
            if (state != BluetoothProfile.STATE_CONNECTED && state != BluetoothProfile.STATE_DISCONNECTED) return;
            connected = state == BluetoothProfile.STATE_CONNECTED;
        }
        final int token = ++eventToken;
        if (!connected && address.equals(activeCar)) {
            disconnect(app, prefs, address);
        }
        if (connected && address.equals(activeCar) && profile) cancelPendingDisconnect(address);
        // Query real profiles for all relevant transitions, including an old
        // car leaving while another selected car is already connected.
        // Never promote the adapter-wide broadcast into per-car evidence.
        SessionController.Snapshot state = SessionRuntime.controller().snapshot();
        if (resolvingStart) return;
        // Query a different selected car even while the old profile is active.
        if (state.active() && activeCar != null && address.equals(activeCar)
                && !it.cpeb.teslaa.services.BrowserTrust.waitingForCar(state.generation)) return;
        if (connected && (state.state == SessionController.State.STOPPING
                || (state.cleanupRequired && state.state == SessionController.State.ERROR)
                || SessionRuntime.shutdownPending(state.generation))) {
            recheckGeneration = state.generation;
            return;
        }
        PendingResult pending = goAsync();
        resolveProfiles(app, allowed, true, () -> token == eventToken && !resolvingStart,
                devices -> {
                    try {
                        if (token != eventToken || resolvingStart || !permission(app)) return;
                        Set<String> current = selected(prefs);
                        if (!current.equals(allowed)) return;
                        String matched = matchCar(current, devices, freshAcl(), requiresVerifiedProfile(prefs));
                        if (matched == null) {
                            if (!SessionRuntime.controller().snapshot().active()) {
                                // No new launch on an empty, ambiguous or unavailable observation.
                                if (devices != null) {
                                    SessionRuntime.cancelPendingLaunch(app);
                                    if (activeCar != null && !activeCar.equals(disconnectingCar))
                                        clearCar(prefs, "no_unique_car", "PROFILE_QUERY");
                                }
                                note(prefs, devices == null ? "unverified" : "no_unique_car", "PROFILE_QUERY");
                            }
                            return;
                        }
                        boolean verified = devices != null && devices.contains(matched);
                        if (!canAdmitEvent(connected, address, matched, verified)) return;
                        connect(app, prefs, matched, verified, verified ? "PROFILE_QUERY" : "ACL_RECENT");
                    } finally {
                        pending.finish();
                    }
                });
    }

    private static boolean trusted(SharedPreferences prefs) {
        return prefs.getBoolean(it.cpeb.teslaa.services.BrowserTrust.ENABLED, false);
    }

    private static boolean requiresVerifiedProfile(SharedPreferences prefs) {
        return trusted(prefs) || it.cpeb.teslaa.services.BrowserTrust.required(
                SessionRuntime.controller().snapshot().generation);
    }

    private static Set<String> freshAcl() {
        long now = SystemClock.elapsedRealtime();
        classicAcl.entrySet().removeIf(e -> now - e.getValue() > ACL_HINT_MAX_MS);
        return new HashSet<>(classicAcl.keySet());
    }

    /** No saved MAC, BLE event or aggregate adapter status proves identity.
     * A recent classic ACL can preserve single-car compatibility, never trust. */
    static String matchCar(Set<String> allowed, Set<String> profiles, Set<String> acl, boolean trusted) {
        String match = DisplaySettings.selectConnectedCar(allowed, profiles, null);
        if (match != null) return match;
        if (trusted || allowed.size() != 1) return null;
        return DisplaySettings.selectConnectedCar(allowed, acl, null);
    }

    /** A disconnect is never a new start trigger for the departing car. */
    static boolean canAdmitEvent(boolean connected, String eventCar, String matched, boolean verified) {
        return matched != null && (connected || (verified && !matched.equals(eventCar)));
    }

    private static boolean bonded(Context context, String address) {
        if (!permission(context)) return false;
        try {
            BluetoothManager manager = context.getSystemService(BluetoothManager.class);
            BluetoothAdapter adapter = manager == null ? null : manager.getAdapter();
            return adapter != null && adapter.isEnabled() && BluetoothAdapter.checkBluetoothAddress(address)
                    && adapter.getRemoteDevice(address).getBondState() == BluetoothDevice.BOND_BONDED;
        } catch (SecurityException permissionRevoked) {
            return false;
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    private static void note(SharedPreferences prefs, String status, String evidence) {
        prefs.edit().putString(KEY_STATE, status).putString(KEY_EVIDENCE, evidence).apply();
    }

    private static void applyCar(Context context, SharedPreferences prefs, String car, String evidence) {
        activeCar = car;
        String label = car;
        try {
            BluetoothManager manager = context.getSystemService(BluetoothManager.class);
            BluetoothAdapter adapter = manager == null ? null : manager.getAdapter();
            BluetoothDevice selected = adapter == null ? null : adapter.getRemoteDevice(car);
            if (selected != null && (Build.VERSION.SDK_INT < 31 ||
                    ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT)
                        == PackageManager.PERMISSION_GRANTED)) {
                String name = selected.getName();
                if (name != null && !name.trim().isEmpty())
                    label = name.trim() + " (" + car.substring(Math.max(0, car.length() - 5)) + ")";
            }
        } catch (SecurityException permissionRevoked) {
            // A revoked Nearby Devices permission must never break Start.
        } catch (RuntimeException unavailable) { /* MAC is an unambiguous fallback. */ }
        SharedPreferences.Editor edit = prefs.edit().putString(KEY_OWNER, car)
            .putString(KEY_NAME, label).putString(KEY_STATE, "connected")
            .putString(KEY_EVIDENCE, evidence);
        if (followsCar(prefs))
            edit.putString("display_profile", car);
        edit.apply();
    }

    /** Read on the main thread after prepareForStart resolved actual connection evidence. */
    public static String matchedCarForSession(Context context) {
        return activeCar != null && permission(context) && selected(preferences(context)).contains(activeCar)
                && bonded(context, activeCar) && (!trusted(preferences(context)) || activeProfileVerified)
                ? activeCar : null;
    }

    /** A new explicit/prepared launch supersedes any queued Bluetooth handoff. */
    public static void cancelHandoff() {
        recheckGeneration = -1;
        eventToken++;
    }

    /** Keep a user Stop authoritative until a real car disconnect + new connection. */
    public static void userStopped() {
        manuallyStoppedCar = activeCar;
        cancelHandoff();
    }

    private static void cancelPendingDisconnect(String address) {
        if (address.equals(disconnectingCar)) {
            // Invalidate both the grace check and an already-running profile probe.
            disconnectToken++;
            if (disconnectCheck != null) MAIN.removeCallbacks(disconnectCheck);
            disconnectCheck = null;
            disconnectingCar = null;
        }
    }

    private static void connect(Context app, SharedPreferences prefs, String address,
                                boolean profileVerified, String evidence) {
        if (!selected(prefs).contains(address) || !bonded(app, address)) return;
        SessionController controller = SessionRuntime.controller();
        synchronized (controller) {
            SessionController.Snapshot current = controller.snapshot();
            if (current.state == SessionController.State.STOPPING || current.restartPending
                    || (current.state == SessionController.State.ERROR && current.cleanupRequired)
                    || SessionRuntime.shutdownPending(current.generation)) {
                if (profileVerified && !address.equals(manuallyStoppedCar)) recheckGeneration = current.generation;
                return;
            }
            if (current.active()) {
                if (address.equals(activeCar)) {
                    if (profileVerified) {
                        activeProfileVerified = true;
                        if (current.state == SessionController.State.STARTING && current.browserHttpAt < 0)
                            it.cpeb.teslaa.services.BrowserTrust.bindPendingCar(current.generation, address);
                    }
                    cancelPendingDisconnect(address);
                    return;
                }
                if (canHandoff(activeCar, address, profileVerified)) {
                    // Unique live profile; never mutate old trust or geometry.
                    it.cpeb.teslaa.helpers.Log.i("WebAA-BT", "CAR_HANDOFF generation=" + current.generation);
                    confirmedDisconnect(app, prefs, activeCar);
                    return;
                }
                if (activeCar != null || !profileVerified
                        || current.state != SessionController.State.STARTING
                        || (current.stage != SessionController.Stage.WAITING_BROWSER
                            && current.stage != SessionController.Stage.CREDENTIALS
                            && current.stage != SessionController.Stage.PREPARING)
                        || current.browserHttpAt >= 0) return;
                // Before the first authorized HTTP request, fill an unassigned
                // identity. Both the profile and trust binding are immutable afterwards.
                if (it.cpeb.teslaa.services.BrowserTrust.required(current.generation)
                        && !it.cpeb.teslaa.services.BrowserTrust.bindPendingCar(current.generation, address)) return;
                activeProfileVerified = true;
                applyCar(app, prefs, address, "PROFILE_LATE");
                if (followsCar(prefs) || it.cpeb.teslaa.services.BrowserTrust.required(current.generation)) {
                    prefs.edit().putString("display_profile", address).apply();
                    DisplaySettings.refreshPendingProfile(prefs);
                }
                it.cpeb.teslaa.helpers.Log.i("WebAA-BT", "CAR_LATE_PROFILE generation=" + current.generation);
                return;
            }
            if (current.cleanupRequired) return;
            if (activeCar != null && !activeCar.equals(address)) cancelPendingDisconnect(activeCar);
            if (profileVerified && manuallyStoppedCar != null && !manuallyStoppedCar.equals(address))
                manuallyStoppedCar = null;
            activeProfileVerified = profileVerified;
            applyCar(app, prefs, address, evidence);
            if (address.equals(manuallyStoppedCar)) {
                note(prefs, "manual_stop", evidence);
                return;
            }
            long now = SystemClock.elapsedRealtime();
            if (address.equals(lastLaunchedCar) && SessionRuntime.hasPendingLaunch()) return;
            if (address.equals(lastLaunchedCar) && lastLaunch >= 0 && now - lastLaunch < LAUNCH_DEBOUNCE_MS) return;
            lastLaunch = now;
            lastLaunchedCar = address;
            SessionRuntime.openLauncher(app, true);
        }
    }

    private static void disconnect(Context app, SharedPreferences prefs, String address) {
        if (!address.equals(activeCar)) return;
        cancelPendingDisconnect(address);
        disconnectingCar = address;
        int token = ++disconnectToken;
        long generation = SessionRuntime.controller().snapshot().generation;
        note(prefs, "disconnect_grace", "BLUETOOTH");
        disconnectCheck = () -> {
            if (token != disconnectToken || !address.equals(disconnectingCar) || !address.equals(activeCar)) return;
            disconnectCheck = null;
            resolveProfiles(app, selected(prefs), false,
                    () -> token == disconnectToken && address.equals(disconnectingCar),
                    connected -> {
                if (token != disconnectToken || !address.equals(disconnectingCar)
                        || !address.equals(activeCar)) return;
                disconnectingCar = null;
                if (SessionRuntime.controller().snapshot().generation != generation) return;
                if (connected == null) {
                    note(prefs, "disconnect_unverified", "PROFILE_UNAVAILABLE");
                    return;
                }
                if (connected.contains(address) || freshAcl().contains(address)) {
                    note(prefs, "connected", "PROFILE_RECHECK");
                    return;
                }
                confirmedDisconnect(app, prefs, address);
            });
        };
        MAIN.postDelayed(disconnectCheck, DISCONNECT_GRACE_MS);
    }

    private static void confirmedDisconnect(Context app, SharedPreferences prefs, String address) {
        if (!address.equals(activeCar)) return;
        cancelPendingDisconnect(address);
        activeCar = null;
        activeProfileVerified = false;
        eventToken++;
        if (address.equals(manuallyStoppedCar)) manuallyStoppedCar = null;
        prefs.edit().remove(KEY_OWNER).remove(KEY_NAME).putString(KEY_STATE, "disconnected")
                .putString(KEY_EVIDENCE, "PROFILE_RECHECK").apply();
        SessionRuntime.cancelPendingLaunch(app);
        SessionController.Snapshot state = SessionRuntime.controller().snapshot();
        recheckGeneration = state.generation;
        if (state.state == SessionController.State.STARTING || state.state == SessionController.State.RUNNING
                || state.state == SessionController.State.READY
                || state.state == SessionController.State.AA_ACTION_REQUIRED
                || state.state == SessionController.State.HOTSPOT_ACTION_REQUIRED)
            SessionRuntime.stopFromCarDisconnect(app);
        shutdownProgress(app, state.generation);
    }

    static boolean canHandoff(String oldCar, String newCar, boolean verified) {
        return verified && oldCar != null && newCar != null && !oldCar.equals(newCar);
    }

    static boolean canRecheck(SessionController.Snapshot state, long owner, boolean pending) {
        return state.generation == owner && !state.active() && !state.restartPending && !pending
                && (state.state == SessionController.State.IDLE || state.state == SessionController.State.ERROR);
    }

    /** Completion signals are coalesced. Re-query live profiles instead of
     * replaying an old event or retaining a stale Start authorization. */
    public static void shutdownProgress(Context context, long owner) {
        Context app = context.getApplicationContext();
        if (Looper.myLooper() != Looper.getMainLooper()) {
            MAIN.post(() -> shutdownProgress(app, owner));
            return;
        }
        if (recheckGeneration != owner || recheckPosted) return;
        recheckPosted = true;
        MAIN.post(() -> {
            recheckPosted = false;
            long pending = recheckGeneration;
            SessionController.Snapshot state = SessionRuntime.controller().snapshot();
            if (pending < 0 || !canRecheck(state, pending, SessionRuntime.shutdownPending(pending))) return;
            recheckGeneration = -1;
            SharedPreferences prefs = preferences(app);
            Set<String> allowed = selected(prefs);
            if (resolvingStart || SessionRuntime.hasPendingLaunch() || !permission(app) || allowed.isEmpty()) return;
            int token = ++eventToken;
            java.util.function.BooleanSupplier valid = () -> token == eventToken && !resolvingStart
                    && canRecheck(SessionRuntime.controller().snapshot(), pending, SessionRuntime.shutdownPending(pending));
            resolveProfiles(app, allowed, false, valid, devices -> {
                if (!valid.getAsBoolean() || !permission(app) || !allowed.equals(selected(prefs))) return;
                String matched = matchCar(allowed, devices, java.util.Collections.emptySet(), true);
                if (matched == null || matched.equals(manuallyStoppedCar)) return;
                it.cpeb.teslaa.helpers.Log.i("WebAA-BT", "CAR_AFTER_STOP generation=" + pending);
                connect(app, prefs, matched, true, "PROFILE_AFTER_STOP");
            });
        });
    }

    /**
     * Called before a new AAP generation is admitted, including manual Start with an
     * already-connected vehicle. The callback is one-shot and invalidated by user Stop.
     */
    public static void prepareForStart(Context context, Runnable continuation) {
        Context app = context.getApplicationContext();
        SharedPreferences prefs = preferences(app);
        Set<String> allowed = selected(prefs);
        boolean permitted = permission(app);
        recheckGeneration = -1;
        eventToken++;
        final int token = ++resolutionToken;
        if (!permitted || allowed.isEmpty()) {
            resolvingStart = false;
            clearCar(prefs, permitted ? "no_selected_car" : "permission_missing", "NONE");
            it.cpeb.teslaa.helpers.Log.i("WebAA-BT", "CAR_START_RESOLUTION selected=" + allowed.size()
                    + " permission=" + permitted + " followProfile=" + followsCar(prefs));
            continuation.run();
            return;
        }
        resolvingStart = true;
        SessionController.Snapshot before = SessionRuntime.controller().snapshot();
        resolveProfiles(app, allowed, true, () -> resolutionToken == token, devices -> {
            if (resolutionToken != token) return;
            resolvingStart = false;
            SessionController.Snapshot after = SessionRuntime.controller().snapshot();
            if (after.generation != before.generation || after.state != SessionController.State.READY) return;
            Set<String> current = selected(prefs);
            String matched = permission(app) && current.equals(allowed)
                    ? matchCar(current, devices, freshAcl(), requiresVerifiedProfile(prefs)) : null;
            if (matched != null && !bonded(app, matched)) matched = null;
            boolean verified = matched != null && devices != null && devices.contains(matched);
            if (matched != null) {
                activeProfileVerified = verified;
                applyCar(app, prefs, matched, verified ? "PROFILE_QUERY" : "ACL_RECENT");
            } else {
                clearCar(prefs, devices != null && devices.stream().filter(current::contains).count() > 1
                        ? "ambiguous" : "unverified", devices == null ? "PROFILE_UNAVAILABLE" : "PROFILE_QUERY");
            }
            it.cpeb.teslaa.helpers.Log.i("WebAA-BT", "CAR_START_RESOLUTION selected=" + current.size()
                    + " profileQuery=" + (devices == null ? "unavailable" : devices.size())
                    + " matched=" + (matched != null) + " verified=" + verified
                    + " followProfile=" + followsCar(prefs));
            continuation.run();
        });
    }

    private static void clearCar(SharedPreferences prefs, String status, String evidence) {
        if (activeCar != null) cancelPendingDisconnect(activeCar);
        activeCar = null;
        activeProfileVerified = false;
        SharedPreferences.Editor edit = prefs.edit().remove(KEY_OWNER).remove(KEY_NAME)
                .putString(KEY_STATE, status).putString(KEY_EVIDENCE, evidence);
        if (followsCar(prefs)) edit.putString("display_profile", "default");
        edit.apply();
    }

    public static void cancelPendingResolution() {
        resolutionToken++;
        eventToken++;
        resolvingStart = false;
    }

    /** Reuse the same bounded query once after a transitional empty/unavailable
     * result. No recurring scan or persistent service. */
    private static void resolveProfiles(Context context, Set<String> allowed, boolean selecting,
                                        java.util.function.BooleanSupplier valid, Consumer<Set<String>> completed) {
        // A positive profile observation is sufficient for one selected car;
        // only absence/disconnect or multiple candidates require both profiles.
        boolean complete = !selecting || allowed.size() > 1;
        int firstEvent = eventToken;
        probe(context, complete, first -> {
            if (!valid.getAsBoolean()) { completed.accept(null); return; }
            if (firstEvent == eventToken && first != null && first.stream().anyMatch(allowed::contains)) {
                completed.accept(first);
            } else {
                MAIN.postDelayed(() -> {
                    if (!valid.getAsBoolean()) { completed.accept(null); return; }
                    int secondEvent = eventToken;
                    probe(context, complete, second -> completed.accept(
                            valid.getAsBoolean() && secondEvent == eventToken ? second : null));
                }, PROFILE_SETTLE_MS);
            }
        });
    }

    /** One final admission-time query covers a profile event that arrived while
     * manual preparation or certificate loading was in progress. */
    public static void refreshPendingCar(Context context, long owner) {
        Context app = context.getApplicationContext();
        SharedPreferences prefs = preferences(app);
        Set<String> allowed = selected(prefs);
        if (!permission(app) || allowed.isEmpty()) return;
        if (activeCar != null && !it.cpeb.teslaa.services.BrowserTrust.waitingForCar(owner)) return;
        int token = ++eventToken;
        resolveProfiles(app, allowed, true, () -> token == eventToken && SessionRuntime.active(owner), devices -> {
            if (token != eventToken || !SessionRuntime.active(owner) || !selected(prefs).equals(allowed)) return;
            String matched = matchCar(allowed, devices, java.util.Collections.emptySet(), true);
            if (matched != null) connect(app, prefs, matched, true, "PROFILE_LATE");
        });
    }

    /** One-time, bounded A2DP/HFP query. Proxies are closed, no background polling. */
    private static void probe(Context context, boolean requireComplete, Consumer<Set<String>> completed) {
        BluetoothManager manager;
        try { manager = context.getSystemService(BluetoothManager.class); }
        catch (RuntimeException unavailable) { completed.accept(null); return; }
        BluetoothAdapter adapter;
        try {
            adapter = manager == null ? null : manager.getAdapter();
            if (adapter == null || !permission(context) || !adapter.isEnabled()) {
                completed.accept(null); // No observation, not a disconnected vehicle.
                return;
            }
        } catch (RuntimeException unavailable) { completed.accept(null); return; }
        final class Probe {
            final Set<String> devices = new HashSet<>();
            final Set<Integer> resolved = new HashSet<>();
            int observed;
            boolean done;
            final Runnable timeout = this::finish;
            void result(int profile, BluetoothProfile proxy) {
                boolean first = !done && resolved.add(profile);
                try {
                    if (first && proxy != null && permission(context)) {
                        java.util.List<BluetoothDevice> current = proxy.getConnectedDevices();
                        if (current != null) {
                            Set<String> addresses = new HashSet<>();
                            for (BluetoothDevice device : current)
                                if (device != null && device.getBondState() == BluetoothDevice.BOND_BONDED)
                                    addresses.add(device.getAddress());
                            devices.addAll(addresses);
                            observed++;
                        }
                    }
                } catch (SecurityException permissionRevoked) {
                    // A revoked permission is not a negative connection observation.
                } catch (RuntimeException unavailable) {
                    // Keep a partial observation; absence of proof is not proof of disconnection.
                } finally {
                    if (proxy != null) try { adapter.closeProfileProxy(profile, proxy); }
                    catch (RuntimeException ignored) {}
                }
                if (first && resolved.size() == 2) finish();
            }
            void finish() {
                if (done) return;
                done = true;
                MAIN.removeCallbacks(timeout);
                // A partial profile query cannot prove disconnection, or
                // unambiguously choose between multiple selected cars.
                completed.accept(observed == 0 || (requireComplete && observed < 2)
                        ? null : new HashSet<>(devices));
            }
        }
        Probe p = new Probe();
        MAIN.postDelayed(p.timeout, PROFILE_QUERY_TIMEOUT_MS);
        for (int profile : new int[]{BluetoothProfile.A2DP, BluetoothProfile.HEADSET}) {
            try {
                if (!adapter.getProfileProxy(context, new BluetoothProfile.ServiceListener() {
                    @Override public void onServiceConnected(int type, BluetoothProfile proxy) {
                        p.result(type, proxy);
                    }
                    @Override public void onServiceDisconnected(int type) { p.result(type, null); }
                }, profile)) p.result(profile, null);
            } catch (SecurityException permissionRevoked) { p.result(profile, null); }
            catch (RuntimeException unavailable) { p.result(profile, null); }
        }
    }

    public static String diagnosticSummary(Context context) {
        SharedPreferences prefs = preferences(context);
        String owner = prefs.getString(KEY_NAME, prefs.getString(KEY_OWNER, "unknown"));
        String state = prefs.getString(KEY_STATE, "unverified");
        if (activeCar == null && "connected".equals(state)) state = "cached_unverified";
        String evidence = prefs.getString(KEY_EVIDENCE, "none");
        DisplaySettings.Snapshot screen = DisplaySettings.active();
        if (screen == null) screen = DisplaySettings.preview(prefs);
        String quality = screen.codedWidth + "×" + screen.codedHeight;
        return context.getString(R.string.display_diagnostics, owner, state, evidence,
            screen.profile, screen.width, screen.height, screen.mode, quality);
    }
}
