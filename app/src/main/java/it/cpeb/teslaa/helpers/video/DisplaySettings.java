package it.cpeb.teslaa.helpers.video;

import android.content.SharedPreferences;

/** One session geometry, frozen by the first consumer (AA discovery or browser handshake). */
public final class DisplaySettings {
    public static final int AUTO_DPI = 0;
    public static final int DEFAULT_DPI = 130;
    public static final int MIN_DPI = 100;
    public static final int MAX_DPI = 300;
    private static volatile Snapshot running;
    private static boolean frozen;
    public static final class Snapshot {
        public final String profile, mode;
        public final int width, height, resolution, dpi, codedWidth, codedHeight, widthMargin, heightMargin;
        Snapshot(String profile, String mode, int width, int height, int resolution, int dpi) {
            this.profile = profile; this.mode = mode;
            this.width = width; this.height = height; this.resolution = resolution; this.dpi = dpi;
            codedWidth = ScreenCalc.getAAScreenWidthFor(resolution);
            codedHeight = ScreenCalc.getAAScreenHeightFor(resolution);
            widthMargin = ScreenCalc.getWidthMargin(resolution, width, height);
            heightMargin = ScreenCalc.getHeightMargin(resolution, width, height);
        }
    }
    public static String profile(SharedPreferences p) { return p.getString("display_profile", "default"); }
    private static String key(String profile, String setting) { return "display_profile." + profile + "." + setting; }
    public static String mode(SharedPreferences p) {
        return ScreenCalc.normalizeMode(p.getString(key(profile(p), "mode"), p.getString("resolution", "auto")));
    }
    public static void mode(SharedPreferences p, String mode) {
        p.edit().putString(key(profile(p), "mode"), mode).apply();
    }
    private static int normalizeDpi(int dpi) {
        return Math.max(MIN_DPI, Math.min(MAX_DPI, dpi));
    }

    private static int dpiPreference(SharedPreferences p, String profile) {
        int value = p.getInt(key(profile, "dpi"), p.getInt("dpi", AUTO_DPI));
        return value == AUTO_DPI ? AUTO_DPI : normalizeDpi(value);
    }

    public static int dpiPreference(SharedPreferences p) { return dpiPreference(p, profile(p)); }

    /** Preserve the preferred 773x601 / 130 DPI landscape scale. Native portrait
     * targets 864 dp on its short content side (1080 px / 200 DPI on Model S).
     * This is a UI-scale policy, not a physical panel-density measurement. */
    private static int effectiveDpi(int preference, int width, int height, int resolution) {
        if (preference != AUTO_DPI) return preference;
        int contentWidth = ScreenCalc.getAAScreenWidthFor(resolution) - ScreenCalc.getWidthMargin(resolution, width, height);
        int contentHeight = ScreenCalc.getAAScreenHeightFor(resolution) - ScreenCalc.getHeightMargin(resolution, width, height);
        boolean portrait = resolution == ScreenCalc.RES_720_PORTRAIT
                || resolution == ScreenCalc.RES_1080_PORTRAIT;
        int shortSide = Math.min(contentWidth, contentHeight);
        double density = portrait ? 160.0 * shortSide / 864.0 : DEFAULT_DPI * shortSide / 601.0;
        return normalizeDpi((int) Math.round(density / 5) * 5);
    }

    private static int configuredDpi(SharedPreferences p, Snapshot geometry) {
        return effectiveDpi(dpiPreference(p, geometry.profile), geometry.width, geometry.height, geometry.resolution);
    }

    public static synchronized void dpi(SharedPreferences p, int dpi) {
        String profile = profile(p);
        int selected = dpi == AUTO_DPI ? AUTO_DPI : normalizeDpi(dpi);
        p.edit().putInt(key(profile, "dpi"), selected).apply();
        // A browser-first session has no negotiated AA geometry yet. Apply
        // immediately there, but never mutate an already advertised config.
        Snapshot session = running;
        if (session != null && !frozen && session.profile.equals(profile)) {
            int effective = configuredDpi(p, session);
            if (session.dpi != effective)
                running = new Snapshot(session.profile, session.mode, session.width, session.height,
                        session.resolution, effective);
        }
    }

