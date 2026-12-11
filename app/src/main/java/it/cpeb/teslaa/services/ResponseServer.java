package it.cpeb.teslaa.services;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import androidx.preference.PreferenceManager;


import java.io.BufferedOutputStream;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.net.Socket;
import java.util.Date;
import java.util.StringTokenizer;

import it.cpeb.teslaa.BuildConfig;
import it.cpeb.teslaa.TransporterService;
import it.cpeb.teslaa.helpers.SettingConsts;
import it.cpeb.teslaa.helpers.video.ScreenCalc;


public class ResponseServer extends Thread {
    private final Context context;
    private final Socket connect;

    // Exact static routes only. /a is a short, fresh bookmark when an old root page is cached.
    static String staticPath(String target) {
        int query = target.indexOf('?');
        String path = query < 0 ? target : target.substring(0, query);
        return switch (path) {
            case "/", "/a", "/index.html" -> "/index.html";
            case "/main.js", "/async_decoder.js", "/decoder.js", "/pcm_player.js", "/favicon.ico", "/mute.svg" -> path;
            default -> "";
        };
    }
        // At most two extended startup waits; leave the other HTTP workers
    // available for resources, pairing and ordinary configuration requests.
    private static final java.util.concurrent.Semaphore STARTUP_WAITS = new java.util.concurrent.Semaphore(2);
    static int projectionWaitMs(String wait, int protocol, boolean localOrigin, boolean resize) {
        if ("0".equals(wait)) return 0;
        if ("12".equals(wait) && protocol == it.cpeb.teslaa.session.SessionController.LOW_LATENCY_PROTOCOL
                && localOrigin && !resize) return 12000;
        return 3500;
    }
    private static final int MAX_REQUEST_LINE = 8192;
    private static final int MAX_HEADERS_BYTES = 16384;
    private static final int MAX_HEADERS = 64;

    private final String mApiHostname;
    private final Runnable onClosed;
    private final long sessionOwner;
    private final boolean browserFirst;
    private final Runnable viewportReady;
    private final Runnable headersReceived;
    private final java.util.function.BiConsumer<Boolean, String> requestFailure;

    public ResponseServer(Socket socket, Context context, String apiHostname, Runnable onClosed,
                          long sessionOwner, boolean browserFirst, Runnable viewportReady,
                          Runnable headersReceived, java.util.function.BiConsumer<Boolean, String> requestFailure) {
        this.onClosed = onClosed;
        this.sessionOwner = sessionOwner;
        this.browserFirst = browserFirst;
        this.viewportReady = viewportReady;
        this.headersReceived = headersReceived;
        this.requestFailure = requestFailure;
        this.connect = socket;

        this.context = context;
        mApiHostname = apiHostname;

    }

    static String readRequestLine(BufferedReader reader) throws IOException {
        return readRequestLine(reader, Long.MAX_VALUE);
    }

    private static String readRequestLine(BufferedReader reader, long deadline) throws IOException {
        StringBuilder line = new StringBuilder(256);
        int ch;
        while ((ch = reader.read()) != -1 && ch != '\n') {
            if (System.nanoTime() - deadline >= 0 && deadline != Long.MAX_VALUE)
                throw new IOException("HTTP header deadline exceeded");
            if (line.length() >= MAX_REQUEST_LINE) throw new IOException("HTTP request line too long");
            line.append((char) ch);
        }
        if (ch == -1 && line.length() == 0) return null;
        if (line.length() > 0 && line.charAt(line.length() - 1) == '\r')
            line.setLength(line.length() - 1);
        return line.toString();
    }

    static String readHeaders(BufferedReader reader, long deadline) throws IOException {
        return readRequestHeaders(reader, deadline).origin;
    }

    static final class RequestHeaders {
        String origin, cookie, pairingCode, pairingId, pairingProof;
    }

