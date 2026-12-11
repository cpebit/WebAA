package it.cpeb.teslaa.sslhelpers;

import android.content.Context;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.security.KeyManagementException;
import java.security.KeyStore;
import java.security.KeyStoreException;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.security.UnrecoverableKeyException;
import java.security.cert.CertificateException;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.TrustManager;

import it.cpeb.teslaa.helpers.Log;
import it.cpeb.teslaa.R;

/**
 * Created by Emil on 25/03/2018.
 */

public class sslEngineBuilder {

    /** Developer-provisioned bundled identity; an imported identity is an optional override. */
    public static final String AA_CERT_FILE = "aa_cert.p12";

    /** Password of the PKCS#12 file (use it with -passout when creating the file, see README). */
    public static final String AA_CERT_PASSWORD = "webaa";

    public static File getAACertFile(Context context) {
        File internal = new File(context.getFilesDir(), AA_CERT_FILE);
        if (internal.isFile()) return internal;
        File external = context.getExternalFilesDir(null);
        return external == null ? internal : new File(external, AA_CERT_FILE);
    }

    public static boolean hasAaIdentity(Context context) {
        return getAACertFile(context).isFile() || R.raw.aa_cert != 0;
    }

    public static SSLEngine Builder(Context context) throws KeyStoreException, CertificateException, NoSuchAlgorithmException, IOException, UnrecoverableKeyException, KeyManagementException {
        File override = getAACertFile(context);
        KeyStore instance = null;
        if (override.isFile()) {
            try {
                instance = CertManager.loadAaIdentity(new FileInputStream(override));
            } catch (IOException invalid) {
                Log.w("SSL", "Ignoring invalid imported Head Unit identity", invalid);
            }
        }
        if (instance == null) {
            instance = CertManager.loadAaIdentity(context.getResources().openRawResource(R.raw.aa_cert));
        }
        SSLEngine engine = createContext(instance, AA_CERT_PASSWORD.toCharArray(), new TrustManager[]{new adb()}).createSSLEngine();
        engine.setEnabledProtocols(new String[]{"TLSv1.2"});
        engine.setNeedClientAuth(true);
        return engine;

    }


    public static SSLContext browserContext(Context context) throws IOException, KeyStoreException,
            NoSuchAlgorithmException, UnrecoverableKeyException, KeyManagementException {
        return createContext(CertManager.prepareBrowserIdentity(context, true), CertManager.browserPassword(), null);
    }

    private static SSLContext createContext(KeyStore store, char[] password, TrustManager[] trustManagers)
            throws NoSuchAlgorithmException, KeyStoreException, UnrecoverableKeyException, KeyManagementException {
        KeyManagerFactory keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keys.init(store, password);
        SSLContext context = SSLContext.getInstance("TLSv1.2");
        context.init(keys.getKeyManagers(), trustManagers, new SecureRandom());
        return context;
    }
}