    public static int dpi(SharedPreferences p) {
        Snapshot session = running;
        return session != null && session.profile.equals(profile(p)) ? configuredDpi(p, session) : preview(p).dpi;
    }
    public static boolean validSize(int width, int height) {
        return width >= 320 && width <= 7680 && height >= 240 && height <= 4320;
    }
    private static Snapshot load(SharedPreferences p) { return load(p, false); }

    private static Snapshot load(SharedPreferences p, boolean portraitCapable) {
        String profile = profile(p);
        boolean legacy = "default".equals(profile);
        int width = p.getInt(key(profile, "width"), legacy ? p.getInt("stored_width", 1180) : 1180);
        int height = p.getInt(key(profile, "height"), legacy ? p.getInt("stored_height", 860) : 860);
        if (!validSize(width, height)) { width = 1180; height = 860; }
        String chosenMode = mode(p);
        int resolution = ScreenCalc.resolve(chosenMode, width, height, portraitCapable);
        return new Snapshot(profile, chosenMode, width, height, resolution,
            effectiveDpi(dpiPreference(p, profile), width, height, resolution));
    }
    /** Only a UI estimate. Real negotiation always uses the current browser capability. */
    public static Snapshot preview(SharedPreferences p) {
        Snapshot session = running;
        if (session != null && session.profile.equals(profile(p))) return session;
        return load(p, p.getBoolean(key(profile(p), "portrait_capable"), false));
    }

    /** Ambiguous connections must not silently select another remembered vehicle. */
    public static String selectConnectedCar(java.util.Set<String> allowed,
                                            java.util.Set<String> connected, String previous) {
        if (allowed == null || connected == null) return null;
        if (previous != null && allowed.contains(previous) && connected.contains(previous)) return previous;
        String only = null;
        for (String address : connected) {
            if (!allowed.contains(address)) continue;
            if (only != null) return null;
            only = address;
        }
        return only;
    }

    public static synchronized void begin(SharedPreferences p) {
        Snapshot next = load(p);
        running = next;
        frozen = false;
    }
    /** Caller serializes against first HTTP admission with SessionController. */
    public static synchronized boolean pendingDefaultProfile() {
        return running != null && !frozen && "default".equals(running.profile);
    }

    public static synchronized void refreshPendingProfile(SharedPreferences p) {
        if (pendingDefaultProfile()) running = load(p);
    }

    public static synchronized void end() { running = null; frozen = false; }
    public static Snapshot active() { return running; }

    public static Snapshot current(SharedPreferences p) {
        Snapshot session = running;
        return session == null ? load(p) : session;
    }

    public static synchronized Snapshot freeze(SharedPreferences p) {
        if (running == null) return load(p);
        frozen = true;
        return running;
    }

    /** Freeze measured geometry before local AAP discovery; later reports are next-session observations. */
    public static synchronized Snapshot observeAndFreeze(SharedPreferences p, int width, int height) {
        return observeAndFreeze(p, width, height, false);
    }

    public static synchronized Snapshot observeAndFreeze(SharedPreferences p, int width, int height, boolean portraitCapable) {
        Snapshot session = running;
        if (session == null) return load(p);
        if (validSize(width, height)) {
            observe(p, session, width, height);
            if (!frozen && p.getBoolean(key(session.profile, "portrait_capable"), false) != portraitCapable)
                p.edit().putBoolean(key(session.profile, "portrait_capable"), portraitCapable).apply();
            int resolution = ScreenCalc.resolve(session.mode, width, height, portraitCapable);
            if (!frozen && (session.width != width || session.height != height || session.resolution != resolution)) {
                Snapshot actual = new Snapshot(session.profile, session.mode, width, height,
                    resolution, effectiveDpi(dpiPreference(p, session.profile), width, height, resolution));
                running = actual;
            }
        }
        return freeze(p);
    }

