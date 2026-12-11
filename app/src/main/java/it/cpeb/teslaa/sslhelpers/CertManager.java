package it.cpeb.teslaa.sslhelpers;

import android.content.Context;
import android.util.AtomicFile;
import androidx.preference.PreferenceManager;
import it.cpeb.teslaa.R;
import it.cpeb.teslaa.helpers.Log;
import it.cpeb.teslaa.helpers.SettingConsts;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.cert.X509Certificate;
import java.util.Collections;
import java.util.Date;
import java.util.Locale;
import javax.net.ssl.HttpsURLConnection;

public final class CertManager {
    private static final String DYNAMIC_SERVER_CRT_NAME = "dynamic-server-cert.p12";
    private static final String TAG = "CertManager";
    private static final int MAX_BYTES = 65536;
    private static final long DAY_MS = 86400000L;
    private static final char[] BROWSER_PASSWORD = "aa".toCharArray();
    private CertManager() {}

    static void validateStore(KeyStore store, char[] password, String hostname, int days)
            throws java.security.KeyStoreException, java.security.NoSuchAlgorithmException,
            java.security.UnrecoverableKeyException, java.security.cert.CertificateException, IOException {
        var aliases = Collections.list(store.aliases());
        String keyAlias = null;
        for (String alias : aliases) {
            if (!store.isKeyEntry(alias)) continue;
            if (keyAlias != null) throw new IOException("Multiple private-key entries");
            keyAlias = alias;
        }
        if (keyAlias == null) throw new IOException("Missing private-key entry");
        // PKCS#12 may decrypt/derive the key on each lookup. Fetch once.
        if (!(store.getKey(keyAlias, password) instanceof PrivateKey key)
                || !(store.getCertificate(keyAlias) instanceof X509Certificate cert))
            throw new IOException("Missing private-key or X.509 certificate entry");
        cert.checkValidity();
        if (days > 0) cert.checkValidity(new Date(System.currentTimeMillis() + days * DAY_MS));
        if (hostname != null) {
            boolean matches = false;
            var names = cert.getSubjectAlternativeNames();
            if (names != null) for (var name : names) {
                if (name.size() >= 2 && Integer.valueOf(2).equals(name.get(0))
                        && hostname.equalsIgnoreCase(String.valueOf(name.get(1)))) matches = true;
            }
            if (!matches) throw new IOException("Browser certificate does not cover API hostname");
        }
        try {
            String algorithm = switch (key.getAlgorithm().toUpperCase(Locale.ROOT)) {
                case "RSA" -> "SHA256withRSA";
                case "EC" -> "SHA256withECDSA";
                default -> throw new IOException("Unsupported identity key algorithm");
            };
            Signature signature = Signature.getInstance(algorithm);
            byte[] challenge = "WebAA identity verification".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            signature.initSign(key);
            signature.update(challenge);
            byte[] proof = signature.sign();
            signature.initVerify(cert.getPublicKey());
            signature.update(challenge);
            if (!signature.verify(proof)) throw new IOException("Private key does not match certificate");
        } catch (GeneralSecurityException invalid) {
            throw new IOException("Cannot verify identity", invalid);
        }
    }

    private static byte[] readIdentity(InputStream stream) throws IOException {
        try (stream; ByteArrayOutputStream buffer = new ByteArrayOutputStream()) {
            byte[] chunk = new byte[4096];
            int length;
            while ((length = stream.read(chunk)) != -1) {
                if (buffer.size() + length > MAX_BYTES) throw new IOException("Identity too large");
                buffer.write(chunk, 0, length);
            }
            return buffer.toByteArray();
        }
    }

    private static KeyStore loadIdentity(byte[] bytes, char[] password, String hostname, int days) throws IOException {
        try {
            KeyStore store = KeyStore.getInstance("PKCS12");
            store.load(new ByteArrayInputStream(bytes), password);
            validateStore(store, password, hostname, days);
            return store;
        } catch (GeneralSecurityException invalid) {
            throw new IOException("Invalid TLS identity", invalid);
        }
    }

    static KeyStore loadAaIdentity(InputStream stream) throws IOException {
        return loadIdentity(readIdentity(stream), sslEngineBuilder.AA_CERT_PASSWORD.toCharArray(), null, 0);
    }

    static char[] browserPassword() { return BROWSER_PASSWORD.clone(); }

    private static String hostname(Context context) {
        return PreferenceManager.getDefaultSharedPreferences(context)
                .getString(SettingConsts.API_HOSTNAME_KEY, SettingConsts.DEFAULT_API_HOSTNAME);
    }

    private static void store(File target, byte[] bytes) throws IOException {
        AtomicFile file = new AtomicFile(target);
        FileOutputStream output = file.startWrite();
        try { output.write(bytes); file.finishWrite(output); }
        catch (IOException | RuntimeException failure) { file.failWrite(output); throw failure; }
    }