    static RequestHeaders readRequestHeaders(BufferedReader reader, long deadline) throws IOException {
        int bytes = 0;
        RequestHeaders headers = new RequestHeaders();
        for (int count = 0; count < MAX_HEADERS; count++) {
            String line = readRequestLine(reader, deadline);
            if (line == null) throw new IOException("Incomplete HTTP headers");
            if (line.isEmpty()) return headers;
            int separator = line.indexOf(':');
            if (separator <= 0) throw new IOException("Malformed HTTP header");
            String name = line.substring(0, separator).trim();
            String value = line.substring(separator + 1).trim();
            if ("Origin".equalsIgnoreCase(name)) {
                if (headers.origin != null) throw new IOException("Duplicate HTTP Origin");
                headers.origin = value;
            } else if ("Cookie".equalsIgnoreCase(name)) {
                if (headers.cookie != null) throw new IOException("Duplicate HTTP Cookie");
                headers.cookie = value;
            } else if ("X-WebAA-Pairing-Code".equalsIgnoreCase(name)) {
                if (headers.pairingCode != null) throw new IOException("Duplicate pairing header");
                headers.pairingCode = value;
            } else if ("X-WebAA-Pairing-Id".equalsIgnoreCase(name)) {
                if (headers.pairingId != null) throw new IOException("Duplicate pairing id");
                headers.pairingId = value;
            } else if ("X-WebAA-Pairing-Proof".equalsIgnoreCase(name)) {
                if (headers.pairingProof != null) throw new IOException("Duplicate pairing proof");
                headers.pairingProof = value;
            }
            bytes += line.length() + 2;
            if (bytes > MAX_HEADERS_BYTES) throw new IOException("HTTP headers too large");
        }
        throw new IOException("Too many HTTP headers");
    }

    // Origin filtering protects ordinary browser requests, not native-client
    // authentication. Preserve custom-host deployments until a pairing contract exists.
    static boolean allowedOrigin(String origin, String apiHostname) {
        if (!SettingConsts.DEFAULT_API_HOSTNAME.equalsIgnoreCase(apiHostname)) return true;
        return origin == null || origin.isEmpty()
                || "https://androidwheels.com".equals(origin)
                || "https://www.androidwheels.com".equals(origin)
                || "https://api.androidwheels.com:8081".equals(origin);
    }

    // Browser WebSocket handshakes always carry Origin. Keep ordinary same-origin
    // HTTP GET compatibility and explicit custom-host deployments unchanged.
    // This is an origin check, not authentication of a native peer.
    static boolean allowedWebSocketOrigin(String origin, String apiHostname) {
        if (!SettingConsts.DEFAULT_API_HOSTNAME.equalsIgnoreCase(apiHostname)) return true;
        return origin != null && !origin.isEmpty() && allowedOrigin(origin, apiHostname);
    }

    static String corsHeaders(String origin, String apiHostname) {
        if (!SettingConsts.DEFAULT_API_HOSTNAME.equalsIgnoreCase(apiHostname))
            return "Access-Control-Allow-Origin: *\r\n";
        if (origin == null || origin.isEmpty() || !allowedOrigin(origin, apiHostname)) return "Vary: Origin\r\n";
        return "Access-Control-Allow-Origin: " + origin + "\r\nVary: Origin\r\n";
    }

    static void emptyResponse(PrintWriter out, String status, String headers) {
        out.print("HTTP/1.1 " + status + "\r\nContent-Length: 0\r\nConnection: close\r\n"
                + "Cache-Control: no-store\r\n" + headers + "\r\n");
        out.flush();
    }

    /** Cookie auth is additional to Origin, never a substitute. */
    static boolean authorizedSocket(long owner, String hostname, org.java_websocket.handshake.ClientHandshake request) {
        it.cpeb.teslaa.session.SessionController session = it.cpeb.teslaa.session.SessionRuntime.controller();
        String resource = request.getResourceDescriptor();
        String origin = request.getFieldValue("Origin");
        String revision = null;
        if (resource != null && resource.startsWith("/?projection=")) {
            revision = resource.substring("/?projection=".length());
            if (!revision.matches("[0-9]{1,19}")) return false;
        } else if (resource != null && !resource.equals("/")) return false;
        return allowedWebSocketOrigin(origin, hostname)
                && (!BrowserTrust.required(owner) || BrowserTrust.embeddedOrigin(origin, hostname))
                && BrowserTrust.authorized(owner, request.getFieldValue("Cookie"))
                && session.acceptsBrowserSocket(owner, revision);
    }