    /** Called only after the old AAP reader/writer have been drained. Keep the
     * active car and negotiated viewport; do not load another profile. */
    public static synchronized boolean applySavedDpi(SharedPreferences p, Snapshot expected) {
        if (running != expected || !frozen || !expected.profile.equals(profile(p))) return false;
        int dpi = configuredDpi(p, expected);
        if (dpi == expected.dpi) return false;
        running = new Snapshot(expected.profile, expected.mode, expected.width, expected.height,
                expected.resolution, dpi);
        return true;
    }

    public static boolean observe(SharedPreferences p, Snapshot session, int width, int height) {
        if (!validSize(width, height)) return false;
        // HTTPS requests may repeat on browser reload/resize; avoid flash writes
        // and logs for duplicate observations.
        if (p.getInt(key(session.profile, "width"), -1) == width
                && p.getInt(key(session.profile, "height"), -1) == height) return false;
        p.edit().putInt(key(session.profile, "width"), width)
            .putInt(key(session.profile, "height"), height).apply();
        return true;
    }

    /** Explain the actual session configuration without guessing physical Tesla DPI.
     * Uses the same frozen display and ScreenCalc margins as BuildCarConfig. */
    public static synchronized String diagnostic(SharedPreferences p) {
        Snapshot s = running;
        if (s == null) {
            Snapshot next = preview(p);
            return "AA display: no active negotiation; next profile (estimate)=" + next.profile
                + " mode=" + next.mode + " viewport=" + next.width + "x" + next.height
                + " resolution=" + next.resolution + " DPI=" + next.dpi
                + " dpiMode=" + (dpiPreference(p, next.profile) == AUTO_DPI ? "auto" : "manual");
        }
        int codedWidth = s.codedWidth, codedHeight = s.codedHeight;
        int widthMargin = s.widthMargin, heightMargin = s.heightMargin;
        int contentWidth = codedWidth - widthMargin;
        int contentHeight = codedHeight - heightMargin;
        int observedWidth = p.getInt(key(s.profile, "width"), -1);
        int observedHeight = p.getInt(key(s.profile, "height"), -1);
        String result = (frozen ? "AA negotiated: profile=" : "AA pending negotiation: profile=") + s.profile + " mode=" + s.mode
            + " DPI=" + s.dpi + " codec=" + codedWidth + "x" + codedHeight
            + " margins=" + widthMargin + "x" + heightMargin
            + " content=" + contentWidth + "x" + contentHeight
            + " frozenViewport=" + s.width + "x" + s.height
            + " logicalArea=" + Math.round(contentWidth * 160.0 / s.dpi) + "x"
            + Math.round(contentHeight * 160.0 / s.dpi) + "dp"
            + " dpiMode=" + (dpiPreference(p, s.profile) == AUTO_DPI ? "auto" : "manual")
            + " currentPreferenceDPI=" + configuredDpi(p, s)
            + (frozen && s.dpi != configuredDpi(p, s) ? " (applies next Start)" : "");
        if (validSize(observedWidth, observedHeight)) {
            double scale = Math.min(observedWidth / (double) contentWidth,
                observedHeight / (double) contentHeight);
            int unusedX = (int) Math.round(Math.max(0,
                (observedWidth - contentWidth * scale) / 2));
            int unusedY = (int) Math.round(Math.max(0,
                (observedHeight - contentHeight * scale) / 2));
            result += "\nBrowser last observed=" + observedWidth + "x" + observedHeight
                + "; estimated unused render pixels per side X=" + unusedX
                + " Y=" + unusedY + " (browser contain, not measured AA black pixels)"
                + (observedWidth != s.width || observedHeight != s.height
                    ? "; updated geometry applies next Start" : "");
        } else result += "\nBrowser: no live viewport report yet";
        return result;
    }
}
