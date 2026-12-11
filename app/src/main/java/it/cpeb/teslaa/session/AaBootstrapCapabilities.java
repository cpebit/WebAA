package it.cpeb.teslaa.session;

import android.content.ComponentName;
import android.content.Context;
import android.content.pm.ActivityInfo;
import android.content.pm.ComponentInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import it.cpeb.teslaa.R;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Read-only manifest evidence. A reachable component is not proof of projection startup. */
public final class AaBootstrapCapabilities {
    private static final String AA = "com.google.android.projection.gearhead";
    public enum State { NOT_LISTED, DISABLED, NOT_EXPORTED, PERMISSION_REQUIRED, CANDIDATE, UNKNOWN }

    public record Entry(String role, String component, State state, String permission) {}
    public record Snapshot(String version, long versionCode, List<Entry> entries, boolean readable) {}

    private AaBootstrapCapabilities() {}

    /** The original WebAA directly starts this Activity, not the receiver. */
    public static boolean useLocalServer(boolean preferLocal, Snapshot snapshot, String legacyActivity) {
        return preferLocal || !snapshot.readable() || snapshot.entries().stream().noneMatch(entry ->
                "legacy_activity".equals(entry.role()) && legacyActivity.equals(entry.component())
                        && entry.state() == State.CANDIDATE);
    }

    public static Snapshot inspect(Context context) {
        PackageManager pm = context.getPackageManager();
        try {
            PackageInfo info = pm.getPackageInfo(AA, PackageManager.GET_ACTIVITIES | PackageManager.GET_RECEIVERS
                | PackageManager.GET_SERVICES | PackageManager.MATCH_DISABLED_COMPONENTS
                | PackageManager.MATCH_DISABLED_UNTIL_USED_COMPONENTS);
            List<Entry> entries = new ArrayList<>();
            inspectRole(context, pm, entries, "legacy_receiver", "WirelessStartupReceiver", info.receivers);
            inspectRole(context, pm, entries, "legacy_activity", "WirelessStartupActivity", info.activities);
            inspectRole(context, pm, entries, "developer_server", "DeveloperHeadUnitNetworkService", info.services);
            inspectRole(context, pm, entries, "bluetooth_receiver", "WifiBluetoothReceiver", info.receivers);
            inspectRole(context, pm, entries, "wireless_service", "WirelessSetupSharedService", info.services);
            inspectRole(context, pm, entries, "duplex_activity", "FirstActivityImpl", info.activities);
            inspectRole(context, pm, entries, "qr_activity", "DeepLinkResolver", info.activities);
            long code = android.os.Build.VERSION.SDK_INT >= 28 ? info.getLongVersionCode() : info.versionCode;
            return new Snapshot(info.versionName == null ? "unknown" : info.versionName, code,
                Collections.unmodifiableList(entries), true);
        } catch (PackageManager.NameNotFoundException | RuntimeException unavailable) {
            return new Snapshot("unknown", -1, Collections.emptyList(), false);
        }
    }

    private static void inspectRole(Context context, PackageManager pm, List<Entry> entries,
            String role, String suffix, ComponentInfo[] components) {
        boolean found = false;
        if (components != null) for (ComponentInfo component : components) {
            if (component.name == null || !component.name.endsWith("." + suffix)) continue;
            found = true;
            String permission = component instanceof ServiceInfo service ? service.permission
                : component instanceof ActivityInfo activity ? activity.permission : null;
            try {
                State state;
                if (component.applicationInfo == null) state = State.UNKNOWN;
                else if (!enabled(pm.getApplicationEnabledSetting(AA), component.applicationInfo.enabled)
                        || !enabled(pm.getComponentEnabledSetting(new ComponentName(AA, component.name)), component.enabled))
                    state = State.DISABLED;
                else if (!component.exported) state = State.NOT_EXPORTED;
                else if (permission != null && !permission.isEmpty()
                        && pm.checkPermission(permission, context.getPackageName()) != PackageManager.PERMISSION_GRANTED)
                    state = State.PERMISSION_REQUIRED;
                else state = State.CANDIDATE;
                entries.add(new Entry(role, component.name, state, permission));
            } catch (RuntimeException unreadable) {
                entries.add(new Entry(role, component.name, State.UNKNOWN, permission));
            }
        }
        if (!found) entries.add(new Entry(role, suffix, State.NOT_LISTED, null));
    }

    private static boolean enabled(int override, boolean manifest) {
        return override == PackageManager.COMPONENT_ENABLED_STATE_DEFAULT ? manifest
            : override == PackageManager.COMPONENT_ENABLED_STATE_ENABLED;
    }

    public static String report(Context context, Snapshot snapshot) {
        StringBuilder report = new StringBuilder(context.getString(R.string.ui_bootstrap_audit_title))
            .append('\n').append(context.getString(R.string.ui_bootstrap_audit_note));
        if (!snapshot.readable()) return report.append('\n').append(context.getString(R.string.ui_bootstrap_audit_unavailable)).toString();
        report.append("\nAA: ").append(snapshot.version()).append(" (").append(snapshot.versionCode()).append(')');
        for (Entry entry : snapshot.entries()) {
            report.append("\n\n").append(entry.role()).append(": ").append(entry.state())
                .append('\n').append(entry.component());
            if (entry.permission() != null && !entry.permission().isEmpty()) report.append("\npermission: ").append(entry.permission());
        }
        return report.toString();
    }
}
