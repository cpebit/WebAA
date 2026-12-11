package it.cpeb.teslaa.helpers;

import static it.cpeb.teslaa.helpers.Constants.filename;
import android.content.Context;
import androidx.preference.PreferenceManager;
import it.cpeb.teslaa.BuildConfig;
import java.io.File;
import java.io.FileOutputStream;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** App-private, bounded journal; explicit user export only. */
public final class Log {
    private static final long MAX_BYTES = 2L * 1024 * 1024;
    private static File journal;
    private static FileOutputStream outputstream;
    private static long bytesWritten;
    private static final SimpleDateFormat timestamp = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS Z", Locale.ROOT);

    private Log() {}

    public static synchronized void openFile(Context context) {
        // Acceptance journals are independent of ART's debuggable manifest flag.
        if (!BuildConfig.PRIVATE_TEST_JOURNAL && !BuildConfig.DEBUG && !PreferenceManager.getDefaultSharedPreferences(context)
                .getBoolean("enabledebug", false)) return;
        if (outputstream != null) return;
        journal = new File(context.getFilesDir(), filename);
        try {
            outputstream = new FileOutputStream(journal, true);
            bytesWritten = journal.length();
            save("DIAG", "I", "Build=" + BuildConfig.VERSION_NAME + " package=" + context.getPackageName()
                    + " PID=" + android.os.Process.myPid() + " revision=" + BuildConfig.SOURCE_REVISION, "");
        } catch (IOException failure) {
            close();
            android.util.Log.w("DIAG", "Cannot open private journal", failure);
        }
    }

    public static synchronized void close() {
        if (outputstream != null) {
            try { outputstream.close(); }
            catch (IOException ignored) { }
            outputstream = null;
        }
    }

    private static File previous(File file) {
        return new File(file.getParentFile(), file.getName() + ".previous");
    }

    public static void export(Context context, OutputStream output, String report) throws IOException {
        FileInputStream older = null, latest = null;
        long olderLength = 0, latestLength = 0;
        try {
            synchronized (Log.class) {
                File file = new File(context.getFilesDir(), filename);
                File old = previous(file);
                if (old.isFile()) {
                    older = new FileInputStream(old);
                    olderLength = older.getChannel().size();
                }
                if (file.isFile()) {
                    latest = new FileInputStream(file);
                    latestLength = latest.getChannel().size();
                }
            }
            // Opening descriptors under the rotation lock pins the files even
            // if a writer later renames or unlinks them. Copy only the snapshot length.
            output.write((report + "\n\n--- WebAA journal ---\n").getBytes(StandardCharsets.UTF_8));
            byte[] buffer = new byte[8192];
            copySnapshot(older, olderLength, output, buffer);
            copySnapshot(latest, latestLength, output, buffer);
        } finally {
            try { if (older != null) older.close(); }
            finally { if (latest != null) latest.close(); }
        }
    }

    private static void copySnapshot(FileInputStream input, long remaining, OutputStream output,
                                     byte[] buffer) throws IOException {
        while (remaining > 0) {
            int count = input.read(buffer, 0, (int) Math.min(remaining, buffer.length));
            if (count < 0) throw new IOException("Journal changed during export");
            output.write(buffer, 0, count);
            remaining -= count;
        }
    }

    public static void d(String tag, String message) {
        save(tag, "D", message, "");
        android.util.Log.d(tag, message);
    }

    public static void e(String tag, String message) { e(tag, message, null); }
    public static void e(String tag, String message, Throwable failure) {
        save(tag, "E", message, android.util.Log.getStackTraceString(failure));
        android.util.Log.e(tag, message, failure);
    }

    public static void w(String tag, String message) { w(tag, message, null); }
    public static void w(String tag, String message, Throwable failure) {
        save(tag, "W", message, android.util.Log.getStackTraceString(failure));
        android.util.Log.w(tag, message, failure);
    }

    public static void i(String tag, String message) { i(tag, message, null); }
    public static void i(String tag, String message, Throwable failure) {
        save(tag, "I", message, android.util.Log.getStackTraceString(failure));
        android.util.Log.i(tag, message, failure);
    }

    private static synchronized void save(String tag, String level, String message, String stack) {
        if (outputstream == null) return;
        String line = timestamp.format(new Date()) + " " + level + " - " + tag + ": " + message
                + (stack.isEmpty() ? "" : "\n" + stack);
        if (line.length() > 8192) line = line.substring(0, 8192) + " [truncated]";
        byte[] bytes = (line + "\n").getBytes(StandardCharsets.UTF_8);
        try {
            if (bytesWritten + bytes.length > MAX_BYTES) {
                close();
                File old = previous(journal);
                if (old.exists() && !old.delete()) throw new IOException("Cannot rotate journal");
                if (!journal.renameTo(old)) throw new IOException("Cannot rotate journal");
                outputstream = new FileOutputStream(journal);
                bytesWritten = 0;
            }
            outputstream.write(bytes);
            bytesWritten += bytes.length;
        } catch (IOException failure) {
            close();
            android.util.Log.w("DIAG", "Private journal write failed", failure);
        }
    }
}
