package uk.co.speedfox.intercomtest;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Минимальная реализация HTTP Digest (RFC 2617/7616) для ISAPI.
 * Поддерживаются MD5 и MD5-sess, qop=auth и вариант без qop.
 */
public final class HttpDigest {

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final char[] HEX = "0123456789abcdef".toCharArray();

    private HttpDigest() {
    }

    public static String randomCnonce() {
        byte[] bytes = new byte[8];
        RANDOM.nextBytes(bytes);
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(HEX[(b >> 4) & 0x0F]).append(HEX[b & 0x0F]);
        }
        return sb.toString();
    }

    public static String authorization(String method,
                                       String uri,
                                       String username,
                                       String password,
                                       String challengeHeader,
                                       int nonceCount,
                                       String cnonce) {
        Map<String, String> p = parseChallenge(challengeHeader);
        String realm = value(p, "realm", "");
        String nonce = value(p, "nonce", "");
        String opaque = p.get("opaque");
        String algorithm = value(p, "algorithm", "MD5");
        String qop = chooseQop(p.get("qop"));

        String ha1 = md5(username + ":" + realm + ":" + password);
        if ("MD5-sess".equalsIgnoreCase(algorithm)) {
            ha1 = md5(ha1 + ":" + nonce + ":" + cnonce);
        }
        String ha2 = md5(method.toUpperCase(Locale.US) + ":" + uri);

        String response;
        String nc = String.format(Locale.US, "%08x", nonceCount);
        if (qop != null) {
            response = md5(ha1 + ":" + nonce + ":" + nc + ":" + cnonce + ":" + qop + ":" + ha2);
        } else {
            response = md5(ha1 + ":" + nonce + ":" + ha2);
        }

        StringBuilder sb = new StringBuilder(256);
        sb.append("Digest username=\"").append(escape(username)).append('"');
        sb.append(", realm=\"").append(escape(realm)).append('"');
        sb.append(", nonce=\"").append(escape(nonce)).append('"');
        sb.append(", uri=\"").append(escape(uri)).append('"');
        sb.append(", response=\"").append(response).append('"');
        if (p.containsKey("algorithm")) {
            sb.append(", algorithm=").append(algorithm);
        }
        if (qop != null) {
            sb.append(", qop=").append(qop);
            sb.append(", nc=").append(nc);
            sb.append(", cnonce=\"").append(escape(cnonce)).append('"');
        }
        if (opaque != null) {
            sb.append(", opaque=\"").append(escape(opaque)).append('"');
        }
        return sb.toString();
    }

    public static Map<String, String> parseChallenge(String header) {
        Map<String, String> result = new LinkedHashMap<>();
        if (header == null) {
            return result;
        }
        String s = header.trim();
        if (s.regionMatches(true, 0, "Digest ", 0, 7)) {
            s = s.substring(7);
        }
        int i = 0;
        while (i < s.length()) {
            while (i < s.length() && (s.charAt(i) == ',' || Character.isWhitespace(s.charAt(i)))) {
                i++;
            }
            int eq = s.indexOf('=', i);
            if (eq < 0) {
                break;
            }
            String key = s.substring(i, eq).trim().toLowerCase(Locale.US);
            i = eq + 1;
            while (i < s.length() && Character.isWhitespace(s.charAt(i))) {
                i++;
            }
            String value;
            if (i < s.length() && s.charAt(i) == '"') {
                i++;
                StringBuilder sb = new StringBuilder();
                while (i < s.length()) {
                    char c = s.charAt(i++);
                    if (c == '\\' && i < s.length()) {
                        sb.append(s.charAt(i++));
                    } else if (c == '"') {
                        break;
                    } else {
                        sb.append(c);
                    }
                }
                value = sb.toString();
            } else {
                int end = s.indexOf(',', i);
                if (end < 0) {
                    end = s.length();
                }
                value = s.substring(i, end).trim();
                i = end;
            }
            result.put(key, value);
        }
        return result;
    }

    private static String chooseQop(String qop) {
        if (qop == null || qop.isEmpty()) {
            return null;
        }
        String[] parts = qop.split(",");
        for (String part : parts) {
            if ("auth".equalsIgnoreCase(part.trim())) {
                return "auth";
            }
        }
        return null;
    }

    private static String value(Map<String, String> map, String key, String def) {
        String v = map.get(key);
        return v == null ? def : v;
    }

    public static String md5(String data) {
        try {
            MessageDigest md = MessageDigest.getInstance("MD5");
            byte[] digest = md.digest(data.getBytes(java.nio.charset.StandardCharsets.ISO_8859_1));
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                sb.append(HEX[(b >> 4) & 0x0F]).append(HEX[b & 0x0F]);
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("MD5 недоступен", e);
        }
    }

    private static String escape(String value) {
        return value.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}