    /** The Gradle generator inserts the endpoint placeholder only in these two UTF-8 scripts.
     * All other assets, including binary decoder/icon data, are copied in blocks verbatim. */
    static ByteArrayOutputStream readStaticAsset(InputStream raw, String asset, String hostname) throws IOException {
        ByteArrayOutputStream result = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int count;
        while ((count = raw.read(buffer)) != -1) result.write(buffer, 0, count);
        if ("/main.js".equals(asset) || "/async_decoder.js".equals(asset)) {
            String source = result.toString("UTF-8");
            String resolved = source.replace("${API_URL}", hostname);
            if (!source.equals(resolved)) {
                byte[] bytes = resolved.getBytes(java.nio.charset.StandardCharsets.UTF_8);
                result.reset();
                result.write(bytes, 0, bytes.length);
            }
        }
        return result;
    }

    @Override
    public void run() {
        super.run();

        //Log.d("WebServer", "connection accepted");
        BufferedReader in = null;
        PrintWriter out = null;
        BufferedOutputStream dataOut = null;
        String fileRequested = null;
        boolean configRequest = false;
        boolean headersRead = false;

        try {
            // we read characters from the client via input stream on the socket
            in = new BufferedReader(new InputStreamReader(connect.getInputStream()));
            // we get character output stream to client (for headers)
            out = new PrintWriter(connect.getOutputStream());
            // get binary output stream to client (for requested data)
            dataOut = new BufferedOutputStream(connect.getOutputStream());

            // get first line of the request from the client
            long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
            String input = readRequestLine(in, deadline);
            if (input == null) {
                requestFailure.accept(false, "EOF_BEFORE_HEADERS");
                return;
            }
            // we parse the request with a string tokenizer
            StringTokenizer parse = new StringTokenizer(input);
            String method = parse.nextToken().toUpperCase(java.util.Locale.ROOT); // we get the HTTP method of the client
            // we get file requested
            fileRequested = parse.nextToken();
            // Drain and bound HTTP headers before any state-changing viewport request.
            RequestHeaders headers = readRequestHeaders(in, deadline);
            headersRead = true;
            headersReceived.run();
            String origin = headers.origin;
            String cors = corsHeaders(origin, mApiHostname);
            it.cpeb.teslaa.session.SessionController session = it.cpeb.teslaa.session.SessionRuntime.controller();

            if (method.equals("POST") && (fileRequested.equals("/pair")
                    || fileRequested.equals("/pair/challenge") || fileRequested.equals("/pair/redeem"))) {
                BrowserTrust.Challenge challenge = null;
                String cookie = null, status = "403 Forbidden", extra = "";
                // Serialize admission and credential changes, never QR rendering or network writes.
                synchronized (session) {
                    if (session.acceptsStart(sessionOwner) && session.browserHttpAgeMs(sessionOwner) == Long.MAX_VALUE
                            && BrowserTrust.embeddedOrigin(origin, mApiHostname)
                            && BrowserTrust.required(sessionOwner)) {
                        if (fileRequested.equals("/pair/challenge")) {
                            challenge = BrowserTrust.challenge(sessionOwner);
                            status = "429 Too Many Requests";
                            extra = "Retry-After: 5\r\n";
                        } else {
                            cookie = fileRequested.equals("/pair") ? BrowserTrust.pair(sessionOwner, headers.pairingCode)
                                    : BrowserTrust.redeem(sessionOwner, headers.pairingId, headers.pairingProof);
                            if (cookie != null) {
                                status = "204 No Content";
                                extra = "Set-Cookie: " + cookie + "\r\n";
                            } else if (fileRequested.equals("/pair/redeem")
                                    && BrowserTrust.pending(sessionOwner, headers.pairingId, headers.pairingProof)) {
                                status = "202 Accepted";
                            }
                        }
                    }
                }
                if (challenge == null) {
                    emptyResponse(out, status, extra);
                    return;
                }
                // All fields are server-generated ASCII; no user input in JSON/SVG.
                byte[] body = ("{\"id\":\"" + challenge.id + "\",\"proof\":\"" + challenge.proof
                        + "\",\"qr\":\"" + BrowserTrust.qrData(challenge) + "\",\"uri\":\"" + challenge.uri()
                        + "\"}").getBytes(java.nio.charset.StandardCharsets.UTF_8);
                out.print("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nCache-Control: no-store\r\n"
                        + "Connection: close\r\nContent-Length: " + body.length + "\r\n\r\n");
                out.flush();
                dataOut.write(body);
                dataOut.flush();
                return;
            }

            if (method.equals("GET")) {
                if (fileRequested.equals("/getsocketport") || fileRequested.startsWith("/getsocketport?")) {
                    configRequest = true;
                    if (!allowedOrigin(origin, mApiHostname)) {
                        out.print("HTTP/1.1 403 Forbidden\r\nContent-Length: 0\r\nConnection: close\r\nVary: Origin\r\n\r\n");
                        out.flush();
                        return;
                    }
                    if (BrowserTrust.waitingForCar(sessionOwner)) {
                        emptyResponse(out, "503 Service Unavailable", cors + "Retry-After: 2\r\n");
                        return;
                    }
                    if (BrowserTrust.required(sessionOwner)
                            && ((origin != null && !BrowserTrust.embeddedOrigin(origin, mApiHostname))
                                || !BrowserTrust.authorized(sessionOwner, headers.cookie))) {
                        emptyResponse(out, "401 Unauthorized", cors);
                        return;
                    }
                    int width, height, cssWidth, cssHeight;
                    double dpr;
                    String resizeGeneration;
                    boolean modern, resumed;
                    int browserProtocol, waitMs;
                    try {
                        android.net.Uri request = android.net.Uri.parse(fileRequested);
                        cssWidth = Integer.parseInt(request.getQueryParameter("w"));
                        cssHeight = Integer.parseInt(request.getQueryParameter("h"));
                        resizeGeneration = request.getQueryParameter("generation");
                        String client = request.getQueryParameter("client");
                        browserProtocol = "91".equals(client) ? it.cpeb.teslaa.session.SessionController.LOW_LATENCY_PROTOCOL
                                : "79".equals(client) ? it.cpeb.teslaa.session.SessionController.MODERN_PROTOCOL : 0;
                        modern = browserProtocol != 0;
                        waitMs = projectionWaitMs(request.getQueryParameter("wait"), browserProtocol,
                                origin == null || BrowserTrust.embeddedOrigin(origin,mApiHostname), resizeGeneration != null);
                        resumed = modern && "1".equals(request.getQueryParameter("resume"));
                        String ratio = request.getQueryParameter("dpr");
                        dpr = ratio == null ? 1.0 : Double.parseDouble(ratio);
                        width = ScreenCalc.normalizeViewport(cssWidth, dpr, 7680);
                        height = ScreenCalc.normalizeViewport(cssHeight, dpr, 4320);
                        if (width < 320 || height < 240) throw new IllegalArgumentException("Small viewport");
                    } catch (IllegalArgumentException invalid) {
                        out.print("HTTP/1.1 400 Bad Request\r\nContent-Length: 0\r\nConnection: close\r\n" + cors + "\r\n");
                        out.flush();
                        return;
                    }

                    Log.d("Screen", "CSS=" + cssWidth + "x" + cssHeight + " DPR=" + dpr + " render=" + width + "x" + height);
                    SharedPreferences SP = PreferenceManager.getDefaultSharedPreferences(context);
                    boolean showdebug = SP.getBoolean("showdebug", false);
                    boolean usebt = SP.getBoolean("useBT", true);

                    String resp = null;
                    boolean firstBrowser = false;
                    long revision = -1;
                    String rejection = null;
                    String rejectionHeaders = cors;
                    // Determine admission atomically, but never write to a client under this monitor.
                    admission: synchronized (session) {
                        if (!session.isActive(sessionOwner)
                                || (resizeGeneration != null && !Long.toString(sessionOwner).equals(resizeGeneration))) {
                            // The stale request must not mutate the next generation.
                            return;
                        }
                        // Re-check after taking the same lock as pairing; a concurrent credential
                        // rotation must not admit a formerly authorized request.
                        if (BrowserTrust.required(sessionOwner) && !BrowserTrust.authorized(sessionOwner, headers.cookie)) {
                            rejection = "401 Unauthorized";
                            break admission;
                        }
                        if (!session.admitBrowserProtocol(sessionOwner, browserProtocol)) {
                            rejection = "409 Conflict";
                            break admission;
                        }
                        revision = session.projectionRevision();
                        if (revision > 0 && session.acceptsStart(sessionOwner)) {
                            rejection = "503 Service Unavailable";
                            rejectionHeaders += "Retry-After: 2\r\n";
                            break admission;
                        }
                        boolean cssGeometry = browserProtocol == it.cpeb.teslaa.session.SessionController.LOW_LATENCY_PROTOCOL
                                && ScreenCalc.preferCssGeometry(it.cpeb.teslaa.helpers.video.DisplaySettings.current(SP).mode,
                                    cssWidth, cssHeight, width, height, modern && browserFirst);
                        it.cpeb.teslaa.helpers.video.DisplaySettings.Snapshot display =
                                it.cpeb.teslaa.helpers.video.DisplaySettings.observeAndFreeze(SP,
                                    cssGeometry ? cssWidth : width, cssGeometry ? cssHeight : height, modern && browserFirst);
                        firstBrowser = session.browserHttpAgeMs(sessionOwner) == Long.MAX_VALUE;
                        if (firstBrowser)
                            it.cpeb.teslaa.helpers.Log.i("WebAA-Session", "BROWSER_PROTOCOL generation=" + sessionOwner
                                    + " modern=" + modern + " trusted=" + BrowserTrust.required(sessionOwner)
                                    + " css=" + cssWidth + "x" + cssHeight + " dpr=" + dpr
                                    + " viewport=" + width + "x" + height
                                    + " geometry=" + display.width + "x" + display.height
                                    + " ackWindow=" + session.videoAckWindow() + " codec=" + display.codedWidth + "x" + display.codedHeight
                                    + " dpi=" + display.dpi + " auth=" + BrowserTrust.admissionMethod(sessionOwner));
                        if (resumed && !firstBrowser && session.noteBrowserResume(sessionOwner))
                            it.cpeb.teslaa.helpers.Log.i("WebAA-Session", "BROWSER_RESUME_HTTP generation=" + sessionOwner);
                        session.browserHttp(sessionOwner);
                        int hires = display.resolution;
                        resp = "{\"width\":" + (display.codedWidth - display.widthMargin)
                                + ",\"height\":" + (display.codedHeight - display.heightMargin)
                                + ",\"port\":" + TransporterService.websockport + ",\"resolution\":" + hires
                                + (modern ? ",\"projection\":" + revision + ",\"codedWidth\":" + display.codedWidth
                                    + ",\"codedHeight\":" + display.codedHeight : "")
                                + ",\"generation\":" + sessionOwner + ",\"buildversion\":" + BuildConfig.VERSION_CODE
                                + ",\"usebt\":" + usebt + ",\"debug\":" + showdebug + "}";
                    }
                    if (rejection != null) {
                        emptyResponse(out, rejection, rejectionHeaders);
                        return;
                    }
                    if ((browserFirst || modern) && session.acceptsStart(sessionOwner)) {
                        if (browserFirst && firstBrowser) viewportReady.run();
                        boolean extended = waitMs == 12000 && STARTUP_WAITS.tryAcquire();
                        boolean ready;
                        try {
                            int boundedWait = waitMs == 12000 && !extended ? 0 : waitMs;
                            if (extended) it.cpeb.teslaa.helpers.Log.i("WebAA-HTTP",
                                    "BROWSER_CONFIG_WAIT generation=" + sessionOwner + " waitMs=" + boundedWait);
                            ready = session.awaitProjection(sessionOwner, boundedWait);
                        } finally {
                            if (extended) STARTUP_WAITS.release();
                        }
                        if (!ready) {
                            if (modern || waitMs == 0) {
                                emptyResponse(out, "503 Service Unavailable", cors + "Retry-After: 1\r\n");
                                if (extended) it.cpeb.teslaa.helpers.Log.i("WebAA-HTTP",
                                        "BROWSER_CONFIG_PENDING generation=" + sessionOwner);
                            }
                            return;
                        }
                    }
                    String refreshedCookie = null;
                    synchronized (session) {
                        if (!session.isActive(sessionOwner)) return;
                        if ((browserFirst || modern) && !session.configReady(sessionOwner, revision)) {
                            if (!modern) return;
                            rejection = "503 Service Unavailable";
                            rejectionHeaders += "Retry-After: 1\r\n";
                        } else if (BrowserTrust.required(sessionOwner) && !BrowserTrust.authorized(sessionOwner,headers.cookie)) {
                            // Authorization may change while the request is waiting.
                            rejection = "401 Unauthorized";
                        } else {
                            refreshedCookie = BrowserTrust.refresh(sessionOwner, headers.cookie);
                        }
                    }
                    if (rejection != null) {
                        emptyResponse(out, rejection, rejectionHeaders);
                        return;
                    }
                    byte[] body = resp.getBytes(java.nio.charset.StandardCharsets.UTF_8);
                    out.print("HTTP/1.1 200 OK\r\nContent-Type: application/json; charset=UTF-8\r\n"
                            + (refreshedCookie == null ? "" : "Set-Cookie: " + refreshedCookie + "\r\n")
                            + cors + "Cache-Control: no-store\r\n"
                            + "Connection: close\r\nContent-Length: " + body.length + "\r\n\r\n");
                    if (out.checkError()) throw new IOException("Socket configuration header write failed");
                    dataOut.write(body);
                    dataOut.flush();
                    if (session.markBrowserConfigSent(sessionOwner))
                        it.cpeb.teslaa.helpers.Log.i("WebAA-Session", "BROWSER_CONFIG_SENT generation=" + sessionOwner);
                } else {
                    String asset = staticPath(fileRequested);
                    if (asset.isEmpty()) {
                        emptyResponse(out, "404 Not Found", "");
                        return;
                    }
                    fileRequested = asset.substring(1, asset.indexOf('.'));


                    int resid;
                    switch (fileRequested) {
                        case "index": resid = it.cpeb.teslaa.R.raw.index; break;
                        case "main": resid = it.cpeb.teslaa.R.raw.main; break;
                        case "async_decoder": resid = it.cpeb.teslaa.R.raw.async_decoder; break;
                        case "decoder": resid = it.cpeb.teslaa.R.raw.decoder; break;
                        case "pcm_player": resid = it.cpeb.teslaa.R.raw.pcm_player; break;
                        case "favicon": resid = it.cpeb.teslaa.R.raw.favicon; break;
                        case "mute": resid = it.cpeb.teslaa.R.raw.mute; break;
                        default: resid = 0;
                    }
                    Log.d("WebServer", "Getting file: " + fileRequested + ", resource id: " + resid);
                    if (resid == 0) {
                        out.println("HTTP/1.1 404 File Not Found");
                        out.println("Server: Java HTTP Server from SSaurel : 1.0");
                        out.println("Date: " + new Date());

                        out.println(); // blank line between headers and content, very important !
                        out.flush(); // flush character output stream buffer


                    } else {
                        ByteArrayOutputStream outputStream;
                        try (InputStream raw = context.getResources().openRawResource(resid)) {
                            outputStream = readStaticAsset(raw, asset, mApiHostname);
                        }

                        // send HTTP Headers
                        out.println("HTTP/1.1 200 OK");
                        out.println("Server: HUR : 1.0");
                        out.println("Date: " + new Date());
                        if (asset.endsWith(".js")) out.println("Content-Type: application/javascript");
                        else if (asset.endsWith(".svg")) out.println("Content-Type: image/svg+xml");
                        else if (asset.endsWith(".ico")) out.println("Content-Type: image/x-icon");
                        else out.println("Content-Type: text/html; charset=UTF-8");
                        out.println("Cache-Control: no-store");
                        out.println("Connection: close");
                        out.println("X-Content-Type-Options: nosniff");

                        out.println("Content-length: " + outputStream.size());
                        out.print(cors);
                        out.println(); // blank line between headers and content, very important !
                        out.flush(); // flush character output stream buffer

                        outputStream.writeTo(dataOut);
                        dataOut.flush();
                        if (asset.equals("/index.html"))
                            it.cpeb.teslaa.helpers.Log.i("WebAA-HTTP", "BROWSER_PAGE_SERVED generation=" + sessionOwner + " build=" + BuildConfig.VERSION_CODE);
                    }
                }
            }
        } catch (IOException ioe) {
            if (configRequest) it.cpeb.teslaa.helpers.Log.w("WebAA-HTTP",
                    "BROWSER_CONFIG_IO_FAILED generation=" + sessionOwner + " type=" + ioe.getClass().getSimpleName());
            else requestFailure.accept(headersRead, ioe.getClass().getSimpleName());
        } catch (Exception e) {
            if (configRequest) it.cpeb.teslaa.helpers.Log.w("WebAA-HTTP",
                    "BROWSER_CONFIG_FAILED generation=" + sessionOwner + " type=" + e.getClass().getSimpleName());
            else requestFailure.accept(headersRead, e.getClass().getSimpleName());
        } finally {
            try { connect.close(); } catch (IOException ignored) { }
            onClosed.run();
        }

    }
}
