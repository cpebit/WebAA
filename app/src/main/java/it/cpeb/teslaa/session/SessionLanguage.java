package it.cpeb.teslaa.session;

import android.content.Context;
import androidx.appcompat.app.AppCompatDelegate;
import androidx.core.os.LocaleListCompat;

public final class SessionLanguage {
    private SessionLanguage() {}
    /** An unset per-app language follows Android's system language; do not force English. */
    public static void applyDefault() {
        // Kept for existing Activity call sites. AppCompat handles saved per-app locales.
    }
    public static String current(Context context) {
        LocaleListCompat selected = AppCompatDelegate.getApplicationLocales();
        // Before the first Activity delegate exists, API 33+ still exposes the saved
        // user choice through LocaleManager. Do not overwrite it with our default.
        if (selected.isEmpty() && android.os.Build.VERSION.SDK_INT >= 33) {
            android.app.LocaleManager manager = context.getSystemService(android.app.LocaleManager.class);
            if (manager != null) selected = LocaleListCompat.wrap(manager.getApplicationLocales());
        }
        String language = selected.isEmpty()
            ? context.getResources().getConfiguration().getLocales().get(0).getLanguage()
            : selected.get(0).getLanguage();
        return "uk".equals(language) || "de".equals(language) ? language : "en";
    }
    public static Context context(Context context) {
        android.content.res.Configuration config = new android.content.res.Configuration(context.getResources().getConfiguration());
        config.setLocale(java.util.Locale.forLanguageTag(current(context)));
        return context.createConfigurationContext(config);
    }
    public static void select(String language) {
        if (!"uk".equals(language) && !"en".equals(language) && !"de".equals(language)) throw new IllegalArgumentException("Unsupported app language");
        AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags(language));
    }
}
