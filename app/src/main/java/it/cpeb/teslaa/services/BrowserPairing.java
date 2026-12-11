package it.cpeb.teslaa.services;

import android.app.Activity;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.widget.Toast;
import com.google.zxing.BinaryBitmap;
import com.google.zxing.RGBLuminanceSource;
import com.google.zxing.common.HybridBinarizer;
import com.google.zxing.qrcode.QRCodeReader;
import it.cpeb.teslaa.R;
import it.cpeb.teslaa.session.SessionRuntime;

/** UI-only input adapter. All security state and credential issuance live in BrowserTrust. */
public final class BrowserPairing {
    private BrowserPairing() {}

    static String parse(String value) {
        if (value == null || !value.matches("webaa-pair://approve/[A-Za-z0-9_-]{43}")) return null;
        return value.substring("webaa-pair://approve/".length());
    }

    public static void confirm(Activity activity, String value) {
        if (activity.isFinishing() || activity.isDestroyed()) return;
        String id = parse(value);
        var session = SessionRuntime.controller();
        long generation = session.snapshot().generation;
        if (id == null || !session.acceptsStart(generation) || session.browserHttpAgeMs(generation) != Long.MAX_VALUE
                || !BrowserTrust.canApprove(generation, id)) {
            Toast.makeText(activity, R.string.browser_qr_invalid, Toast.LENGTH_LONG).show();
            return;
        }
        // A deep link or scanned image is untrusted input, never automatic approval.
        new MaterialAlertDialogBuilder(activity).setTitle(R.string.browser_pair_title)
                .setMessage(activity.getString(R.string.browser_qr_confirm, id.substring(id.length() - 6)))
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(android.R.string.ok, (dialog, which) -> {
                    boolean approved;
                    synchronized (session) {
                        approved = session.acceptsStart(generation) && session.browserHttpAgeMs(generation) == Long.MAX_VALUE
                                && BrowserTrust.approve(generation, id);
                    }
                    Toast.makeText(activity, approved ? R.string.browser_qr_approved : R.string.browser_qr_invalid,
                            Toast.LENGTH_LONG).show();
                }).show();
    }

    /** Bounded screenshot decoding; no broad media permission or retained image. */
    public static String decode(Context context, Uri uri) {
        Bitmap bitmap = null;
        try {
            BitmapFactory.Options options = new BitmapFactory.Options();
            options.inJustDecodeBounds = true;
            try (var input = context.getContentResolver().openInputStream(uri)) {
                if (input == null) return null;
                BitmapFactory.decodeStream(input, null, options);
            }
            if (options.outWidth <= 0 || options.outHeight <= 0) return null;
            options.inSampleSize = 1;
            while (Math.max(options.outWidth, options.outHeight) / options.inSampleSize > 2048)
                options.inSampleSize *= 2;
            options.inJustDecodeBounds = false;
            try (var input = context.getContentResolver().openInputStream(uri)) {
                if (input == null) return null;
                bitmap = BitmapFactory.decodeStream(input, null, options);
            }
            if (bitmap == null || bitmap.getWidth() > 2048 || bitmap.getHeight() > 2048) return null;
            int w = bitmap.getWidth(), h = bitmap.getHeight();
            int[] pixels = new int[w * h];
            bitmap.getPixels(pixels, 0, w, 0, 0, w, h);
            return new QRCodeReader().decode(new BinaryBitmap(new HybridBinarizer(
                    new RGBLuminanceSource(w, h, pixels))),
                    java.util.Map.of(com.google.zxing.DecodeHintType.TRY_HARDER, Boolean.TRUE)).getText();
        } catch (Exception invalid) {
            return null;
        } finally {
            if (bitmap != null) bitmap.recycle();
        }
    }
}
