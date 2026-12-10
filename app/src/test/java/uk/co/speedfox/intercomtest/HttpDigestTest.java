package uk.co.speedfox.intercomtest;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.Map;

public class HttpDigestTest {

    /** Пример из RFC 2617, раздел 3.5 (qop=auth, nc=1, cnonce=0a4f113b). */
    @Test
    public void rfc2617Vector() {
        String challenge = "Digest realm=\"testrealm@host.com\", "
                + "qop=\"auth,auth-int\", "
                + "nonce=\"dcd98b7102dd2f0e8b11d0f600bfb0c093\", "
                + "opaque=\"5ccc069c403ebaf9f0171e9517f40e41\"";
        String header = HttpDigest.authorization("GET", "/dir/index.html",
                "Mufasa", "Circle Of Life", challenge, 1, "0a4f113b");
        assertTrue(header, header.contains("response=\"6629fae49393a05397450978507c4ef1\""));
        assertTrue(header, header.contains("qop=auth"));
        assertTrue(header, header.contains("nc=00000001"));
        assertTrue(header, header.contains("opaque=\"5ccc069c403ebaf9f0171e9517f40e41\""));
        assertTrue(header, header.startsWith("Digest username=\"Mufasa\""));
        assertFalse("лишняя запятая после Digest ломает авторизацию", header.contains("Digest ,"));
    }

    /** Пример из RFC 2069 (без qop). */
    @Test
    public void rfc2069Vector() {
        String challenge = "Digest realm=\"testrealm@host.com\", "
                + "nonce=\"dcd98b7102dd2f0e8b11d0f600bfb0c093\"";
        String header = HttpDigest.authorization("GET", "/dir/index.html",
                "Mufasa", "Circle Of Life", challenge, 1, "unused");
        assertTrue(header, header.contains("response=\"670fd8c2df070c60b045671b8b24ff02\""));
        assertTrue(header, !header.contains("qop="));
    }

    @Test
    public void parsesChallenge() {
        Map<String, String> map = HttpDigest.parseChallenge(
                "Digest realm=\"DS-I114W\", nonce=\"abc123\", qop=\"auth\", stale=FALSE");
        assertEquals("DS-I114W", map.get("realm"));
        assertEquals("abc123", map.get("nonce"));
        assertEquals("auth", map.get("qop"));
        assertEquals("FALSE", map.get("stale"));
    }

    @Test
    public void md5KnownValue() {
        assertEquals("939e7578ed9e3c518a452acee763bce9",
                HttpDigest.md5("Mufasa:testrealm@host.com:Circle Of Life"));
    }
}
