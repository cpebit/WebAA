package it.cpeb.teslaa.helpers.video;

import it.cpeb.teslaa.proto.VideoCodecResolutionType;

public class ScreenCalc {

    public static final int RES_720 = 1;
    public static final int RES_1080 = 2;
    public static final int RES_720_PORTRAIT = 3;
    public static final int RES_1080_PORTRAIT = 4;
    public static final String MODE_AUTO = "auto";

    public static String normalizeMode(String mode) {
        if (MODE_AUTO.equals(mode) || "1".equals(mode) || "2".equals(mode)) return mode;
        // Legacy 480p and invalid settings fall back to supported 720p.
        return "1";
    }

    public static String migrateMode(android.content.SharedPreferences prefs) {
        String saved = prefs.getString("resolution", MODE_AUTO);
        String mode = normalizeMode(saved);
        if (!mode.equals(saved)) prefs.edit().putString("resolution", mode).apply();
        return mode;
    }

    public static int resolve(String mode, int width, int height) {
        String selected = normalizeMode(mode);
        if (MODE_AUTO.equals(selected)) {
            // Prefer 720p for Tesla-sized normalized viewports; taller content
            // is fitted proportionally. Larger viewports and manual 1080p remain.
            return width <= 1280 && height <= 960 ? RES_720 : RES_1080;
        }
        return "2".equals(selected) ? RES_1080 : RES_720;
    }

    /** Only a client declaring support for the oriented wire dimensions can
     * negotiate portrait. The established landscape policy remains unchanged. */
    public static int resolve(String mode, int width, int height, boolean portraitCapable) {
        if (!portraitCapable || height <= width) return resolve(mode, width, height);
        int tier = resolve(mode, height, width);
        return tier == RES_1080 ? RES_1080_PORTRAIT : RES_720_PORTRAIT;
    }

    /** Smart Auto 720p uses logical browser area instead of inflating it by
     * DPR. Larger tiers and explicit modes retain their existing geometry. */
    public static boolean preferCssGeometry(String mode, int cssWidth, int cssHeight,
                                             int physicalWidth, int physicalHeight, boolean portraitCapable) {
        if (!MODE_AUTO.equals(mode) || cssWidth < 320 || cssHeight < 240
                || cssWidth > physicalWidth || cssHeight > physicalHeight) return false;
        int tier = resolve(mode, physicalWidth, physicalHeight, portraitCapable);
        return (tier == RES_720 || tier == RES_720_PORTRAIT)
                && resolve(mode, cssWidth, cssHeight, portraitCapable) == tier;
    }

    // CSS pixels and codec pixels are different coordinate spaces.
    public static int normalizeViewport(int cssPixels, double dpr, int maximum) {
        if (cssPixels <= 0 || !Double.isFinite(dpr) || dpr < 0.5 || dpr > 4.0)
            throw new IllegalArgumentException("Invalid browser viewport or DPR");
        long pixels = Math.round(cssPixels * dpr);
        if (pixels <= 0 || pixels > maximum)
            throw new IllegalArgumentException("Viewport exceeds supported bounds");
        return (int) pixels;
    }

    public static int getHeightMargin(int res, int width, int height) {
        int codedWidth = getAAScreenWidthFor(res), codedHeight = getAAScreenHeightFor(res);
        if (codedHeight > height && codedWidth > width) return codedHeight - height;
        float ratio = (float) width / height;
        return ratio > (float) codedWidth / codedHeight
                ? codedHeight - Math.round(codedWidth / ratio) : 0;
    }

    public static int getWidthMargin(int res, int width, int height) {
        int codedWidth = getAAScreenWidthFor(res), codedHeight = getAAScreenHeightFor(res);
        if (codedHeight > height && codedWidth > width) return codedWidth - width;
        float ratio = (float) width / height;
        return ratio <= (float) codedWidth / codedHeight
                ? Math.round(codedWidth - codedHeight * ratio) : 0;
    }

    public static Integer getAAScreenWidthFor(int resolution) {
        return switch (resolution) {
            case RES_1080 -> 1920;
            case RES_720_PORTRAIT -> 720;
            case RES_1080_PORTRAIT -> 1080;
            default -> 1280;
        };
    }

    public static Integer getAAScreenHeightFor(int resolution) {
        return switch (resolution) {
            case RES_1080 -> 1080;
            case RES_720_PORTRAIT -> 1280;
            case RES_1080_PORTRAIT -> 1920;
            default -> 720;
        };
    }

    public static VideoCodecResolutionType getCodec(int resolution) {
        return switch (resolution) {
            case RES_1080 -> VideoCodecResolutionType.VIDEO_1920x1080;
            case RES_720_PORTRAIT -> VideoCodecResolutionType.VIDEO_720x1280;
            case RES_1080_PORTRAIT -> VideoCodecResolutionType.VIDEO_1080x1920;
            default -> VideoCodecResolutionType.VIDEO_1280x720;
        };
    }
}
