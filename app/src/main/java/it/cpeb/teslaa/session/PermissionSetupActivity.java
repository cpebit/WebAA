package it.cpeb.teslaa.session;

import android.Manifest;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.view.View;
import android.widget.TextView;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AppCompatActivity;
import it.cpeb.teslaa.R;
import java.util.ArrayList;

/** Production first-run permission flow. Runtime grants use Android's own dialogs; special access is recovery-only. */
public final class PermissionSetupActivity extends AppCompatActivity {
    public static final String FIRST_RUN = "first_run";
    private boolean firstRun;
    private boolean requestStarted;
    private boolean runtimeReviewed;
    private long automationOpenedAt = -1;
    private static java.lang.ref.WeakReference<PermissionSetupActivity> pending = new java.lang.ref.WeakReference<>(null);
    public static void automationConnected(Context service) {
        PermissionSetupActivity activity = pending.get();
        if (activity == null || activity.isFinishing() || activity.automationOpenedAt < 0
                || android.os.SystemClock.elapsedRealtime() - activity.automationOpenedAt > 300000) return;
        activity.automationOpenedAt = -1;
        try { service.startActivity(new Intent(service, PermissionSetupActivity.class)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT | Intent.FLAG_ACTIVITY_SINGLE_TOP)); }
        catch (RuntimeException unavailable) { /* Resume will check the grant when the user returns. */ }
    }
    private final ActivityResultLauncher<Intent> automation = registerForActivityResult(
        new ActivityResultContracts.StartActivityForResult(), result -> { automationOpenedAt = -1; render(); });
    private final ActivityResultLauncher<String[]> runtime = registerForActivityResult(
        new ActivityResultContracts.RequestMultiplePermissions(), result -> {
            runtimeReviewed = true;
            render();
        });

    private final ActivityResultLauncher<Intent> vpn = registerForActivityResult(
        new ActivityResultContracts.StartActivityForResult(), result -> render());

    @Override protected void attachBaseContext(Context base) { super.attachBaseContext(SessionLanguage.context(base)); }

    public static boolean needsIntroduction(Context context) {
        android.content.SharedPreferences setup = context.getSharedPreferences("webaa_permission_setup", 0);
        if (setup.getBoolean("introduced", false)) return false;
        // Previous AUTO_ACCESSIBILITY releases skipped the first-run wizard and
        // never set 'introduced'. Migrate only a previously configured/connected
        // installation; never mistake it for a fresh install and ask again.
        if (context.getSharedPreferences("webaa_quick_start", 0).getBoolean("automation_configured", false)
                || context.getSharedPreferences("webaa_session_confirmation", 0).contains("aa_verified_at")) {
            setup.edit().putBoolean("introduced", true).apply();
            return false;
        }
        return true;
    }

    /** Collect missing runtime permissions together before a new projection. */
    public static String[] missingRuntime(Context context) {
        ArrayList<String> missing = new ArrayList<>();
        if (Build.VERSION.SDK_INT >= 33) addMissing(context, missing, Manifest.permission.POST_NOTIFICATIONS);
        if (Build.VERSION.SDK_INT >= 31) addMissing(context, missing, Manifest.permission.BLUETOOTH_CONNECT);
        addMissing(context, missing, Manifest.permission.RECORD_AUDIO);
        // On Android 12+ the app identifies bonded cars using BLUETOOTH_CONNECT,
        // not a location scan. Do not request unrelated geolocation on Android 17.
        // Keep the legacy requirement only for pre-S Bluetooth discovery.
        if (Build.VERSION.SDK_INT < 31 &&
                context.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED &&
                context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            missing.add(Manifest.permission.ACCESS_COARSE_LOCATION);
            missing.add(Manifest.permission.ACCESS_FINE_LOCATION);
        }
        return missing.toArray(new String[0]);
    }

    private static void addMissing(Context context, ArrayList<String> missing, String permission) {
        if (context.checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) missing.add(permission);
    }

    @Override protected void onCreate(Bundle saved) {
        SessionLanguage.applyDefault();
        super.onCreate(saved);
        firstRun = getIntent().getBooleanExtra(FIRST_RUN, false);
        runtimeReviewed = saved != null && saved.getBoolean("runtime_reviewed", false);
        automationOpenedAt = saved == null ? -1 : saved.getLong("automation_opened_at", -1);
        pending = new java.lang.ref.WeakReference<>(this);
        setContentView(R.layout.activity_setup_step);
        androidx.core.view.ViewCompat.setAccessibilityHeading(findViewById(R.id.setup_title), true);
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.setup_root), (view, insets) -> {
            var bars = insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.systemBars() | androidx.core.view.WindowInsetsCompat.Type.displayCutout());
            int pad = Math.round(24 * getResources().getDisplayMetrics().density);
            view.setPadding(pad + bars.left, pad + bars.top, pad + bars.right, pad + bars.bottom);
            return androidx.core.view.WindowInsetsCompat.CONSUMED;
        });
        com.google.android.material.materialswitch.MaterialSwitch hotspot = findViewById(R.id.setup_hotspot);
        android.content.SharedPreferences preferences = androidx.preference.PreferenceManager.getDefaultSharedPreferences(this);
        hotspot.setChecked(preferences.getBoolean("hotspot_enable_on_start", false) && preferences.getBoolean("hotspot_disable_on_stop", false));
        hotspot.setOnCheckedChangeListener((button, enabled) -> preferences.edit()
            .putBoolean("hotspot_enable_on_start", enabled).putBoolean("hotspot_disable_on_stop", enabled).apply());
        findViewById(R.id.setup_primary).setOnClickListener(v -> advanceGuided());
        findViewById(R.id.setup_secondary).setOnClickListener(v -> { if (firstRun) completeFirstRun(); else finish(); });
        findViewById(R.id.setup_details).setOnClickListener(v -> new com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
            .setMessage(R.string.permissions_help).setPositiveButton(android.R.string.ok, null).show());

        render();
    }

    @Override protected void onResume() { super.onResume(); render(); }
    @Override protected void onSaveInstanceState(Bundle state) {
        state.putBoolean("runtime_reviewed", runtimeReviewed);
        state.putLong("automation_opened_at", automationOpenedAt);
        super.onSaveInstanceState(state);
    }

    @Override protected void onDestroy() {
        if (pending.get() == this) pending.clear();
        super.onDestroy();
    }
    private void requestRuntime() {
        String[] missing = missingRuntime(this);
        if (missing.length == 0) { render(); return; }
        requestStarted = true;
        runtime.launch(missing);
    }

    private void completeFirstRun() {
        getSharedPreferences("webaa_permission_setup", 0).edit().putBoolean("introduced", true).apply();
        try {
            startActivity(new Intent(this, SessionDashboardActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP));
        } finally { finish(); }
    }

    private int guidedStep() {
        if (!runtimeReviewed && missingRuntime(this).length > 0) return 0;
        if (!it.cpeb.teslaa.accessibility.AaAccessibilityController.ready(this)) return 1;
        boolean useVpn = androidx.preference.PreferenceManager.getDefaultSharedPreferences(this).getBoolean("usevpn", true);
        if (useVpn && android.net.VpnService.prepare(this) != null) return 2;
        return 3;
    }

    private void advanceGuided() {
        switch (guidedStep()) {
            case 0: requestRuntime(); break;
            case 1:
                automationOpenedAt = android.os.SystemClock.elapsedRealtime();
                it.cpeb.teslaa.accessibility.AaAccessibilityController.recordConsent(this);
                automation.launch(it.cpeb.teslaa.accessibility.AccessibilitySettingsNavigation.settingsIntent(this));
                break;
            case 2:
                Intent intent = android.net.VpnService.prepare(this);
                if (intent != null) vpn.launch(intent); else render();
                break;
            default: if (firstRun) completeFirstRun(); else finish();
        }
    }

    private void render() {
        int step = guidedStep();
        int[] titles = {R.string.setup_runtime_title, R.string.setup_auto_title, R.string.setup_vpn_title, R.string.setup_done_title};
        int[] bodies = {R.string.setup_runtime_body, R.string.setup_auto_body, R.string.setup_vpn_body, R.string.setup_done_body};
        int[] actions = {R.string.setup_runtime_action, R.string.setup_auto_action, R.string.setup_vpn_action, R.string.setup_done_action};
        ((TextView)findViewById(R.id.setup_progress)).setText(step == 3 ? getString(R.string.automation_enabled) : getString(R.string.setup_progress, step + 1));
        ((TextView)findViewById(R.id.setup_title)).setText(titles[step]);
        ((TextView)findViewById(R.id.setup_description)).setText(bodies[step]);
        ((TextView)findViewById(R.id.setup_primary)).setText(actions[step]);
        int[] hints = {R.string.setup_runtime_hint, R.string.setup_auto_hint, R.string.setup_vpn_hint, R.string.setup_vpn_hint};
        ((TextView)findViewById(R.id.setup_hint)).setText(requestStarted && step == 0 ? R.string.setup_retry : hints[step]);
        findViewById(R.id.setup_hint).setVisibility(step == 3 ? View.GONE : View.VISIBLE);
        findViewById(R.id.setup_secondary).setVisibility(step == 3 ? View.GONE : View.VISIBLE);
        findViewById(R.id.setup_details).setVisibility(step == 3 ? View.GONE : View.VISIBLE);
        findViewById(R.id.setup_hotspot).setVisibility(step == 3 ? View.VISIBLE : View.GONE);
    }

}
