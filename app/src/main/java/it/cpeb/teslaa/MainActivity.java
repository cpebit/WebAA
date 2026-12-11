package it.cpeb.teslaa;

import android.content.Context;
import android.os.Bundle;

import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.app.AppCompatDelegate;
import androidx.appcompat.widget.Toolbar;
import androidx.preference.PreferenceManager;

public class MainActivity extends AppCompatActivity {
    // UI visibility only. Never use this process-local flag for authorization.
    private static boolean advancedSettingsVisible;

    public static boolean advancedSettingsVisible() { return advancedSettingsVisible; }
    public static void revealAdvancedSettings() { advancedSettingsVisible = true; }

    @Override
    protected void attachBaseContext(Context base) {
        super.attachBaseContext(it.cpeb.teslaa.session.SessionLanguage.context(base));
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        AppCompatDelegate.setCompatVectorFromResourcesEnabled(true);

        it.cpeb.teslaa.helpers.video.ScreenCalc.migrateMode(
                PreferenceManager.getDefaultSharedPreferences(this));

        super.onCreate(savedInstanceState);

        setContentView(R.layout.activity_main);

        // Set the toolbar as the action bar
        // On Android 15+, the notch completely messes everything up, this fixes it somehow
        Toolbar toolbar = findViewById(R.id.app_toolbar);
        setSupportActionBar(toolbar);
        toolbar.setTitle(R.string.ui_settings);
        toolbar.setNavigationIcon(R.drawable.ui_arrow_back);
        toolbar.setNavigationContentDescription(android.R.string.cancel);
        toolbar.setNavigationOnClickListener(view -> finish());
        androidx.core.view.WindowCompat.setDecorFitsSystemWindows(getWindow(), false);
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.main_layout), (view, windowInsets) -> {
            androidx.core.graphics.Insets bars = windowInsets.getInsets(androidx.core.view.WindowInsetsCompat.Type.systemBars()
                    | androidx.core.view.WindowInsetsCompat.Type.displayCutout());
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom);
            return androidx.core.view.WindowInsetsCompat.CONSUMED;
        });
    }

}
