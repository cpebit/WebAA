package it.cpeb.teslaa.sslhelpers;

import java.security.cert.X509Certificate;

import javax.net.ssl.X509TrustManager;


final class adb
        implements X509TrustManager {
    adb() {
    }

    @Override
    public final void checkClientTrusted(X509Certificate[] arrx509Certificate, String string2) {
        // AAP compatibility trust is intentionally unchanged. Do not serialize
        // or log peer certificate chains. A verified trust anchor is still required
        // before public distribution.
    }

    @Override
    public final void checkServerTrusted(X509Certificate[] arrx509Certificate, String string2) {

    }

    @Override
    public final X509Certificate[] getAcceptedIssuers() {
        return new X509Certificate[0];
    }
}
