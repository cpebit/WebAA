package it.cpeb.teslaa.session;

import android.content.Context;
import it.cpeb.teslaa.R;

public final class SessionText {
    private SessionText() {}
    public static String error(Context context, String code) {
        if (code == null || code.isEmpty()) return context.getString(R.string.ui_no_error);
        try { return context.getString(resource(SessionFailure.valueOf(code))); }
        catch (IllegalArgumentException unknown) { return context.getString(R.string.error_unknown); }
    }
    private static int resource(SessionFailure failure) {
        return switch (failure) {
            case AA_MISSING -> R.string.error_aa_missing;
            case ACCESSIBILITY_REQUIRED -> R.string.error_accessibility_required;
            case START_FAILED -> R.string.error_start_failed;
            case AA_TIMEOUT -> R.string.error_aa_timeout;
            case BACKGROUND_BLOCKED -> R.string.error_background_blocked;
            case AA_SETTINGS -> R.string.error_aa_settings;
            case HOTSPOT_STATUS -> R.string.error_hotspot_status;
            case HOTSPOT_SETTINGS -> R.string.error_hotspot_settings;
            case VPN_CONSENT -> R.string.error_vpn_consent;
            case VPN_DENIED -> R.string.error_vpn_denied;
            case AUDIO -> R.string.error_audio;
            case TRANSPORT -> R.string.error_transport;
            case CLEANUP_TIMEOUT -> R.string.error_cleanup_timeout;
            case CLEANUP_FAILED -> R.string.error_cleanup_failed;
            case LEGACY -> R.string.error_legacy;
            case HANDSHAKE -> R.string.error_handshake;
            case DISCONNECTED -> R.string.error_disconnected;
            case HTTP -> R.string.error_http;
            case WEBSOCKET -> R.string.error_websocket;
            case VPN -> R.string.error_vpn;
            case VPN_REVOKED -> R.string.error_vpn_revoked;
            case WEB_TLS -> R.string.error_web_tls;
            case AA_CERT_MISSING -> R.string.error_aa_cert_missing;
            case AA_CERT_INVALID -> R.string.error_aa_cert_invalid;
            case BROWSER_CERT_MISSING -> R.string.error_browser_cert_missing;
            case BROWSER_CERT_INVALID -> R.string.error_browser_cert_invalid;
            case BROWSER_CAR_REQUIRED -> R.string.error_browser_car_required;
            case UNKNOWN -> R.string.error_unknown;
        };
    }
}
