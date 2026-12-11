package it.cpeb.teslaa.accessibility;

import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.provider.Settings;
import android.view.View;
import android.widget.TextView;
import androidx.appcompat.app.AppCompatActivity;
import it.cpeb.teslaa.R;
import it.cpeb.teslaa.session.SessionLanguage;
import java.lang.ref.WeakReference;

/** One explicit consent action; Android service enablement remains user-controlled. */
public final class AaAccessibilitySetupActivity extends AppCompatActivity {
    private static WeakReference<AaAccessibilitySetupActivity> current = new WeakReference<>(null);
    private boolean openedSettings;
    @Override protected void attachBaseContext(Context base) { super.attachBaseContext(SessionLanguage.context(base)); }
    @Override protected void onCreate(Bundle state) {
        SessionLanguage.applyDefault();
        super.onCreate(state);
        current = new WeakReference<>(this);
        openedSettings = state != null && state.getBoolean("opened_settings", false);
        setContentView(R.layout.activity_setup_step);
        androidx.core.view.ViewCompat.setAccessibilityHeading(findViewById(R.id.setup_title), true);
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.setup_root), (view, insets) -> {
            var bars = insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.systemBars() | androidx.core.view.WindowInsetsCompat.Type.displayCutout());
            int pad = Math.round(24 * getResources().getDisplayMetrics().density);
            view.setPadding(pad + bars.left, pad + bars.top, pad + bars.right, pad + bars.bottom);
            return androidx.core.view.WindowInsetsCompat.CONSUMED;
        });
        ((TextView)findViewById(R.id.setup_progress)).setText(getString(R.string.setup_progress, 2));
        ((TextView)findViewById(R.id.setup_title)).setText(R.string.setup_auto_title);
        ((TextView)findViewById(R.id.setup_description)).setText(R.string.setup_auto_body);
        ((TextView)findViewById(R.id.setup_hint)).setText(R.string.setup_auto_hint);
        ((TextView)findViewById(R.id.setup_primary)).setText(R.string.setup_auto_action);
        findViewById(R.id.setup_primary).setOnClickListener(view -> {
            if (AaAccessibilityController.ready(this)) { finish(); return; }
            AaAccessibilityController.recordConsent(this);
            openedSettings = true;
            try { startActivity(it.cpeb.teslaa.accessibility.AccessibilitySettingsNavigation.settingsIntent(this)); }
            catch (RuntimeException unavailable) { openedSettings = false; ((TextView)findViewById(R.id.setup_hint)).setText(R.string.setup_retry); }
        });
        findViewById(R.id.setup_secondary).setOnClickListener(v -> finish());
        findViewById(R.id.setup_details).setOnClickListener(v -> new com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
            .setMessage(R.string.automation_disclosure).setPositiveButton(android.R.string.ok, null).show());
    }
    private void renderReady() {
        if (AaAccessibilityController.ready(this)) {
            if (openedSettings) { setResult(RESULT_OK); finish(); }
            else { ((TextView)findViewById(R.id.setup_primary)).setText(android.R.string.ok); }
        }
    }
    @Override protected void onSaveInstanceState(Bundle state) { state.putBoolean("opened_settings", openedSettings); super.onSaveInstanceState(state); }
    @Override protected void onResume() { super.onResume(); renderReady(); }
    @Override protected void onDestroy() { if (current.get() == this) current.clear(); super.onDestroy(); }
    public static void serviceConnected() {
        AaAccessibilitySetupActivity activity = current.get();
        if (activity != null) activity.runOnUiThread(() -> { if (!activity.isFinishing()) activity.renderReady(); });
    }
}
