package it.cpeb.teslaa.services;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.SystemClock;
import android.util.Base64;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Locale;

/** One browser credential per verified car, shared by HTTP and all WSS sockets.
 * The mode is frozen; an initially unknown car may be bound once before HTTP admission. No MAC-derived secret. */
public final class BrowserTrust {
    public static final String ENABLED = "trusted_browser_only";
    private static final String STORE = "webaa_browser_trust";
    private static final String COOKIE = "__Host-WebAA";
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final long PAIR_MS = 300_000L;
    private static long owner = -1, expires;
    private static boolean enabled;
    private static SharedPreferences store;
    private static String car, code;
    private static int attempts;
    private static String admissionMethod = "STORED";
    static synchronized String admissionMethod(long generation) {
        if (!required(generation)) return "COMPAT";
        return admissionMethod;
    }
    private static final int MAX_CHALLENGES = 4;
    private static final java.util.Map<String, Challenge> challenges = new java.util.HashMap<>();

    static final class Challenge {
        final String id, proof;
        final long expiry;
        boolean approved;
        Challenge(String id, String proof, long expiry) {
            this.id = id; this.proof = proof; this.expiry = expiry;
        }
        String uri() { return "webaa-pair://approve/" + id; }
    }

    private static String randomToken() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return Base64.encodeToString(bytes, Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);
    }

    static synchronized Challenge challenge(long generation) {
        if (!required(generation) || car == null) return null;
        long now = SystemClock.elapsedRealtime();
        challenges.values().removeIf(c -> now >= c.expiry);
        if (challenges.size() >= MAX_CHALLENGES) return null;
        Challenge c = new Challenge(randomToken(), randomToken(), now + PAIR_MS);
        challenges.put(c.id, c);
        return c;
    }

    private static Challenge currentChallenge(long generation, String id) {
        if (!required(generation) || car == null || id == null || !id.matches("[A-Za-z0-9_-]{43}")) return null;
        Challenge c = challenges.get(id);
        if (c == null || SystemClock.elapsedRealtime() >= c.expiry) return null;
        return c;
    }

    public static synchronized boolean canApprove(long generation, String id) {
        Challenge c = currentChallenge(generation, id);
        return c != null && !c.approved;
    }

    public static synchronized boolean approve(long generation, String id) {
        Challenge c = currentChallenge(generation, id);
        if (c == null || c.approved) return false;
        // One explicit approval. Only the original browser holds the private proof.
        challenges.entrySet().removeIf(e -> !e.getKey().equals(id));
        c.approved = true;
        return true;
    }

    static synchronized String redeem(long generation, String id, String proof) {
        Challenge c = currentChallenge(generation, id);
        if (c == null || !c.approved || !equal(c.proof, proof)) return null;
        return mint("QR");
    }

    static synchronized boolean pending(long generation, String id, String proof) {
        Challenge c = currentChallenge(generation, id);
        return c != null && equal(c.proof, proof);
    }

    static String qrData(Challenge c) throws com.google.zxing.WriterException {
        com.google.zxing.common.BitMatrix matrix = new com.google.zxing.qrcode.QRCodeWriter()
                .encode(c.uri(), com.google.zxing.BarcodeFormat.QR_CODE, 0, 0);
        StringBuilder path = new StringBuilder();
        for (int y = 0; y < matrix.getHeight(); y++) {
            for (int x = 0; x < matrix.getWidth(); x++) {
                if (matrix.get(x, y)) path.append("M").append(x).append(' ').append(y).append("h1v1h-1z");
            }
        }
        String svg = "<svg xmlns=\"http://www.w3.org/2000/svg\" viewBox=\"0 0 "
                + matrix.getWidth() + " " + matrix.getHeight()
                + "\" shape-rendering=\"crispEdges\"><rect width=\"100%\" height=\"100%\" fill=\"white\"/><path d=\""
                + path + "\"/></svg>";
        return Base64.encodeToString(svg.getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP);
    }
    private BrowserTrust() {}

    public static synchronized void begin(Context context, long generation, boolean required, String matchedCar) {
        owner = generation;
        admissionMethod = "STORED";
        enabled = required;
        car = matchedCar;
        store = context.getSharedPreferences(STORE, Context.MODE_PRIVATE);
        code = null; attempts = 0; expires = 0;
        challenges.clear();
    }

    public static synchronized void end(long generation) {
        if (owner != generation) return;
        owner = -1; enabled = false; car = code = null; store = null;
        admissionMethod = "STORED";
        attempts = 0; expires = 0;
        challenges.clear();
    }

    public static synchronized boolean required(long generation) {
        return owner == generation && enabled;
    }

    public static synchronized boolean waitingForCar(long generation) {
        return required(generation) && car == null;
    }

    /** Caller holds the session lock before first authorized HTTP admission. */
    public static synchronized boolean bindPendingCar(long generation, String matchedCar) {
        if (!waitingForCar(generation) || matchedCar == null) return false;
        car = matchedCar;
        return true;
    }

    public static synchronized String issueCode(long generation) {
        if (!required(generation) || car == null) return null;
        code = String.format(Locale.ROOT, "%08d", RANDOM.nextInt(100_000_000));
        expires = SystemClock.elapsedRealtime() + PAIR_MS;
        attempts = 0;
        return code;
    }

    private static String digest(String value) {
        try {
            return Base64.encodeToString(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.US_ASCII)),
                    Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static boolean equal(String left, String right) {
        return left != null && right != null && MessageDigest.isEqual(
                left.getBytes(StandardCharsets.US_ASCII), right.getBytes(StandardCharsets.US_ASCII));
    }

    /** Consume the code once. Return a cookie value only after durable storage. */
    public static synchronized String pair(long generation, String supplied) {
        if (!required(generation) || car == null || code == null
                || SystemClock.elapsedRealtime() >= expires || attempts >= 5) return null;
        attempts++;
        if (supplied == null || !supplied.matches("[0-9]{8}") || !equal(code, supplied)) return null;
        return mint("PIN");
    }

    /** Single credential issuer for PIN and QR. Invalidate both on success. */
    private static String mint(String method) {
        String token = randomToken();
        if (!store.edit().putString(car, digest(token)).commit()) return null;
        code = null;
        challenges.clear();
        admissionMethod = method;
        it.cpeb.teslaa.helpers.Log.i("WebAA-Trust", "BROWSER_PAIRED generation=" + owner + " method=" + method);
        return cookie(token);
    }

    private static String cookie(String token) {
        return COOKIE + "=" + token + "; Path=/; Secure; HttpOnly; SameSite=Strict; Max-Age=34560000";
    }

    /** Refresh the browser retention window only for a verified existing token. */
    static synchronized String refresh(long generation, String header) {
        return required(generation) && authorized(generation, header) ? cookie(token(header)) : null;
    }

    static String token(String header) {
        if (header == null || header.length() > 8192) return null;
        String found = null;
        for (String entry : header.split(";")) {
            String value = entry.trim();
            if (!value.startsWith(COOKIE + "=")) continue;
            if (found != null) return null;
            found = value.substring(COOKIE.length() + 1);
            if (!found.matches("[A-Za-z0-9_-]{43}")) return null;
        }
        return found;
    }

    static synchronized boolean authorized(long generation, String cookie) {
        if (owner != generation) return false;
        if (!enabled) return true;
        String value = token(cookie);
        return car != null && value != null && equal(store.getString(car, null), digest(value));
    }

    /** Only exact embedded origin, regardless of compatibility/custom-host allowlist. */
    static boolean embeddedOrigin(String origin, String hostname) {
        return ("https://" + hostname + ":8081").equals(origin);
    }

    public static synchronized java.util.Set<String> pairedCars(Context context) {
        return new java.util.HashSet<>(context.getSharedPreferences(STORE, Context.MODE_PRIVATE).getAll().keySet());
    }

    public static synchronized boolean forget(Context context, String carAddress) {
        if (owner >= 0 || carAddress == null) return false;
        return context.getSharedPreferences(STORE, Context.MODE_PRIVATE).edit().remove(carAddress).commit();
    }

    public static synchronized boolean forget(Context context) {
        if (owner >= 0) return false;
        return context.getSharedPreferences(STORE, Context.MODE_PRIVATE).edit().clear().commit();
    }
}
