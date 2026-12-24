package com.tangbao.speaker.data;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/** {@link DoubaoCookieParser} 提取原始 Cookie、请求头与 Copy as cURL / fetch 文本的单测。 */
public class DoubaoCookieParserTest {

    @Test
    public void passesRawCookieThrough() {
        String cookie = DoubaoCookieParser.extractCookie(" sessionid=abc; ttwid=xyz ");
        assertTrue(cookie.contains("sessionid=abc"));
        assertTrue(cookie.contains("ttwid=xyz"));
        assertEquals("sessionid=abc; ttwid=xyz", cookie);
        assertEquals("", DoubaoCookieParser.extractCookie(null));
        assertEquals("", DoubaoCookieParser.extractCookie("   "));
    }

    @Test
    public void stripsCookieHeaderPrefix() {
        String cookie = DoubaoCookieParser.extractCookie("Cookie: sessionid=abc; sid_tt=def; ttwid=xyz");
        assertEquals("sessionid=abc; sid_tt=def; ttwid=xyz", cookie);
    }

    @Test
    public void extractsFromChromeBashCurl() {
        String curl = "curl 'https://www.doubao.com/chat/' \\\n"
                + "  -H 'accept: */*' \\\n"
                + "  -H 'cookie: sessionid=abc; ttwid=xyz; uid_tt=13' \\\n"
                + "  -H 'user-agent: Mozilla/5.0' \\\n"
                + "  --compressed";
        String cookie = DoubaoCookieParser.extractCookie(curl);
        assertEquals("sessionid=abc; ttwid=xyz; uid_tt=13", cookie);
    }

    @Test
    public void extractsFromChromeCmdCurl() {
        String curl = "curl ^\"https://www.doubao.com/chat/^\" ^\r\n"
                + "  -H ^\"accept: */*^\" ^\r\n"
                + "  -H ^\"cookie: sessionid=abc; sid_guard=zzz^\" ^\r\n"
                + "  -H ^\"user-agent: Mozilla/5.0^\"";
        String cookie = DoubaoCookieParser.extractCookie(curl);
        assertEquals("sessionid=abc; sid_guard=zzz", cookie);
    }

    @Test
    public void extractsFromCurlCookieOption() {
        String curl = "curl --compressed -b 'ttwid=xyz; sessionid=abc' https://www.doubao.com/chat/";
        String cookie = DoubaoCookieParser.extractCookie(curl);
        assertEquals("ttwid=xyz; sessionid=abc", cookie);
    }

    @Test
    public void extractsFromCopyAsFetch() {
        String fetch = "fetch(\"https://www.doubao.com/chat/\", {\n"
                + "  \"headers\": {\n"
                + "    \"cookie\": \"sessionid=abc; ttwid=xyz\",\n"
                + "    \"user-agent\": \"Mozilla/5.0\"\n"
                + "  },\n"
                + "  \"method\": \"GET\"\n"
                + "});";
        String cookie = DoubaoCookieParser.extractCookie(fetch);
        assertEquals("sessionid=abc; ttwid=xyz", cookie);
    }

    @Test
    public void returnsEmptyWhenCommandHasNoCookie() {
        String curl = "curl 'https://www.doubao.com/chat/' \\\n  -H 'accept: */*' \\\n  -H 'user-agent: Mozilla/5.0'";
        assertEquals("", DoubaoCookieParser.extractCookie(curl));
    }
}
