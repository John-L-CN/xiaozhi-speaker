package com.tangbao.remote;

import org.junit.Test;

import java.util.TreeMap;

import static org.junit.Assert.*;

public class CredentialParserTest {

    @Test
    public void extractsRawHeaderAndCurlCookie() {
        assertEquals("sessionid=abc; ttwid=xyz",
                CredentialParser.extractDoubaoCookie(" sessionid=abc; ttwid=xyz "));
        assertEquals("sessionid=abc; sid_tt=def",
                CredentialParser.extractDoubaoCookie("Cookie: sessionid=abc; sid_tt=def"));
        String curl = "curl 'https://www.doubao.com/samantha/chat/completion' \\\n"
                + "  -H 'cookie: sessionid=abc; ttwid=xyz' \\\n"
                + "  --data-raw '{}'";
        assertEquals("sessionid=abc; ttwid=xyz", CredentialParser.extractDoubaoCookie(curl));
        assertEquals("", CredentialParser.extractDoubaoCookie("curl https://www.doubao.com/chat/"));
        assertEquals("", CredentialParser.extractDoubaoCookie("   "));
        assertEquals("", CredentialParser.extractDoubaoCookie("no equals here"));
    }

    @Test
    public void mergesCookiesAndDetectsAuthKeys() {
        TreeMap<String, String> jar = new TreeMap<>();
        CredentialParser.mergeCookieJar(jar, "ttwid=xyz; sessionid=abc");
        CredentialParser.mergeCookieJar(jar, "ttwid=new; foo=bar");
        String cookie = CredentialParser.formatCookieJar(jar);
        assertEquals("foo=bar; sessionid=abc; ttwid=new", cookie);
        assertTrue(CredentialParser.hasDoubaoAuthCookie(cookie));
        assertFalse(CredentialParser.hasDoubaoAuthCookie("ttwid=xyz"));
    }

    @Test
    public void parsesDeepSeekTokens() {
        assertEquals("tok-1", CredentialParser.parseDeepSeekToken("tok-1"));
        assertEquals("tok-1", CredentialParser.parseDeepSeekToken("\"tok-1\""));
        assertEquals("tok-1", CredentialParser.parseDeepSeekToken("{\"value\":\"tok-1\"}"));
        assertEquals("tok-1", CredentialParser.parseDeepSeekToken("Bearer tok-1"));
        assertEquals("", CredentialParser.parseDeepSeekToken("null"));
        assertEquals("", CredentialParser.parseDeepSeekToken(""));
    }

    @Test
    public void expiredCookieHeadersOnlyTargetsNamedCookies() {
        java.util.List<String> out = CredentialParser.expiredCookieHeaders(
                "sessionid=abc; ttwid=xyz; broken; =bad");
        assertEquals(java.util.Arrays.asList(
                "sessionid=; Max-Age=0; Path=/",
                "ttwid=; Max-Age=0; Path=/"), out);
        assertTrue(CredentialParser.expiredCookieHeaders(null).isEmpty());
        assertTrue(CredentialParser.expiredCookieHeaders("  ").isEmpty());
    }
}
