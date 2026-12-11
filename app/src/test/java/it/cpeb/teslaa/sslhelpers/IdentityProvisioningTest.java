package it.cpeb.teslaa.sslhelpers;

import android.app.Application;
import android.content.Context;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import java.io.File;
import java.io.FileOutputStream;
import javax.net.ssl.SSLEngine;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 36, application = Application.class)
public class IdentityProvisioningTest {
    @Test public void newInstallLoadsBothPackagedIdentitiesWithoutNetwork() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        assertTrue(sslEngineBuilder.hasAaIdentity(context));
        SSLEngine engine = sslEngineBuilder.Builder(context);
        assertNotNull(engine);
        assertTrue(engine.getNeedClientAuth());
        assertTrue(CertManager.hasBrowserIdentity(context));
        assertNotNull(sslEngineBuilder.browserContext(context));
    }

    @Test public void handshakeRetainsSplitTlsRecordsAndExchangesPayload() throws Exception {
        javax.net.ssl.SSLContext tls = loopbackIdentity();
        java.io.PipedInputStream clientIn = new java.io.PipedInputStream(128 * 1024);
        java.io.PipedInputStream serverIn = new java.io.PipedInputStream(128 * 1024);
        java.io.PipedOutputStream clientOut = new java.io.PipedOutputStream(serverIn);
        java.io.PipedOutputStream serverOut = new java.io.PipedOutputStream(clientIn);
        java.util.concurrent.ExecutorService peers = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            // Fragment the first client TLS record across two valid AAP message-3 frames.
            java.io.OutputStream splitClient = new java.io.FilterOutputStream(clientOut) {
                boolean split;
                @Override public void write(byte[] frame) throws java.io.IOException {
                    if (!split && frame.length > 8 && frame[5] == 3) {
                        split = true;
                        writeFragment(frame, 6, 2);
                        writeFragment(frame, 8, frame.length - 8);
                    } else {
                        out.write(frame);
                    }
                }
                private void writeFragment(byte[] original, int offset, int count) throws java.io.IOException {
                    byte[] frame = new byte[count + 6];
                    System.arraycopy(original, 0, frame, 0, 6);
                    frame[2] = (byte) ((count + 2) >> 8);
                    frame[3] = (byte) (count + 2);
                    System.arraycopy(original, offset, frame, 6, count);
                    out.write(frame);
                }
            };
            SSLEngine clientEngine = tls.createSSLEngine(), serverEngine = tls.createSSLEngine();
            clientEngine.setEnabledProtocols(new String[]{"TLSv1.2"});
            serverEngine.setEnabledProtocols(new String[]{"TLSv1.2"});
            serverEngine.setNeedClientAuth(true);
            java.util.concurrent.ExecutorCompletionService<java.util.Map.Entry<Boolean, NioSSL>> completed =
                    new java.util.concurrent.ExecutorCompletionService<>(peers);
            completed.submit(() -> new java.util.AbstractMap.SimpleImmutableEntry<>(true,
                    new NioSSL(clientEngine, new it.cpeb.teslaa.helpers.streams.InOutStream(clientIn, splitClient), true)));
            completed.submit(() -> new java.util.AbstractMap.SimpleImmutableEntry<>(false,
                    new NioSSL(serverEngine, new it.cpeb.teslaa.helpers.streams.InOutStream(serverIn, serverOut), false)));
            NioSSL sender = null, receiver = null;
            for (int i = 0; i < 2; i++) {
                var done = completed.poll(15, java.util.concurrent.TimeUnit.SECONDS);
                assertNotNull("TLS peer did not complete", done);
                var result = done.get(); // Report either peer's exception instead of masking it behind the other's timeout.
                if (result.getKey()) sender = result.getValue(); else receiver = result.getValue();
            }
            assertNotNull(sender);
            assertNotNull(receiver);
            byte[] payload = {1, 2, 3, 4};
            byte[] packet = sender.formatPacket((byte) 0, (byte) 11, payload, 0);
            assertArrayEquals(payload, receiver.decrypt(packet, 4, packet.length - 4));
        } finally {
            clientOut.close();
            serverOut.close();
            clientIn.close();
            serverIn.close();
            peers.shutdownNow();
        }
    }

    // The protocol test must not depend on the deployed AA certificate's
    // key usages, chain, private secrets or external identity service.
    public static javax.net.ssl.SSLContext loopbackIdentity() throws Exception {
        var generator = java.security.KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        var pair = generator.generateKeyPair();
        var name = new org.bouncycastle.asn1.x500.X500Name("CN=WebAA test");
        var provider = new org.bouncycastle.jce.provider.BouncyCastleProvider();
        long now = System.currentTimeMillis();
        var builder = new org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder(
                name, java.math.BigInteger.ONE, new java.util.Date(now - 60000),
                new java.util.Date(now + 86400000), name, pair.getPublic());
        // Also used by the local WSS regression test with endpoint identification.
        builder.addExtension(org.bouncycastle.asn1.x509.Extension.subjectAlternativeName, false,
                new org.bouncycastle.asn1.x509.GeneralNames(
                        new org.bouncycastle.asn1.x509.GeneralName(
                                org.bouncycastle.asn1.x509.GeneralName.iPAddress, "127.0.0.1")));
        var signer = new org.bouncycastle.operator.jcajce.JcaContentSignerBuilder("SHA256withRSA")
                .setProvider(provider).build(pair.getPrivate());
        var certificate = new org.bouncycastle.cert.jcajce.JcaX509CertificateConverter()
                .setProvider(provider).getCertificate(builder.build(signer));
        char[] password = "test-only".toCharArray();
        var store = java.security.KeyStore.getInstance("PKCS12");
        store.load(null, password);
        store.setKeyEntry("loopback", pair.getPrivate(), password,
                new java.security.cert.Certificate[]{certificate});
        var keys = javax.net.ssl.KeyManagerFactory.getInstance(javax.net.ssl.KeyManagerFactory.getDefaultAlgorithm());
        keys.init(store, password);
        var trust = javax.net.ssl.TrustManagerFactory.getInstance(javax.net.ssl.TrustManagerFactory.getDefaultAlgorithm());
        trust.init(store);
        var tls = javax.net.ssl.SSLContext.getInstance("TLSv1.2");
        tls.init(keys.getKeyManagers(), trust.getTrustManagers(), null);
        return tls;
    }

    @Test public void noProgressTlsResultFailsInsteadOfSpinning() throws Exception {
        javax.net.ssl.SSLEngineResult.HandshakeStatus status =
                javax.net.ssl.SSLEngineResult.HandshakeStatus.NEED_UNWRAP;
        javax.net.ssl.SSLEngineResult stalled = new javax.net.ssl.SSLEngineResult(
                javax.net.ssl.SSLEngineResult.Status.OK, status, 0, 0);
        assertThrows(javax.net.ssl.SSLException.class, () -> NioSslPeer.requireProgress(stalled, status));
        NioSslPeer.requireProgress(new javax.net.ssl.SSLEngineResult(
                javax.net.ssl.SSLEngineResult.Status.OK, status, 1, 0), status);
    }

    @Test public void invalidLocalOverridesCannotMaskPackagedIdentities() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        File aa = new File(context.getFilesDir(), sslEngineBuilder.AA_CERT_FILE);
        File browser = new File(context.getFilesDir(), "dynamic-server-cert.p12");
        try {
            for (File file : new File[]{aa, browser}) {
                try (FileOutputStream out = new FileOutputStream(file)) {
                    out.write(new byte[]{1, 2, 3});
                }
            }
            assertNotNull(sslEngineBuilder.Builder(context));
            assertNotNull(sslEngineBuilder.browserContext(context));
        } finally {
            aa.delete();
            browser.delete();
        }
    }
}
