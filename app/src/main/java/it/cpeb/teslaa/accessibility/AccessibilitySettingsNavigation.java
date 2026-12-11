package it.cpeb.teslaa.accessibility;

import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import java.util.Objects;
import java.util.function.Consumer;

public final class AccessibilitySettingsNavigation {
    private AccessibilitySettingsNavigation() {
    }

    /** Use the service-specific system screen only when Android grants access to it. */
    public static Intent settingsIntent(Context context) {
        Intent details = new Intent("android.settings.ACCESSIBILITY_DETAILS_SETTINGS")
            .putExtra(Intent.EXTRA_COMPONENT_NAME, new android.content.ComponentName(context, AaAccessibilityService.class));
        android.content.pm.ResolveInfo resolved = context.getPackageManager().resolveActivity(details, 0);
        if (resolved != null && resolved.activityInfo != null && resolved.activityInfo.exported) {
            String permission = resolved.activityInfo.permission;
            if (permission == null || context.checkSelfPermission(permission) == android.content.pm.PackageManager.PERMISSION_GRANTED)
                return details;
        }
        return new Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS)
            .putExtra(":settings:fragment_args_key", new android.content.ComponentName(context, AaAccessibilityService.class).flattenToString());
    }

    public static boolean open(Context context) {
        Objects.requireNonNull(context);
        return open(context, context::startActivity);
    }

    static boolean open(Context context, Consumer<Intent> launch) {
        return launch(settingsIntent(context), launch);
    }

    public static boolean openAppInfo(Context context) {
        Objects.requireNonNull(context);
        return openAppInfo(context, context::startActivity);
    }

    static boolean openAppInfo(Context context, Consumer<Intent> launch) {
        return launch(new Intent("android.settings.APPLICATION_DETAILS_SETTINGS", Uri.fromParts("package", context.getPackageName(), null)), launch);
    }

    private static boolean launch(Intent intent, Consumer<Intent> launch) {
        try {
            launch.accept(intent);
            return true;
        } catch (RuntimeException e) {
            return false;
        }
    }
}