    public static synchronized void importIdentity(Context context, InputStream stream, boolean headunit) throws IOException, GeneralSecurityException {
        if (it.cpeb.teslaa.TransporterService.isRunning)
            throw new IOException("Stop WebAA before importing an identity");
        byte[] bytes = readIdentity(stream);
        char[] password = headunit ? sslEngineBuilder.AA_CERT_PASSWORD.toCharArray() : BROWSER_PASSWORD;
        loadIdentity(bytes, password, headunit ? null : hostname(context), 0);
        store(new File(context.getFilesDir(), headunit ? sslEngineBuilder.AA_CERT_FILE : DYNAMIC_SERVER_CRT_NAME), bytes);
    }

    public static boolean hasBrowserIdentity(Context context) {
        return new File(context.getFilesDir(), DYNAMIC_SERVER_CRT_NAME).isFile()
                || R.raw.server != 0;
    }

    /** A bad cached/overridden identity never masks a valid packaged fallback. */
    static KeyStore loadBrowserIdentity(Context context) throws IOException {
        File external = context.getExternalFilesDir(null);
        File[] candidates = { new File(context.getFilesDir(), DYNAMIC_SERVER_CRT_NAME),
                external == null ? null : new File(external, "server.p12") };
        String host = hostname(context);
        for (File candidate : candidates) {
            if (candidate == null || !candidate.isFile()) continue;
            try {
                byte[] bytes = readIdentity(new FileInputStream(candidate));
                return loadIdentity(bytes, BROWSER_PASSWORD, host, 0);
            } catch (IOException invalid) {
                Log.w(TAG, "Ignoring invalid cached browser TLS identity", invalid);
            }
        }
        byte[] bundled = readIdentity(context.getResources().openRawResource(R.raw.server));
        return loadIdentity(bundled, BROWSER_PASSWORD, host, 0);
    }

    /** The worker and transport use the same selection, validation and renewal path. */
    public static void updateServerSslCert(Context context) throws IOException {
        prepareBrowserIdentity(context, false);
    }

    static synchronized KeyStore prepareBrowserIdentity(Context context, boolean allowCurrentOnFailure) throws IOException {
        KeyStore current = null;
        IOException unavailable = null;
        try {
            current = loadBrowserIdentity(context);
            if (hasValidityWindow(current, 7)) return current;
        } catch (IOException invalid) {
            current = null;
            unavailable = invalid;
        }
        try {
            return renewBrowserIdentity(context);
        } catch (IOException failure) {
            if (allowCurrentOnFailure && current != null && hasValidityWindow(current, 0)) {
                Log.w(TAG, "Browser renewal failed; retaining validated local identity", failure);
                return current;
            }
            if (unavailable != null) failure.addSuppressed(unavailable);
            throw failure;
        }
    }

    private static boolean hasValidityWindow(KeyStore store, int days) throws IOException {
        try {
            for (String alias : Collections.list(store.aliases())) {
                if (store.isKeyEntry(alias)) {
                    X509Certificate leaf = (X509Certificate) store.getCertificate(alias);
                    return leaf.getNotAfter().getTime() >= System.currentTimeMillis() + days * DAY_MS;
                }
            }
            throw new IOException("Validated browser identity lost its key entry");
        } catch (java.security.KeyStoreException invalid) {
            throw new IOException("Cannot inspect browser identity", invalid);
        }
    }

    /** Empty preference means the built-in endpoint for the default domain. */
    public static String renewalUrl(Context context) {
        String configured = PreferenceManager.getDefaultSharedPreferences(context)
                .getString(SettingConsts.CRT_URL_KEY, "");
        if (configured != null && !configured.trim().isEmpty()) return configured.trim();
        return SettingConsts.DEFAULT_API_HOSTNAME.equalsIgnoreCase(hostname(context))
                ? SettingConsts.DEFAULT_CRT_URL : "";
    }

    private static KeyStore renewBrowserIdentity(Context context) throws IOException {
        String host = hostname(context);
        String endpoint = renewalUrl(context);
        if (endpoint.isEmpty()) throw new IOException("Custom API hostname requires its own renewal URL");
        URL url = new URL(endpoint);
        if (!"https".equalsIgnoreCase(url.getProtocol()))
            throw new IOException("Certificate renewal requires HTTPS");
        HttpsURLConnection connection = (HttpsURLConnection) url.openConnection();
        connection.setConnectTimeout(5000);
        connection.setReadTimeout(5000);
        connection.setInstanceFollowRedirects(false);
        try {
            if (connection.getResponseCode() != 200)
                throw new IOException("Certificate renewal HTTP " + connection.getResponseCode());
            byte[] bytes = readIdentity(connection.getInputStream());
            KeyStore refreshed = loadIdentity(bytes, BROWSER_PASSWORD, host, 7);
            store(new File(context.getFilesDir(), DYNAMIC_SERVER_CRT_NAME), bytes);
            return refreshed;
        } finally {
            connection.disconnect();
        }
    }
}
