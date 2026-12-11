package it.cpeb.teslaa.session;

import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.app.AlertDialog;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.graphics.Insets;
import android.content.res.ColorStateList;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.style.ForegroundColorSpan;
import android.widget.ImageView;
import it.cpeb.teslaa.R;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.net.TetheringInterface;
import android.net.TetheringManager;
import android.net.Uri;
import android.net.VpnService;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.View;
import android.widget.Button;
import android.widget.TextView;
import androidx.annotation.RequiresApi;
import it.cpeb.teslaa.MainActivity;
import java.util.Set;

/** User-controlled prerequisite flow; it never opens an Android Auto socket. */
public final class SessionDashboardActivity extends AppCompatActivity {
    @Override protected void attachBaseContext(android.content.Context base) {
        super.attachBaseContext(it.cpeb.teslaa.session.SessionLanguage.context(base));
    }

    private static final String AA = "com.google.android.projection.gearhead";
    private static final int AA_SETTINGS = 1001, HOTSPOT_SETTINGS = 1002, VPN_CONSENT = 1003, AUTOMATION_SETUP = 1004, STARTUP_VPN = 1006, ACCESS_APP_INFO = 1007, HOTSPOT_STOP_SETTINGS = 1008, AA_AUTO_START_SETTINGS = 1009, AA_AUTO_STOP_SETTINGS = 1010;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private View root;
    private TextView brandView;
    private boolean brandHeld;
    private final Runnable unlockAdvanced = this::revealAdvanced;
    private TextView title, description, aaStatus, hotspotStatus, serviceStatus, browserStatus;
    private com.google.android.material.button.MaterialButton primary;
    private Button secondary, cancel;
    private ImageView sessionIcon;
    private boolean environmentChecked, hotspotKnown, hotspotReady;
    private String version = "unknown";
    private boolean installed, local = true, checkingHotspot;
    private boolean startRequested, hotspotSettingsOffered, hotspotFresh;
    private long environmentAt = -1, hotspotAt = -1;
    private AlertDialog diagnostics;
    private String bootstrapAudit = "";
    private long bootstrapAuditAt = -1;
    private int externalRequest;
    private static final int FIRST_OWNED_RESULT_CODE = 2000;
    private static int nextOwnedResultCode = FIRST_OWNED_RESULT_CODE;
    private int ownedResultCode;
    private boolean resumed;
    private long automationSettingsOwner = -1;
    private boolean runtimeReviewed, accessDialog, checksOnly, startupChecksDone, vpnReviewed;
    private long automationOpenedAt = -1;
    private static java.lang.ref.WeakReference<SessionDashboardActivity> pendingAccess = new java.lang.ref.WeakReference<>(null);
    // A resumed Dashboard is not necessarily the Activity that launched Settings.
    private static java.lang.ref.WeakReference<SessionDashboardActivity> automationAccess = new java.lang.ref.WeakReference<>(null);
    private final androidx.activity.result.ActivityResultLauncher<String[]> runtimePermissions = registerForActivityResult(
        new androidx.activity.result.contract.ActivityResultContracts.RequestMultiplePermissions(), result -> {
            externalRequest = 0;
            runtimeReviewed = true;
            prepare();
        });
    public static void automationConnected(Context service) {
        SessionDashboardActivity activity = pendingAccess.get();
        if (activity == null || activity.isFinishing() || activity.externalRequest != AUTOMATION_SETUP
                || activity.automationOpenedAt < 0 || SystemClock.elapsedRealtime() - activity.automationOpenedAt > 300000) return;
        activity.automationOpenedAt = -1;
        try { service.startActivity(new Intent(service, SessionDashboardActivity.class)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT | Intent.FLAG_ACTIVITY_SINGLE_TOP)); }
        catch (RuntimeException unavailable) { /* The next resume checks the grant. */ }
    }
    private final androidx.activity.result.ActivityResultLauncher<String> exportJournal =
        registerForActivityResult(new androidx.activity.result.contract.ActivityResultContracts.CreateDocument("text/plain"), uri -> {
            if (uri == null) return;
            final String report = diagnosticMessage();
            final Context app = getApplicationContext();
            final String success = getString(R.string.ui_journal_saved);
            final String failed = getString(R.string.ui_journal_failed);
            new Thread(() -> {
                String message = success;
                try (java.io.OutputStream output = app.getContentResolver().openOutputStream(uri, "wt")) {
                    if (output == null) throw new java.io.IOException("Cannot open export destination");
                    it.cpeb.teslaa.helpers.Log.export(app, output, report);
                } catch (Exception error) {
                    message = failed;
                    it.cpeb.teslaa.helpers.Log.w("DIAG", "Journal export failed", error);
                }
                final String result = message;
                new Handler(Looper.getMainLooper()).post(() ->
                    android.widget.Toast.makeText(app, result, android.widget.Toast.LENGTH_LONG).show());
            }, "WebAA-journal-export").start();
        });

    private int hotspotObservation;
    private TetheringManager tethering;
    private TetheringManager.TetheringEventCallback callback;
    private String rendered = "";
    private final Runnable watch = () -> { render(); updateDiagnostics(); };

    private void scheduleWatch(SessionController.Snapshot current) {
        handler.removeCallbacks(watch);
        if (!resumed) return;
        boolean live = current.active() || startRequested || checkingHotspot
                || SessionRuntime.shutdownPending(current.generation)
                || (diagnostics != null && diagnostics.isShowing());
        handler.postDelayed(watch, live ? 1000L : 5000L);
    }

    private SessionController model() { return SessionRuntime.controller(); }

    @Override protected void onCreate(Bundle saved) {
        it.cpeb.teslaa.session.SessionLanguage.applyDefault();
        super.onCreate(saved);
        it.cpeb.teslaa.helpers.Log.openFile(this);
        androidx.core.view.WindowCompat.setDecorFitsSystemWindows(getWindow(), false);
        setContentView(R.layout.activity_session_dashboard);
        root = findViewById(R.id.dashboard_root);
        title = findViewById(R.id.session_title);
        description = findViewById(R.id.session_description);
        aaStatus = findViewById(R.id.status_aa);
        hotspotStatus = findViewById(R.id.status_hotspot);
        serviceStatus = findViewById(R.id.status_service);
        browserStatus = findViewById(R.id.status_browser);
        primary = findViewById(R.id.primary_action);
        secondary = findViewById(R.id.secondary_action);
        cancel = findViewById(R.id.cancel_action);
        sessionIcon = findViewById(R.id.session_icon);
        ViewCompat.setAccessibilityHeading(title, true);
        SpannableString wordmark = new SpannableString(getString(R.string.ui_brand));
        wordmark.setSpan(new ForegroundColorSpan(getColor(R.color.ui_accent)), 3, 5, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        brandView = findViewById(R.id.wordmark);
        brandView.setText(wordmark);
        brandView.setOnTouchListener((view, event) -> {
            switch (event.getActionMasked()) {
                case android.view.MotionEvent.ACTION_DOWN:
                    cancelBrandHold();
                    if (MainActivity.advancedSettingsVisible() || !onWordmark(event.getX(), event.getY())) return false;
                    brandHeld = true;
                    // A 30s hold may outlast the device's display timeout.
                    // Scope the screen-on request to this gesture only.
                    brandView.setKeepScreenOn(true);
                    handler.postDelayed(unlockAdvanced, 30_000L);
                    return true;
                case android.view.MotionEvent.ACTION_MOVE:
                    if (!onWordmark(event.getX(), event.getY())) cancelBrandHold();
                    return true;
                case android.view.MotionEvent.ACTION_POINTER_DOWN:
                case android.view.MotionEvent.ACTION_UP:
                case android.view.MotionEvent.ACTION_CANCEL:
                    cancelBrandHold();
                    return true;
                default: return true;
            }
        });
        findViewById(R.id.settings_button).setOnClickListener(v -> startActivity(new Intent(this, MainActivity.class)));
        findViewById(R.id.diagnostics_button).setOnClickListener(v -> showDiagnostics());
        ViewCompat.setOnApplyWindowInsetsListener(root, (view, windowInsets) -> {
            Insets bars = windowInsets.getInsets(WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.displayCutout());
            int horizontal = Math.round(18 * getResources().getDisplayMetrics().density);
            view.setPadding(horizontal + bars.left, Math.round(16 * getResources().getDisplayMetrics().density) + bars.top,
                horizontal + bars.right, Math.round(16 * getResources().getDisplayMetrics().density) + bars.bottom);
            // This screen handles the safe area once. Child views must not apply it again.
            return WindowInsetsCompat.CONSUMED;
        });
        if (saved != null) {
            environmentChecked = saved.getBoolean("environment_checked");
            hotspotKnown = saved.getBoolean("hotspot_known");
            hotspotReady = saved.getBoolean("hotspot_ready");
            startRequested = saved.getBoolean("start_requested");
            externalRequest = saved.getInt("external_request");
            ownedResultCode = saved.getInt("owned_result_code");
            if (ownedResultCode >= nextOwnedResultCode) nextOwnedResultCode = ownedResultCode + 1;
            automationSettingsOwner = saved.getLong("automation_settings_owner", -1);
            runtimeReviewed = saved.getBoolean("runtime_reviewed");
            automationOpenedAt = saved.getLong("automation_opened_at", -1);
            checksOnly = saved.getBoolean("checks_only");
            startupChecksDone = saved.getBoolean("startup_checks_done");
            vpnReviewed = saved.getBoolean("vpn_reviewed");
            installed = saved.getBoolean("aa_installed");
            version = saved.getString("aa_version", "unknown");
            local = saved.getBoolean("local_route", true);
            hotspotSettingsOffered = saved.getBoolean("hotspot_settings_offered");
            environmentAt = saved.getLong("environment_at", -1);
            hotspotAt = saved.getLong("hotspot_at", -1);
        }
        restoreAutomationOwner();
        SessionController.Snapshot current = model().snapshot();
        if (startRequested && (current.active() || current.state == SessionController.State.IDLE
                || current.state == SessionController.State.ERROR)) {
            clearStartRequest();
        }
        if (!startRequested && !current.active() && !current.restartPending
                && (current.state == SessionController.State.AA_ACTION_REQUIRED
                    || current.state == SessionController.State.HOTSPOT_ACTION_REQUIRED
                    || current.state == SessionController.State.READY)) model().requestStop();
        render();
        consumeStartRequest(getIntent());

    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent); setIntent(intent);
        consumeStartRequest(intent);
        continueAfterAutomation();
    }

    private void consumeStartRequest(Intent intent) {
        if (intent != null && Intent.ACTION_VIEW.equals(intent.getAction())
                && intent.getData() != null && "webaa-pair".equals(intent.getData().getScheme())) {
            it.cpeb.teslaa.services.BrowserPairing.confirm(this, intent.getData().toString());
            // Never replay the externally supplied request after Activity recreation.
            setIntent(new Intent(this, SessionDashboardActivity.class));
            return;
        }
        if (!SessionRuntime.consumeAutoStart(this, intent)) return;
        beginStart();
    }

    @Override protected void onSaveInstanceState(Bundle saved) {
        saved.putBoolean("checks_only", checksOnly);
        saved.putBoolean("startup_checks_done", startupChecksDone);
        saved.putBoolean("vpn_reviewed", vpnReviewed);
        saved.putBoolean("environment_checked", environmentChecked);
        saved.putBoolean("runtime_reviewed", runtimeReviewed);
        saved.putLong("automation_opened_at", automationOpenedAt);
        saved.putBoolean("hotspot_known", hotspotKnown);
        saved.putBoolean("hotspot_ready", hotspotReady);
        saved.putBoolean("start_requested", startRequested);
        saved.putInt("external_request", externalRequest);
        saved.putInt("owned_result_code", ownedResultCode);
        saved.putLong("automation_settings_owner", automationSettingsOwner);
        saved.putBoolean("aa_installed", installed);
        saved.putString("aa_version", version);
        saved.putBoolean("local_route", local);
        saved.putBoolean("hotspot_settings_offered", hotspotSettingsOffered);
        saved.putLong("environment_at", environmentAt);
        saved.putLong("hotspot_at", hotspotAt);
        super.onSaveInstanceState(saved);
    }

    @Override protected void onResume() {
        super.onResume(); resumed = true;
        // QR links and foreign settings can create another Dashboard instance.
        // Automation must address the actually resumed owner, not the last created one.
        pendingAccess = new java.lang.ref.WeakReference<>(this);
        restoreAutomationOwner();
        reconcileOwnedAutomation();
        continueAfterAutomation();
        it.cpeb.teslaa.accessibility.AaAccessibilityService.resumeDeferredShutdown(this);
        refreshStatus();
        if (preparationPending() && externalRequest == 0) checkHotspot();
    }
    private boolean onWordmark(float x, float y) {
        android.text.Layout layout = brandView.getLayout();
        if (layout == null || layout.getLineCount() == 0) return false;
        float localX = x - brandView.getTotalPaddingLeft();
        float localY = y - brandView.getTotalPaddingTop();
        // Real fingers drift slightly during a long hold. Use Android's
        // touch tolerance around the actual text, not the full weighted row.
        int slop = android.view.ViewConfiguration.get(this).getScaledTouchSlop();
        return localX >= layout.getLineLeft(0) - slop && localX < layout.getLineRight(0) + slop
                && localY >= layout.getLineTop(0) - slop && localY < layout.getLineBottom(0) + slop;
    }

    private void cancelBrandHold() {
        if (brandHeld && brandView != null) brandView.setKeepScreenOn(false);
        brandHeld = false;
        handler.removeCallbacks(unlockAdvanced);
    }

    private void revealAdvanced() {
        boolean eligible = brandHeld && resumed && hasWindowFocus() && !MainActivity.advancedSettingsVisible();
        cancelBrandHold();
        if (!eligible) return;
        MainActivity.revealAdvancedSettings();
        brandView.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS);
        brandView.animate().alpha(0.45f).setDuration(120L).withEndAction(() ->
                brandView.animate().alpha(1f).setDuration(180L).start()).start();
        android.widget.Toast.makeText(this, R.string.ui_advanced_unlocked, android.widget.Toast.LENGTH_SHORT).show();
    }

    @Override public void onWindowFocusChanged(boolean focused) {
        super.onWindowFocusChanged(focused);
        if (!focused) cancelBrandHold();
    }

    @Override protected void onPause() {
        cancelBrandHold();
        resumed = false;
        handler.removeCallbacks(watch);
        stopHotspotObservation(); super.onPause();
    }
    @Override protected void onDestroy() {
        cancelBrandHold();
        resumed = false;
        handler.removeCallbacksAndMessages(null); stopHotspotObservation();
        if (pendingAccess.get() == this) pendingAccess.clear();
        if (automationAccess.get() == this) automationAccess.clear();
        if (diagnostics != null) diagnostics.dismiss();
        if (isFinishing() && startRequested && !model().snapshot().active()) model().requestStop();
        super.onDestroy();
    }

    private void loadEnvironment() {
        try {
            PackageInfo info = getPackageManager().getPackageInfo(AA, 0);
            installed = true;
            String currentVersion = info.versionName == null ? "unknown" : info.versionName;
            version = currentVersion;
            local = androidx.preference.PreferenceManager.getDefaultSharedPreferences(this).getBoolean("local_headunit", true) || SessionController.usesHeadUnitServer(version);
        } catch (PackageManager.NameNotFoundException absent) { installed = false; version = "unknown"; }
        environmentChecked = true;
        environmentAt = SystemClock.elapsedRealtime();
    }

    private SharedPreferences confirmation() { return getSharedPreferences("webaa_session_confirmation", MODE_PRIVATE); }
    private boolean preparationPending() {
        SessionController.State state = model().snapshot().state;
        return startRequested && (state == SessionController.State.AA_ACTION_REQUIRED
            || state == SessionController.State.HOTSPOT_ACTION_REQUIRED || state == SessionController.State.READY);
    }

    private void clearStartRequest() { startRequested = false; externalRequest = 0; ownedResultCode = 0; }

    private void markRootHotspotReady() {
        hotspotKnown = true;
        hotspotReady = true;
        hotspotFresh = true;
        hotspotAt = SystemClock.elapsedRealtime();
    }

    private void beginStart() {
        long generation = model().snapshot().generation;
        if (SessionRuntime.shutdownPending(generation)
                && !SessionRuntime.supersedeDeferredShutdown(generation)) return;
        it.cpeb.teslaa.WifiReceiver.cancelHandoff();
        checksOnly = false; prepare();
    }

    // One layout and button contract for the two setup dialogs. The callers
    // retain their existing consent and settings-navigation behavior.
    private void showSetupDialog(boolean automation, Runnable positive, Runnable negative, Runnable canceled) {
        MaterialAlertDialogBuilder builder = new MaterialAlertDialogBuilder(this);
        View content = android.view.LayoutInflater.from(builder.getContext())
                .inflate(R.layout.dialog_setup_action, null);
        ImageView icon = content.findViewById(R.id.setup_dialog_icon);
        icon.setImageResource(automation ? R.drawable.ui_sync : R.drawable.ui_error);
        icon.setImageTintList(ColorStateList.valueOf(getColor(automation ? R.color.ui_accent : R.color.ui_error_color)));
        TextView heading = content.findViewById(R.id.setup_dialog_title);
        heading.setText(automation ? R.string.quick_setup_title : R.string.access_help_title);
        ViewCompat.setAccessibilityHeading(heading, true);
        ((TextView) content.findViewById(R.id.setup_dialog_intro)).setText(
                automation ? R.string.quick_setup_body : R.string.access_help_body);
        ((TextView) content.findViewById(R.id.setup_dialog_note)).setText(
                automation ? R.string.quick_setup_disclosure : R.string.access_help_note);
        android.widget.LinearLayout details = content.findViewById(R.id.setup_dialog_details);
        if (automation) {
            boolean firstConsent = !it.cpeb.teslaa.accessibility.AaAccessibilityController.hasConsent(this);
            SharedPreferences prefs = androidx.preference.PreferenceManager.getDefaultSharedPreferences(this);
            addSetupDetail(details, R.string.automation_hotspot_on, R.drawable.ui_wifi_tethering, 0,
                    firstConsent || prefs.getBoolean(it.cpeb.teslaa.accessibility.HotspotAccessibilityController.ENABLE_ON_START, false));
            addSetupDetail(details, R.string.automation_hotspot_off, R.drawable.ui_wifi_tethering, 0,
                    firstConsent || prefs.getBoolean(it.cpeb.teslaa.accessibility.HotspotAccessibilityController.DISABLE_ON_STOP, false));
        } else {
            int[] steps = {R.string.access_help_step_open, R.string.access_help_step_menu,
                    R.string.access_help_step_allow, R.string.access_help_step_return};
            for (int i = 0; i < steps.length; i++) addSetupDetail(details, steps[i], 0, i + 1, false);
        }
        Button primaryButton = content.findViewById(R.id.setup_dialog_primary);
        Button secondaryButton = content.findViewById(R.id.setup_dialog_secondary);
        primaryButton.setText(automation ? R.string.quick_setup_enable : R.string.access_help_open);
        secondaryButton.setText(automation ? R.string.setup_later : android.R.string.cancel);
        // Explicit surface avoids Material elevation tint changing the agreed color.
        android.graphics.drawable.GradientDrawable background = new android.graphics.drawable.GradientDrawable();
        background.setColor(getColor(R.color.ui_surface));
        background.setCornerRadius(dp(8));
        AlertDialog dialog = builder.setBackground(background).setView(content)
                .setOnCancelListener(ignored -> canceled.run()).create();
        primaryButton.setOnClickListener(v -> { dialog.dismiss(); positive.run(); });
        secondaryButton.setOnClickListener(v -> { dialog.dismiss(); negative.run(); });
        dialog.show();
    }

    private void addSetupDetail(android.widget.LinearLayout parent, int label, int icon, int number, boolean enabled) {
        android.widget.LinearLayout row = new android.widget.LinearLayout(this);
        row.setOrientation(android.widget.LinearLayout.HORIZONTAL);
        row.setGravity(android.view.Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(6), 0, dp(6));
        if (number > 0) {
            TextView marker = new TextView(this);
            marker.setText(String.valueOf(number));
            marker.setTextSize(14);
            marker.setTextColor(getColor(R.color.ui_accent));
            marker.setGravity(android.view.Gravity.CENTER);
            android.graphics.drawable.GradientDrawable tile = new android.graphics.drawable.GradientDrawable();
            tile.setColor(getColor(R.color.ui_divider));
            tile.setCornerRadius(dp(6));
            marker.setBackground(tile);
            row.addView(marker, new android.widget.LinearLayout.LayoutParams(dp(28), dp(28)));
        } else {
            ImageView marker = new ImageView(this);
            marker.setImageResource(icon);
            marker.setImageTintList(ColorStateList.valueOf(getColor(R.color.ui_muted)));
            marker.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            row.addView(marker, new android.widget.LinearLayout.LayoutParams(dp(24), dp(24)));
        }
        TextView text = new TextView(this);
        text.setText(number == 0 && !enabled ? getString(label) + " · " + getString(R.string.ui_off) : getString(label));
        text.setTextSize(14);
        text.setTextColor(getColor(R.color.ui_text));
        text.setLineSpacing(dp(2), 1f);
        android.widget.LinearLayout.LayoutParams textParams =
                new android.widget.LinearLayout.LayoutParams(0, -2, 1f);
        textParams.setMarginStart(dp(10));
        row.addView(text, textParams);
        if (number == 0) {
            ImageView status = new ImageView(this);
            status.setImageResource(enabled ? R.drawable.ui_check_circle : R.drawable.ui_link_off);
            status.setImageTintList(ColorStateList.valueOf(getColor(enabled ? R.color.ui_success : R.color.ui_muted)));
            status.setContentDescription(getString(enabled ? R.string.ui_on : R.string.ui_off));
            android.widget.LinearLayout.LayoutParams statusParams =
                    new android.widget.LinearLayout.LayoutParams(dp(20), dp(20));
            statusParams.setMarginStart(dp(8));
            row.addView(status, statusParams);
        }
        parent.addView(row, new android.widget.LinearLayout.LayoutParams(-1, -2));
    }

    private void offerAutomation() {
        accessDialog = true;
        showSetupDialog(true, () -> {
            accessDialog = false;
            boolean firstConsent = !it.cpeb.teslaa.accessibility.AaAccessibilityController.hasConsent(this);
            it.cpeb.teslaa.accessibility.AaAccessibilityController.recordConsent(this);
            if (firstConsent) {
                androidx.preference.PreferenceManager.getDefaultSharedPreferences(this).edit()
                        .putBoolean(it.cpeb.teslaa.accessibility.HotspotAccessibilityController.ENABLE_ON_START, true)
                        .putBoolean(it.cpeb.teslaa.accessibility.HotspotAccessibilityController.DISABLE_ON_STOP, true)
                        .apply();
            }
            if (it.cpeb.teslaa.accessibility.AaAccessibilityController.ready(this)) { prepare(); return; }
            automationOpenedAt = SystemClock.elapsedRealtime();
            try { openForResult(it.cpeb.teslaa.accessibility.AccessibilitySettingsNavigation.settingsIntent(this), AUTOMATION_SETUP); }
            catch (RuntimeException unavailable) { showAccessibilityHelp(); }
        }, () -> {
            accessDialog = false;
            it.cpeb.teslaa.accessibility.AaAccessibilityController.selectManualStart(this);
            prepare();
        }, () -> { accessDialog = false; render(); });
    }

    private void prepare() {
        if (startRequested || model().snapshot().active()) return;
        loadEnvironment();
        if (externalRequest != 0 || accessDialog) return;
        // Ordinary reopens are read-only. First installation may only show
        // native runtime grants and an explicit Accessibility consent dialog.
        if (checksOnly) { checksOnly = false; render(); return; }
        if (installed) {
            String[] missing = PermissionSetupActivity.missingRuntime(this);
            if (!runtimeReviewed && missing.length > 0) {
                externalRequest = 1005;
                runtimePermissions.launch(missing);
                return;
            }
            boolean needsAutomation = local || it.cpeb.teslaa.accessibility.HotspotAccessibilityController.enabledOnStart(this);
            if (needsAutomation && it.cpeb.teslaa.accessibility.AaAccessibilityController.shouldOfferSetup(this)) {
                offerAutomation();
                return;
            }
        }
        startRequested = true;
        hotspotSettingsOffered = false;
        if (androidx.preference.PreferenceManager.getDefaultSharedPreferences(this).getBoolean("rootwifi", false)) {
            markRootHotspotReady();
            prerequisitesResolved(true);
            return;
        }
        prerequisitesResolved(false);
        if (model().snapshot().state == SessionController.State.HOTSPOT_ACTION_REQUIRED) checkHotspot();
    }

    private void showAccessibilityHelp() {
        accessDialog = true;
        showSetupDialog(false, () -> {
            accessDialog = false;
            try { openForResult(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.fromParts("package", getPackageName(), null)), ACCESS_APP_INFO); }
            catch (RuntimeException unavailable) { preparationFailed(SessionFailure.ACCESSIBILITY_REQUIRED.name()); }
        }, () -> { accessDialog = false; checksOnly = false; },
           () -> { accessDialog = false; checksOnly = false; });
    }

    private void continueAfterAutomation() {
        if (externalRequest == AUTOMATION_SETUP && it.cpeb.teslaa.accessibility.AaAccessibilityController.ready(this)) {
            externalRequest = 0;
            automationOpenedAt = -1;
            prepare();
        }
    }

    private void prerequisitesResolved(boolean hotspotReady) {
        if (!startRequested) return;
        model().prepare(installed, false, hotspotReady);
        if (model().snapshot().state == SessionController.State.ERROR) startRequested = false;
        render();
        if (model().snapshot().state == SessionController.State.READY) startPrepared();
    }

    private void preparationFailed(String message) {
        clearStartRequest();
        model().preparationFailed(message);
        render();
    }

    private void continueAfterAaSettings() {
        if (!startRequested || model().snapshot().state != SessionController.State.AA_ACTION_REQUIRED) return;
        loadEnvironment();
        if (!installed) { prerequisitesResolved(false); return; }
        checkHotspot();
    }

    private void openAaForRecovery() {
        if (startRequested || model().snapshot().active()) return;
        loadEnvironment();
        if (!installed) { model().preparationFailed(SessionFailure.AA_MISSING.name()); render(); return; }
        startRequested = true;
        hotspotSettingsOffered = false;
        model().prepare(true, true, false);
        render();
        openAaSettings();
    }

    private void openForResult(Intent intent, int request) {
        externalRequest = request;
        // Owned settings may be closed and reopened before an old result arrives.
        // Give each launch a distinct framework code; retain the semantic request in externalRequest.
        if (request == AA_AUTO_START_SETTINGS || request == AA_AUTO_STOP_SETTINGS
                || request == HOTSPOT_SETTINGS || request == HOTSPOT_STOP_SETTINGS) {
            if (nextOwnedResultCode > 65534) nextOwnedResultCode = FIRST_OWNED_RESULT_CODE;
            ownedResultCode = nextOwnedResultCode++;
        } else ownedResultCode = 0;
        if (automationRequest(request))
            automationAccess = new java.lang.ref.WeakReference<>(this);
        try { startActivityForResult(intent, ownedResultCode != 0 ? ownedResultCode : request); }
        catch (RuntimeException failure) {
            if (automationAccess.get() == this && automationRequest(request)) automationAccess.clear();
            externalRequest = 0;
            ownedResultCode = 0;
            throw failure;
        }
    }

    private void openAaSettings() {
        if (!preparationPending() || externalRequest != 0) return;
        openAaSettingsForStop(false);
    }

    private void openAaStopSettings() {
        if (externalRequest != 0 || model().snapshot().active()) return;
        openAaSettingsForStop(true);
    }

    /** Reuse the existing Android Auto settings entrypoint; avoid starting a new AAP session. */
    private static Intent aaSettingsIntent() {
        return new Intent().setComponent(new ComponentName(AA,
            "com.google.android.projection.gearhead.companion.settings.DefaultSettingsActivity"));
    }

    private void openAaSettingsForStop(boolean afterStop) {
        Intent intent = aaSettingsIntent();
        try {
            if (afterStop) startActivity(intent);
            else openForResult(intent, AA_SETTINGS);
        } catch (RuntimeException unavailable) {
            try {
                Intent fallback = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + AA));
                if (afterStop) startActivity(fallback);
                else openForResult(fallback, AA_SETTINGS);
            } catch (RuntimeException denied) {
                if (!afterStop) preparationFailed(it.cpeb.teslaa.session.SessionFailure.AA_SETTINGS.name());
            }
        }
    }

    private void checkHotspot() {
        if (!preparationPending() || externalRequest != 0) return;
        loadEnvironment();
        if (androidx.preference.PreferenceManager.getDefaultSharedPreferences(this).getBoolean("rootwifi", false)) {
            markRootHotspotReady();
            prerequisitesResolved(true);
            return;
        }
        prerequisitesResolved(false);
        if (model().snapshot().state != SessionController.State.HOTSPOT_ACTION_REQUIRED) return;
        if (Build.VERSION.SDK_INT < 36) {
            if (!hotspotSettingsOffered) openHotspotSettings();
        } else if (hotspotFresh) resolveHotspot();
        else if (!checkingHotspot) {
            stopHotspotObservation();
            observeHotspotWhileVisible();
        }
    }

    private void refreshStatus() {
        loadEnvironment();
        if (androidx.preference.PreferenceManager.getDefaultSharedPreferences(this).getBoolean("rootwifi", false)) markRootHotspotReady();
        else if (Build.VERSION.SDK_INT >= 36 && callback == null) observeHotspotWhileVisible();
        render(); updateDiagnostics();
    }

    private void resolveHotspot() {
        if (!preparationPending() || externalRequest != 0
                || model().snapshot().state == SessionController.State.AA_ACTION_REQUIRED) return;
        if (androidx.preference.PreferenceManager.getDefaultSharedPreferences(this).getBoolean("rootwifi", false)) {
            markRootHotspotReady();
            prerequisitesResolved(true);
            return;
        }
        prerequisitesResolved(hotspotReady);
        if (!hotspotReady && !hotspotSettingsOffered) openHotspotSettings();
    }

    @RequiresApi(36) private void observeHotspotWhileVisible() {
        if (androidx.preference.PreferenceManager.getDefaultSharedPreferences(this).getBoolean("rootwifi", false)) { markRootHotspotReady(); return; }
        checkingHotspot = true;
        hotspotFresh = false;
        final int request = ++hotspotObservation;
        render();
        try {
            tethering = getSystemService(TetheringManager.class);
            if (tethering == null) throw new IllegalStateException("No tethering service");
            callback = new TetheringManager.TetheringEventCallback() {
                @Override public void onTetheredInterfacesChanged(Set<TetheringInterface> interfaces) {
                    if (request != hotspotObservation) return;
                    boolean wifi = false;
                    for (TetheringInterface iface : interfaces) {
                        if (iface != null && iface.getType() == TetheringManager.TETHERING_WIFI) { wifi = true; break; }
                    }
                    checkingHotspot = false;
                    hotspotKnown = true; hotspotReady = wifi;
                    hotspotFresh = true; hotspotAt = SystemClock.elapsedRealtime();
                    resolveHotspot(); render(); updateDiagnostics();
                }
            };
            tethering.registerTetheringEventCallback(getMainExecutor(), callback);
            handler.postDelayed(() -> {
                if (request == hotspotObservation && checkingHotspot) {
                    checkingHotspot = false;
                    hotspotKnown = false;
                    if (preparationPending() && externalRequest == 0
                            && model().snapshot().state == SessionController.State.HOTSPOT_ACTION_REQUIRED
                            && !hotspotSettingsOffered) openHotspotSettings();
                    render(); updateDiagnostics();
                }
            }, 5000L);
        } catch (RuntimeException denied) {
            stopHotspotObservation();
            hotspotKnown = false;
            render();
            if (preparationPending() && externalRequest == 0 && !hotspotSettingsOffered
                    && model().snapshot().state == SessionController.State.HOTSPOT_ACTION_REQUIRED) openHotspotSettings();
        }
    }

    private void stopHotspotObservation() {
        ++hotspotObservation;
        checkingHotspot = false;
        hotspotFresh = false;
        if (Build.VERSION.SDK_INT >= 36 && tethering != null && callback != null) {
            try { tethering.unregisterTetheringEventCallback(callback); } catch (RuntimeException ignored) {}
        }
        callback = null; tethering = null;
    }

    private void openHotspotSettings() {
        if (!preparationPending() || externalRequest != 0) return;
        if (androidx.preference.PreferenceManager.getDefaultSharedPreferences(this).getBoolean("rootwifi", false)) { checkHotspot(); return; }
        hotspotSettingsOffered = true;
        if (it.cpeb.teslaa.accessibility.AaAccessibilityController.ready(this))
            it.cpeb.teslaa.accessibility.HotspotAccessibilityController.beginEnable(this,
                () -> preparationPending() && externalRequest == HOTSPOT_SETTINGS,
                () -> {
                    // Finish only the settings activity launched by this dashboard for this request.
                    if (externalRequest != HOTSPOT_SETTINGS) return;
                    finishOwnedSettings(HOTSPOT_SETTINGS);
                    hotspotFresh = false;
                    checkHotspot();
                    render();
                });
        if (!openHotspotForResult(HOTSPOT_SETTINGS))
            preparationFailed(SessionFailure.HOTSPOT_SETTINGS.name());
    }

    /** Both Start and Stop use an Activity-owned request, never a separate Settings task. */
    private boolean openHotspotForResult(int request) {
        for (String action : new String[]{"com.android.settings.WIFI_TETHER_SETTINGS", "android.settings.TETHER_SETTINGS"}) {
            try {
                openForResult(new Intent(action).setPackage("com.android.settings"), request);
                return true;
            } catch (RuntimeException unavailable) {
                it.cpeb.teslaa.helpers.Log.w("WebAA-Hotspot", "HOTSPOT_SETTINGS_LAUNCH_FAILED", unavailable);
            }
        }
        return false;
    }

    private boolean finishOwnedSettings(int request) {
        if (externalRequest != request) return false;
        int resultCode = ownedResultCode != 0 ? ownedResultCode : request;
        if (automationAccess.get() == this && automationRequest(request)) automationAccess.clear();
        externalRequest = 0;
        ownedResultCode = 0;
        String tag = request == AA_AUTO_START_SETTINGS || request == AA_AUTO_STOP_SETTINGS
                ? "WebAA-AA" : "WebAA-Hotspot";
        String event = request == AA_AUTO_START_SETTINGS || request == AA_AUTO_STOP_SETTINGS
                ? "AA_SETTINGS" : "HOTSPOT_SETTINGS";
        try {
            finishActivity(resultCode);
            it.cpeb.teslaa.helpers.Log.i(tag, event + "_FINISH_REQUEST code=" + request);
            return true;
        } catch (RuntimeException unavailable) {
            it.cpeb.teslaa.helpers.Log.w(tag, event + "_FINISH_FAILED", unavailable);
            return false;
        }
    }

    private void reconcileOwnedAutomation() {
        SessionController.Snapshot state = model().snapshot();
        if (externalRequest == AA_AUTO_START_SETTINGS &&
                (automationSettingsOwner != state.generation || state.state != SessionController.State.STARTING
                        || state.serverReachedAt >= 0)) {
            automationSettingsOwner = -1;
            finishOwnedSettings(AA_AUTO_START_SETTINGS);
        } else if (externalRequest == AA_AUTO_STOP_SETTINGS &&
                (automationSettingsOwner != state.generation ||
                        !it.cpeb.teslaa.accessibility.AaAccessibilityStopController.pendingFor(state.generation))) {
            automationSettingsOwner = -1;
            finishOwnedSettings(AA_AUTO_STOP_SETTINGS);
        } else if (externalRequest == HOTSPOT_STOP_SETTINGS &&
                (automationSettingsOwner != state.generation ||
                        !it.cpeb.teslaa.accessibility.HotspotAccessibilityController.pendingDisableFor(state.generation))) {
            automationSettingsOwner = -1;
            finishOwnedSettings(HOTSPOT_STOP_SETTINGS);
        }
    }

    private void restoreAutomationOwner() {
        if (automationRequest(externalRequest) && automationSettingsOwner >= 0
                && automationSettingsOwner == model().snapshot().generation && automationOwner() == null)
            automationAccess = new java.lang.ref.WeakReference<>(this);
    }

    private static boolean automationRequest(int request) {
        return request == AA_AUTO_START_SETTINGS || request == AA_AUTO_STOP_SETTINGS || request == HOTSPOT_STOP_SETTINGS;
    }

    private static SessionDashboardActivity automationOwner() {
        SessionDashboardActivity activity = automationAccess.get();
        return activity != null && !activity.isDestroyed() && !activity.isFinishing()
                && automationRequest(activity.externalRequest) ? activity : null;
    }

    public static boolean canOpenAutomationSettings() {
        SessionDashboardActivity activity = pendingAccess.get();
        return automationOwner() == null && activity != null && activity.resumed && !activity.isFinishing()
                && !activity.isDestroyed() && activity.externalRequest == 0;
    }

    public static boolean isHotspotShutdownOpen(long owner) {
        SessionDashboardActivity activity = automationOwner();
        return activity != null && activity.automationSettingsOwner == owner
                && activity.externalRequest == HOTSPOT_STOP_SETTINGS;
    }

    /** A framework result by itself may precede the actual foreground transition. */
    public static boolean hotspotShutdownDashboardResumed(long owner) {
        SessionDashboardActivity activity = automationOwner();
        return isHotspotShutdownOpen(owner) && activity != null && activity.resumed && activity.hasWindowFocus();
    }

    public static boolean openHotspotForShutdown(long owner) {
        SessionDashboardActivity activity = pendingAccess.get();
        if (!canOpenAutomationSettings() || activity == null
                || activity.model().snapshot().generation != owner
                || !it.cpeb.teslaa.accessibility.HotspotAccessibilityController.pendingDisableFor(owner)) return false;
        activity.automationSettingsOwner = owner;
        if (activity.openHotspotForResult(HOTSPOT_STOP_SETTINGS)) return true;
        activity.automationSettingsOwner = -1;
        return false;
    }

    public static void finishHotspotShutdown(long owner) {
        finishAutomationSettings(owner, HOTSPOT_STOP_SETTINGS);
    }

    /** AA automation uses the same Activity-owned request and cleanup as hotspot. */
    public static boolean openAaAutomationSettings(long owner, boolean stop) {
        SessionDashboardActivity activity = pendingAccess.get();
        if (!canOpenAutomationSettings() || activity == null) return false;
        SessionController.Snapshot state = activity.model().snapshot();
        if (state.generation != owner || (stop
                ? !it.cpeb.teslaa.accessibility.AaAccessibilityStopController.pendingFor(owner)
                : state.state != SessionController.State.STARTING || state.serverReachedAt >= 0)) return false;
        activity.automationSettingsOwner = owner;
        try {
            activity.openForResult(aaSettingsIntent(), stop ? AA_AUTO_STOP_SETTINGS : AA_AUTO_START_SETTINGS);
            return true;
        } catch (RuntimeException unavailable) {
            activity.automationSettingsOwner = -1;
            it.cpeb.teslaa.helpers.Log.w("WebAA-AA", "AA_SETTINGS_LAUNCH_FAILED", unavailable);
            return false;
        }
    }

    public static boolean isAaAutomationSettingsOpen(long owner, boolean stop) {
        SessionDashboardActivity activity = automationOwner();
        return activity != null && activity.automationSettingsOwner == owner
                && activity.externalRequest == (stop ? AA_AUTO_STOP_SETTINGS : AA_AUTO_START_SETTINGS);
    }

    public static void finishAaAutomationSettings(long owner, boolean stop) {
        finishAutomationSettings(owner, stop ? AA_AUTO_STOP_SETTINGS : AA_AUTO_START_SETTINGS);
    }

    private static void finishAutomationSettings(long owner, int request) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            new Handler(Looper.getMainLooper()).post(() -> finishAutomationSettings(owner, request));
            return;
        }
        SessionDashboardActivity activity = automationOwner();
        if (activity == null || activity.automationSettingsOwner != owner
                || activity.externalRequest != request) return;
        activity.automationSettingsOwner = -1;
        activity.finishOwnedSettings(request);
        if (request == AA_AUTO_START_SETTINGS || request == AA_AUTO_STOP_SETTINGS) {
            // A foreign task may remain visible even after finishActivity().
            activity.handler.post(() -> {
                if (pendingAccess.get() == activity && !activity.isDestroyed()
                        && activity.model().snapshot().generation == owner && activity.externalRequest == 0)
                    it.cpeb.teslaa.accessibility.AaAccessibilityService.returnFromOwnedAaSettings(owner);
            });
        }
    }

    private void startPrepared() {
        if (!startRequested || externalRequest != 0 || model().snapshot().state != SessionController.State.READY) return;
        loadEnvironment();
        if (!installed) { prerequisitesResolved(false); return; }
        SharedPreferences preferences = getSharedPreferences(getPackageName() + "_preferences", MODE_PRIVATE);
        if (preferences.getBoolean("usevpn", true)) {
            Intent consent = VpnService.prepare(this);
            if (consent != null) {
                try { openForResult(consent, VPN_CONSENT); }
                catch (RuntimeException unavailable) { preparationFailed(it.cpeb.teslaa.session.SessionFailure.VPN_CONSENT.name()); }
                return;
            }
        }
        clearStartRequest();
        SessionRuntime.startPrepared(this, local);
        render();
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request >= FIRST_OWNED_RESULT_CODE && request <= 65534) {
            if (request != ownedResultCode) return;
            request = externalRequest;
            if (!automationRequest(request)) ownedResultCode = 0;
        }
        if (request == AA_AUTO_START_SETTINGS || request == AA_AUTO_STOP_SETTINGS) {
            // A foreign single-task Activity can return RESULT_CANCELED while its
            // window is still in front. Only the generation-owned automation
            // controller may finish its logical request (success, retry or timeout).
            if (externalRequest == request)
                it.cpeb.teslaa.helpers.Log.i("WebAA-AA", "AA_SETTINGS_RESULT code=" + request);
            return;
        }
        if (request == HOTSPOT_STOP_SETTINGS) {
            if (externalRequest == request)
                it.cpeb.teslaa.accessibility.HotspotAccessibilityController.shutdownSettingsReturned(automationSettingsOwner);
            return;
        }
        if (request == ACCESS_APP_INFO && request == externalRequest) {
            externalRequest = 0;
            automationOpenedAt = SystemClock.elapsedRealtime();
            try { openForResult(it.cpeb.teslaa.accessibility.AccessibilitySettingsNavigation.settingsIntent(this), AUTOMATION_SETUP); }
            catch (RuntimeException unavailable) { showAccessibilityHelp(); }
            return;
        }
        if (request == STARTUP_VPN && request == externalRequest) {
            externalRequest = 0;
            vpnReviewed = true;
            prepare();
            return;
        }
        if (request == AUTOMATION_SETUP && request == externalRequest) {
            externalRequest = 0;
            if (true && it.cpeb.teslaa.accessibility.AaAccessibilityController.ready(this)) prepare();
            else showAccessibilityHelp();
            return;
        }
        if (!preparationPending() || request != externalRequest) return;
        externalRequest = 0;
        if (request == AA_SETTINGS) { continueAfterAaSettings(); }
        else if (request == HOTSPOT_SETTINGS) {
            if (true)
                it.cpeb.teslaa.accessibility.HotspotAccessibilityController.cancelEnable();
            checkHotspot();
        }
        else if (request == VPN_CONSENT) {
            if (model().snapshot().state != SessionController.State.READY) return;
            if (result == RESULT_OK && VpnService.prepare(this) == null) {
                if (Build.VERSION.SDK_INT >= 36 && !androidx.preference.PreferenceManager.getDefaultSharedPreferences(this).getBoolean("rootwifi", false)) checkHotspot();
                else startPrepared();
            }
            else preparationFailed(it.cpeb.teslaa.session.SessionFailure.VPN_DENIED.name());
        }
    }

    private void stop() {
        clearStartRequest(); SessionRuntime.stopFromUser(this); render();
    }

    private void render() {
        if (root == null) return;
        SessionController.Snapshot current = model().snapshot();
        boolean aaStopPending = it.cpeb.teslaa.accessibility.AaAccessibilityStopController.pendingFor(current.generation);
        boolean shutdownPending = SessionRuntime.shutdownPending(current.generation);
        boolean deferredStop = SessionRuntime.deferredShutdown(current.generation);
        boolean aaStopUnconfirmed = it.cpeb.teslaa.accessibility.AaAccessibilityStopController.isUnconfirmed(this);
        if (startRequested && !preparationPending()) clearStartRequest();
        scheduleWatch(current);
        String key = current.state + ":" + current.generation + ":" + shutdownPending + ":" + deferredStop + ":" + aaStopPending + ":" + aaStopUnconfirmed + ":" + current.error + ":" + current.restartPending + ":" + checkingHotspot + ":" + current.cleanupRequired + ":" + startRequested + ":" + version
            + ":" + environmentChecked + ":" + hotspotKnown + ":" + hotspotReady + ":" + hotspotFresh
            + ":" + current.stage + ":" + current.attempts + ":" + current.browserClients
            + ":" + (current.firstAckAt >= 0) + ":" + (current.serverReachedAt >= 0)
            + ":" + current.errorType + ":" + installed + ":" + local + ":" + externalRequest + ":" + accessDialog
            + ":" + (current.state == SessionController.State.STARTING && current.stage != SessionController.Stage.WAITING_BROWSER
                ? Math.min(45, Math.max(0, (SystemClock.elapsedRealtime() - current.startedAt) / 1000)) : 0);
        if (key.equals(rendered)) return;
        rendered = key;
        secondary.setVisibility(View.GONE); cancel.setVisibility(View.GONE);
        primary.setEnabled(externalRequest == 0 && !accessDialog);
        primary.setIconResource(R.drawable.ui_play_arrow);
        ViewCompat.setBackgroundTintList(primary, ColorStateList.valueOf(getColor(R.color.ui_accent)));
        sessionIcon.setImageResource(R.drawable.ui_link_off);
        sessionIcon.setImageTintList(ColorStateList.valueOf(getColor(R.color.ui_muted)));
        if (shutdownPending) {
            heading(R.string.ui_stopping_title, deferredStop ? R.string.ui_stop_wait_unlock : R.string.ui_stopping_description);
            if (deferredStop) action(secondary, R.string.ui_start, this::beginStart);
            action(primary, R.string.ui_stopping, () -> {});
            primary.setIconResource(R.drawable.ui_stop);
            primary.setEnabled(false);
            sessionIcon.setImageResource(R.drawable.ui_stop);
        } else if (aaStopUnconfirmed && current.state == SessionController.State.IDLE) {
            heading(R.string.ui_aa_stop_unconfirmed_title, R.string.ui_aa_stop_unconfirmed_description);
            action(primary, R.string.ui_open_aa, this::openAaStopSettings);
            action(secondary, R.string.ui_start, this::beginStart);
            sessionIcon.setImageResource(R.drawable.ui_error);
            sessionIcon.setImageTintList(ColorStateList.valueOf(getColor(R.color.ui_error_color)));
        } else switch (current.state) {
            case IDLE:
                heading(R.string.ui_idle_title, R.string.ui_idle_description);
                action(primary, R.string.ui_start, this::beginStart); break;
            case AA_ACTION_REQUIRED:
                heading(R.string.ui_aa_title, R.string.ui_aa_description);
                action(primary, R.string.ui_open_aa, this::openAaSettings);
                action(secondary, R.string.ui_confirm_aa, this::continueAfterAaSettings);
                action(cancel, R.string.ui_cancel, this::stop); break;
            case HOTSPOT_ACTION_REQUIRED:
                heading(checkingHotspot ? R.string.ui_checking_title : R.string.ui_hotspot_title,
                    checkingHotspot ? R.string.ui_checking_description : R.string.ui_hotspot_description);
                action(primary, R.string.ui_open_hotspot, this::openHotspotSettings);
                if (!checkingHotspot) action(secondary, R.string.ui_check_again, this::checkHotspot);
                if (Build.VERSION.SDK_INT < 36) action(secondary, R.string.ui_confirm_hotspot, () -> {
                    hotspotKnown = true; hotspotReady = true; prerequisitesResolved(true);
                });
                action(cancel, R.string.ui_cancel, this::stop); break;
            case READY:
                heading(R.string.ui_ready_title, current.restartPending ? R.string.ui_restart_description : R.string.ui_ready_description);
                action(primary, startRequested ? R.string.ui_cancel : R.string.ui_start, startRequested ? this::stop : this::beginStart);
                if (!startRequested) action(cancel, R.string.ui_cancel, this::stop);
                break;
            case STARTING:
                if (current.stage == SessionController.Stage.WAITING_BROWSER)
                    heading(R.string.ui_browser_unknown, R.string.ui_running_description);
                else {
                    heading(R.string.ui_starting_title, R.string.ui_starting_description);
                    description.setText(getString(R.string.ui_start_progress, stageText(current.stage),
                        Math.min(45, Math.max(0, (SystemClock.elapsedRealtime() - current.startedAt) / 1000)), current.attempts));
                }
                stopAction(); sessionIcon.setImageResource(R.drawable.ui_sync); break;
            case RUNNING:
                heading(R.string.ui_running_title, R.string.ui_running_description);
                stopAction(); sessionIcon.setImageResource(R.drawable.ui_check_circle);
                sessionIcon.setImageTintList(ColorStateList.valueOf(getColor(R.color.ui_success))); break;
            case STOPPING:
                heading(R.string.ui_stopping_title, R.string.ui_stopping_description);
                action(primary, R.string.ui_stopping, () -> {});
                primary.setIconResource(R.drawable.ui_stop); primary.setEnabled(false);
                sessionIcon.setImageResource(R.drawable.ui_stop); break;
            case ERROR:
                title.setText(R.string.ui_error_title); description.setText(SessionText.error(this, current.error));
                if (SessionFailure.HANDSHAKE.name().equals(current.error)
                        && current.stage == SessionController.Stage.HELLO
                        && java.util.Arrays.asList(current.errorType.split(" ← ")).contains("SocketTimeoutException")) {
                    title.setText(R.string.ui_hello_timeout_title);
                    description.setText(R.string.error_hello_timeout);
                } else if (SessionFailure.HANDSHAKE.name().equals(current.error) && current.serverReachedAt >= 0)
                    description.setText(getString(R.string.error_handshake_stage, stageText(current.stage)));
                action(primary, current.cleanupRequired ? R.string.ui_stopping : R.string.ui_retry, this::beginStart);
                primary.setEnabled(!current.cleanupRequired);
                if (!current.cleanupRequired && (current.error.startsWith("AA_CERT_") || current.error.startsWith("BROWSER_CERT_"))) {
                    action(primary, R.string.ui_settings, () -> startActivity(new Intent(this, MainActivity.class)));
                } else if (installed && local && !current.cleanupRequired) {
                    action(secondary, R.string.ui_open_aa, this::openAaForRecovery);
                }
                action(cancel, R.string.ui_reset, this::stop);
                sessionIcon.setImageResource(R.drawable.ui_error);
                sessionIcon.setImageTintList(ColorStateList.valueOf(getColor(R.color.ui_error_color))); break;
        }
        aaStatus.setText(aaStopPending ? R.string.ui_stopping
            : aaStopUnconfirmed && current.state == SessionController.State.IDLE
                ? R.string.ui_aa_stop_unconfirmed_status : aaText(current));
        hotspotStatus.setText(checkingHotspot ? getString(R.string.ui_checking) : !hotspotKnown ? getString(R.string.ui_unchecked)
            : getString(hotspotReady ? R.string.ui_on : R.string.ui_off) + "\n" + getString(hotspotFresh ? R.string.ui_live : R.string.ui_last_known));
        serviceStatus.setText(serviceText(current.state));
        browserStatus.setText(current.browserClients > 0 && current.firstAckAt >= 0 && current.active() ? R.string.ui_connected
            : current.state == SessionController.State.RUNNING || current.stage == SessionController.Stage.WAITING_BROWSER
                ? R.string.ui_browser_unknown : R.string.ui_no_session);
    }

    private void heading(int headline, int detail) { title.setText(headline); description.setText(detail); }
    private void action(Button button, int label, Runnable work) {
        button.setText(label); button.setOnClickListener(v -> work.run()); button.setVisibility(View.VISIBLE);
    }
    private void stopAction() {
        action(primary, R.string.ui_stop, this::stop);
        primary.setIconResource(R.drawable.ui_stop);
        ViewCompat.setBackgroundTintList(primary, ColorStateList.valueOf(getColor(R.color.ui_error_color)));
    }
    private int serviceText(SessionController.State state) {
        return switch (state) {
            case STARTING -> R.string.ui_connecting;
            case RUNNING -> R.string.ui_connected;
            case STOPPING -> R.string.ui_stopping;
            case ERROR -> R.string.ui_error;
            default -> R.string.ui_stopped;
        };
    }
    private int aaText(SessionController.Snapshot current) {
        if (!environmentChecked) return R.string.ui_unchecked;
        if (!installed) return R.string.ui_not_installed;
        if (current.state == SessionController.State.RUNNING) return R.string.ui_connected;
        if ((current.state == SessionController.State.STARTING || current.state == SessionController.State.ERROR)
                && current.serverReachedAt >= 0) return R.string.ui_server_reached;
        if (current.state == SessionController.State.STARTING) return R.string.ui_checking;
        if (current.state == SessionController.State.ERROR && current.attempts > 0) return R.string.ui_server_no_response;
        return R.string.ui_available;
    }

    private String stageText(SessionController.Stage stage) {
        return getString(switch (stage) {
            case PREPARING -> R.string.ui_stage_preparing;
            case CONNECTING -> R.string.ui_stage_connecting;
            case HANDSHAKE -> R.string.ui_stage_handshake;
            case CREDENTIALS -> R.string.ui_stage_credentials;
            case HELLO -> R.string.ui_stage_hello;
            case TLS -> R.string.ui_stage_tls;
            case AUTHENTICATING -> R.string.ui_stage_authenticating;
            case CONNECTED -> R.string.ui_connected;
            case WAITING_BROWSER -> R.string.ui_browser_unknown;
        });
    }

    private String age(long elapsed) {
        return elapsed < 0 ? getString(R.string.ui_unchecked)
            : getString(R.string.ui_age, Math.max(0, (SystemClock.elapsedRealtime() - elapsed) / 1000));
    }

    private String energyDiagnostics() {
        // Sticky battery intent needs no registered receiver or background polling.
        android.content.Intent battery = registerReceiver(null,
            new android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED));
        int level = battery == null ? -1 : battery.getIntExtra(android.os.BatteryManager.EXTRA_LEVEL, -1);
        int scale = battery == null ? -1 : battery.getIntExtra(android.os.BatteryManager.EXTRA_SCALE, -1);
        int temp = battery == null ? -1 : battery.getIntExtra(android.os.BatteryManager.EXTRA_TEMPERATURE, -1);
        int plugged = battery == null ? -1 : battery.getIntExtra(android.os.BatteryManager.EXTRA_PLUGGED, -1);
        int charging = battery == null ? -1 : battery.getIntExtra(android.os.BatteryManager.EXTRA_STATUS, -1);
        android.os.PowerManager power = getSystemService(android.os.PowerManager.class);
        int thermal = Build.VERSION.SDK_INT >= 29 && power != null ? power.getCurrentThermalStatus() : -1;
        String thermalLabel = switch (thermal) {
            case android.os.PowerManager.THERMAL_STATUS_NONE -> "NONE";
            case android.os.PowerManager.THERMAL_STATUS_LIGHT -> "LIGHT";
            case android.os.PowerManager.THERMAL_STATUS_MODERATE -> "MODERATE";
            case android.os.PowerManager.THERMAL_STATUS_SEVERE -> "SEVERE";
            case android.os.PowerManager.THERMAL_STATUS_CRITICAL -> "CRITICAL";
            case android.os.PowerManager.THERMAL_STATUS_EMERGENCY -> "EMERGENCY";
            case android.os.PowerManager.THERMAL_STATUS_SHUTDOWN -> "SHUTDOWN";
            default -> "UNKNOWN";
        };
        String chargingLabel = switch (charging) {
            case android.os.BatteryManager.BATTERY_STATUS_CHARGING -> "CHARGING";
            case android.os.BatteryManager.BATTERY_STATUS_FULL -> "FULL";
            case android.os.BatteryManager.BATTERY_STATUS_DISCHARGING -> "DISCHARGING";
            case android.os.BatteryManager.BATTERY_STATUS_NOT_CHARGING -> "NOT_CHARGING";
            default -> "UNKNOWN";
        };
        String source = switch (plugged) {
            case android.os.BatteryManager.BATTERY_PLUGGED_AC -> "AC";
            case android.os.BatteryManager.BATTERY_PLUGGED_USB -> "USB";
            case android.os.BatteryManager.BATTERY_PLUGGED_WIRELESS -> "WIRELESS";
            case android.os.BatteryManager.BATTERY_PLUGGED_DOCK -> "DOCK";
            case 0 -> "NONE";
            default -> "UNKNOWN";
        };
        String percent = level >= 0 && scale > 0 ? (100 * level / scale) + "%" : "unknown";
        String degrees = temp >= 0 ? String.format(java.util.Locale.getDefault(), "%.1f°C", temp / 10.0d) : "unknown";
        String result = getString(R.string.ui_energy_report, percent, degrees,
            chargingLabel, source, power != null && power.isPowerSaveMode() ? getString(R.string.ui_on) : getString(R.string.ui_off),
            thermalLabel + (thermal >= 0 ? " (" + thermal + ")" : ""));
        if (thermal >= android.os.PowerManager.THERMAL_STATUS_SEVERE)
            result += "\n" + getString(R.string.ui_energy_hot_warning);
        return result;
    }

    private java.text.DateFormat diagnosticTimeFormat, diagnosticDateFormat;

    private String[] diagnosticSections() {
        if (diagnosticTimeFormat == null) {
            java.util.Locale locale = getResources().getConfiguration().getLocales().get(0);
            diagnosticTimeFormat = java.text.DateFormat.getTimeInstance(java.text.DateFormat.MEDIUM, locale);
            diagnosticDateFormat = java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.SHORT, java.text.DateFormat.MEDIUM, locale);
        }
        SessionController.Snapshot current = model().snapshot();
        SessionController.Snapshot completed = model().lastCompleted();
        SessionController.Snapshot evidence = !current.active() && completed != null
                && completed.generation == current.generation ? completed : current;
        return new String[]{getString(R.string.ui_diagnostics_details,
            diagnosticTimeFormat.format(new java.util.Date()),
            Build.VERSION.RELEASE, Build.VERSION.SDK_INT, version, getString(aaText(current)), age(environmentAt),
            hotspotStatus.getText(), age(hotspotAt), getString(serviceText(current.state)), current.generation,
            stageText(current.stage), age(current.progressAt), current.attempts,
            getSharedPreferences(getPackageName() + "_preferences", MODE_PRIVATE).getBoolean("usevpn", true) ? getString(R.string.ui_on) : getString(R.string.ui_off),
            getString(current.vpnActive ? R.string.ui_connected : R.string.ui_stopped), browserStatus.getText(),
            current.error.isEmpty() ? getString(R.string.ui_no_error) : current.error + " · " + age(current.errorAt) + "\n" + SessionText.error(this, current.error),
            confirmation().contains("aa_verified_at")
                ? diagnosticDateFormat.format(new java.util.Date(confirmation().getLong("aa_verified_at", 0)))
                : getString(R.string.ui_unchecked),
            current.errorType.isEmpty() ? getString(R.string.ui_unknown) : current.errorType,
            age(current.serverReachedAt))
            + "\n\n" + getString(R.string.ui_aa_server_shutdown) + ": "
            + (it.cpeb.teslaa.accessibility.AaAccessibilityStopController.pendingFor(current.generation)
                ? getString(R.string.ui_stopping)
                : it.cpeb.teslaa.accessibility.AaAccessibilityStopController.isUnconfirmed(this)
                    ? getString(R.string.ui_aa_stop_unconfirmed_status)
                    : it.cpeb.teslaa.accessibility.AaAccessibilityStopController.isConfirmed(this)
                        ? getString(R.string.ui_stopped) : getString(R.string.ui_unchecked)),
            "Browser pipeline (generation " + evidence.generation
            + (evidence != current ? ", completed" : ", current") + "): HTTP /getsocketport " + age(evidence.browserHttpAt)
            + " · WSS " + age(evidence.browserWssAt)
            + " · First video " + age(evidence != current ? evidence.sessionFirstVideoAt : evidence.firstVideoAt)
            + " · Browser ACK " + age(evidence != current ? evidence.sessionFirstAckAt : evidence.firstAckAt)
            + (evidence != current ? "\nLast session: stage=" + evidence.stage + " attempts=" + evidence.attempts
                + " serverReached=" + (evidence.serverReachedAt >= 0) : ""),
            it.cpeb.teslaa.WifiReceiver.diagnosticSummary(this),
            it.cpeb.teslaa.accessibility.HotspotAccessibilityController.diagnosticSummary()
            + "\n" + getString(R.string.credential_presence, 
                getString(it.cpeb.teslaa.sslhelpers.sslEngineBuilder.hasAaIdentity(this) ? R.string.credential_present : R.string.credential_missing),
                getString(it.cpeb.teslaa.sslhelpers.CertManager.hasBrowserIdentity(this) ? R.string.credential_present : R.string.credential_missing)),
            energyDiagnostics(),
            it.cpeb.teslaa.helpers.video.DisplaySettings.diagnostic(androidx.preference.PreferenceManager.getDefaultSharedPreferences(this)),
            (bootstrapAudit.isEmpty() ? "" : bootstrapAudit
                + "\n" + getString(R.string.ui_bootstrap_audit_checked, age(bootstrapAuditAt))),
            getString(R.string.ui_build, it.cpeb.teslaa.BuildConfig.VERSION_NAME)
            + " (" + it.cpeb.teslaa.BuildConfig.VERSION_CODE + ")"
            + "\nSource revision: " + it.cpeb.teslaa.BuildConfig.SOURCE_REVISION
            + "\n\nReport captured at epoch ms: " + System.currentTimeMillis() + "\nProcess PID: " + android.os.Process.myPid()};
    }

    private String diagnosticMessage() {
        return java.util.Arrays.stream(diagnosticSections()).filter(section -> !section.isEmpty())
                .collect(java.util.stream.Collectors.joining("\n\n"));
    }

    private TextView[] diagnosticBodies;
    private final int[] diagnosticLabels = {R.string.ui_diag_session, R.string.ui_diag_pipeline,
            R.string.ui_network, R.string.ui_diag_automation, R.string.ui_diag_energy,
            R.string.ui_display, R.string.ui_diag_technical, R.string.ui_diag_build};

    private int dp(int value) { return Math.round(value * getResources().getDisplayMetrics().density); }

    private View diagnosticContent() {
        android.widget.ScrollView scroll = new android.widget.ScrollView(this);
        android.widget.LinearLayout rows = new android.widget.LinearLayout(this);
        rows.setOrientation(android.widget.LinearLayout.VERTICAL);
        rows.setPadding(dp(20), dp(8), dp(20), dp(12));
        scroll.addView(rows);
        diagnosticBodies = new TextView[diagnosticLabels.length];
        for (int i = 0; i < diagnosticLabels.length; i++) {
            final int index = i;
            TextView heading = new TextView(this);
            heading.setTextSize(16);
            heading.setTextColor(getColor(R.color.ui_text));
            heading.setTypeface(null, android.graphics.Typeface.BOLD);
            heading.setGravity(android.view.Gravity.CENTER_VERTICAL);
            heading.setMinHeight(dp(48));
            android.util.TypedValue selectable = new android.util.TypedValue();
            getTheme().resolveAttribute(android.R.attr.selectableItemBackground, selectable, true);
            heading.setBackgroundResource(selectable.resourceId);
            ViewCompat.setAccessibilityHeading(heading, true);
            rows.addView(heading);
            TextView body = diagnosticBodies[i] = new TextView(this);
            body.setTextColor(getColor(R.color.ui_muted));
            body.setTextSize(14);
            body.setPadding(0, 0, 0, dp(12));
            body.setTextIsSelectable(true);
            body.setVisibility(i == 0 ? View.VISIBLE : View.GONE);
            rows.addView(body);
            Runnable caption = () -> {
                boolean open = body.getVisibility() == View.VISIBLE;
                heading.setText(getString(diagnosticLabels[index]) + (open ? "  ▴" : "  ▾"));
                ViewCompat.setStateDescription(heading, getString(open ? R.string.ui_section_collapse : R.string.ui_section_expand));
            };
            heading.setOnClickListener(v -> {
                body.setVisibility(body.getVisibility() == View.VISIBLE ? View.GONE : View.VISIBLE);
                caption.run();
            });
            caption.run();
            View line = new View(this);
            line.setBackgroundColor(getColor(R.color.ui_divider));
            rows.addView(line, new android.widget.LinearLayout.LayoutParams(-1, dp(1)));
        }
        refreshDiagnosticBodies();
        return scroll;
    }

    private void refreshDiagnosticBodies() {
        if (diagnosticBodies == null) return;
        String[] sections = diagnosticSections();
        for (int i = 0; i < diagnosticBodies.length; i++) {
            String value = sections[i].isEmpty() ? getString(R.string.ui_unchecked) : sections[i];
            if (!android.text.TextUtils.equals(diagnosticBodies[i].getText(), value))
                diagnosticBodies[i].setText(value);
        }
    }

    private void updateDiagnostics() {
        if (diagnostics != null && diagnostics.isShowing()) refreshDiagnosticBodies();
    }

    private void showDiagnostics() {
        refreshBootstrapAudit();
        refreshStatus();
        diagnostics = new MaterialAlertDialogBuilder(this).setTitle(R.string.ui_diagnostics).setView(diagnosticContent())
            .setPositiveButton(android.R.string.ok, null).setNegativeButton(R.string.ui_refresh, null)
            .setNeutralButton(R.string.ui_export, (dialog, which) -> {
                new MaterialAlertDialogBuilder(this).setItems(new String[]{getString(R.string.ui_copy), getString(R.string.ui_save_journal)},
                    (chooser, selection) -> {
                        if (selection == 0) {
                            android.content.ClipboardManager clipboard = getSystemService(android.content.ClipboardManager.class);
                            if (clipboard != null) clipboard.setPrimaryClip(android.content.ClipData.newPlainText(getString(R.string.ui_diagnostics), diagnosticMessage()));
                        } else {
                            String date = new java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.ROOT).format(new java.util.Date());
                            exportJournal.launch("WebAA-" + it.cpeb.teslaa.BuildConfig.VERSION_CODE + "-" + date + ".txt");
                        }
                    }).show();
            }).create();
        diagnostics.show();
        scheduleWatch(model().snapshot());
        diagnostics.setOnDismissListener(dialog -> {
            diagnosticBodies = null;
            diagnostics = null;
            scheduleWatch(model().snapshot());
        });
        diagnostics.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener(v -> {
            refreshBootstrapAudit(); stopHotspotObservation(); refreshStatus();
        });

    }

    private void refreshBootstrapAudit() {
        bootstrapAudit = AaBootstrapCapabilities.report(this, AaBootstrapCapabilities.inspect(this));
        bootstrapAuditAt = SystemClock.elapsedRealtime();
    }
}
