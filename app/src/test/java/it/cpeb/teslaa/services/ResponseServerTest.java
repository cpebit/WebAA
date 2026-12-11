package it.cpeb.teslaa.services;

import java.io.BufferedReader;
import java.io.StringReader;
import java.io.IOException;
import org.junit.Test;
import static org.junit.Assert.*;

public class ResponseServerTest {
    @Test public void staticAssetsReplaceOnlyGeneratedScriptsAndKeepBinaryBytes() throws Exception {
        String text = "Україна ${API_URL} ${API_URL} ${API_";
        byte[] input = text.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        for (String script : new String[]{"/main.js", "/async_decoder.js"}) {
            assertEquals(text.replace("${API_URL}", "custom.example"),
                    ResponseServer.readStaticAsset(new java.io.ByteArrayInputStream(input),
                            script, "custom.example").toString("UTF-8"));
        }
        byte[] binary = new byte[8195];
        new java.util.Random(101).nextBytes(binary);
        System.arraycopy(input, 0, binary, binary.length - input.length, input.length);
        assertArrayEquals(binary, ResponseServer.readStaticAsset(new java.io.ByteArrayInputStream(binary),
                "/favicon.ico", "custom.example").toByteArray());
    }

    @Test public void readsNormalRequestLine() throws Exception {
        assertEquals("GET /getsocketport?w=1920&h=1080 HTTP/1.1",
                ResponseServer.readRequestLine(new BufferedReader(new StringReader(
                        "GET /getsocketport?w=1920&h=1080 HTTP/1.1\r\n"))));
    }

    @Test public void defaultOriginPolicyKeepsHostedAndEmbeddedClients() {
        String host = "api.androidwheels.com";
        assertTrue(ResponseServer.allowedOrigin("https://androidwheels.com", host));
        assertTrue(ResponseServer.allowedOrigin("https://www.androidwheels.com", host));
        assertTrue(ResponseServer.allowedOrigin("https://api.androidwheels.com:8081", host));
        assertTrue(ResponseServer.allowedOrigin(null, host));
        assertFalse(ResponseServer.allowedOrigin("https://androidwheels.com.example.org", host));
        assertFalse(ResponseServer.allowedOrigin("null", host));
        assertFalse(ResponseServer.corsHeaders("https://other.example", host).contains("Access-Control-Allow-Origin"));
        assertTrue(ResponseServer.allowedOrigin("https://custom.example", "custom-api.example"));
    }

    @Test public void defaultWssRequiresAnAllowedBrowserOrigin() {
        String host = "api.androidwheels.com";
        assertFalse(ResponseServer.allowedWebSocketOrigin(null, host));
        assertFalse(ResponseServer.allowedWebSocketOrigin("", host));
        assertFalse(ResponseServer.allowedWebSocketOrigin("null", host));
        assertFalse(ResponseServer.allowedWebSocketOrigin("https://other.example", host));
        assertTrue(ResponseServer.allowedWebSocketOrigin("https://androidwheels.com", host));
        assertTrue(ResponseServer.allowedWebSocketOrigin("https://www.androidwheels.com", host));
        assertTrue(ResponseServer.allowedWebSocketOrigin("https://api.androidwheels.com:8081", host));
        assertTrue(ResponseServer.allowedWebSocketOrigin("", "custom-api.example"));
        assertTrue(ResponseServer.allowedOrigin(null, host));
    }

    @Test public void parsesOriginWithoutCaseSensitivity() throws Exception {
        assertEquals("https://androidwheels.com", ResponseServer.readHeaders(
                new BufferedReader(new StringReader("Host: api.androidwheels.com\r\noRiGiN: https://androidwheels.com\r\n\r\n")),
                Long.MAX_VALUE));
    }

    @Test(expected = IOException.class) public void rejectsDuplicateOrigin() throws Exception {
        ResponseServer.readHeaders(new BufferedReader(new StringReader(
                "Origin: https://androidwheels.com\r\nOrigin: https://other.example\r\n\r\n")), Long.MAX_VALUE);
    }

    @Test(expected = IOException.class) public void rejectsOversizedRequestLine() throws Exception {
        char[] chars = new char[8193];
        java.util.Arrays.fill(chars, 'x');
        ResponseServer.readRequestLine(new BufferedReader(new StringReader(new String(chars))));
    }

    @Test public void cookieParserRejectsDuplicatesAndMalformedTokens() throws Exception {
        String token = "A".repeat(43);
        assertEquals(token, BrowserTrust.token("other=1; __Host-WebAA=" + token));
        org.junit.Assert.assertNull(BrowserTrust.token("__Host-WebAA=" + token + "; __Host-WebAA=" + token));
        org.junit.Assert.assertNull(BrowserTrust.token("__Host-WebAA=short"));
        org.junit.Assert.assertTrue(BrowserTrust.embeddedOrigin("https://api.androidwheels.com:8081", "api.androidwheels.com"));
        org.junit.Assert.assertFalse(BrowserTrust.embeddedOrigin("https://androidwheels.com", "api.androidwheels.com"));
        ResponseServer.RequestHeaders headers = ResponseServer.readRequestHeaders(
                new java.io.BufferedReader(new java.io.StringReader("Origin: https://api.androidwheels.com:8081\r\nCookie: __Host-WebAA=" + token + "\r\nX-WebAA-Pairing-Code: 12345678\r\n\r\n")), Long.MAX_VALUE);
        assertEquals("12345678", headers.pairingCode);
        assertEquals(token, BrowserTrust.token(headers.cookie));
    }

    @Test public void startupWaitIsBoundedAndDoesNotChangeLegacyOrResize() {
        assertEquals(12000, ResponseServer.projectionWaitMs("12",91,true,false));
        assertEquals(3500, ResponseServer.projectionWaitMs("12",91,false,false));
        assertEquals(3500, ResponseServer.projectionWaitMs("12",79,true,false));
        assertEquals(3500, ResponseServer.projectionWaitMs("12",91,true,true));
        assertEquals(3500, ResponseServer.projectionWaitMs("999",91,true,false));
        assertEquals(3500, ResponseServer.projectionWaitMs(null,0,true,false));
        assertEquals(0, ResponseServer.projectionWaitMs("0",91,true,true));
    }

    @Test public void shortBookmarkAndVersionedAssetsUseExactStaticPaths() {
        assertEquals("/index.html", ResponseServer.staticPath("/"));
        assertEquals("/index.html", ResponseServer.staticPath("/a"));
        assertEquals("/index.html", ResponseServer.staticPath("/index.html?webaa=85"));
        assertEquals("/main.js", ResponseServer.staticPath("/main.js?v=86"));
        assertEquals("/async_decoder.js", ResponseServer.staticPath("/async_decoder.js?v=86"));
        assertEquals("", ResponseServer.staticPath("/other/main.js"));
        assertEquals("", ResponseServer.staticPath("/getsocketport?x=1"));
        assertEquals("", ResponseServer.staticPath("/pair"));
    }
}
