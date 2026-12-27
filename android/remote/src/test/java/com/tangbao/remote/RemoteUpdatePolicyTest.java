package com.tangbao.remote;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import static org.junit.Assert.*;

public class RemoteUpdatePolicyTest {

    private static JSONObject asset(String name, String url, long size, String digest) throws Exception {
        JSONObject o = new JSONObject();
        o.put("name", name);
        o.put("browser_download_url", url);
        o.put("size", size);
        if (digest != null) o.put("digest", digest);
        return o;
    }

    private static JSONObject release(String tag, boolean draft, boolean pre, JSONArray assets) throws Exception {
        JSONObject o = new JSONObject();
        o.put("tag_name", tag);
        o.put("html_url", "https://github.com/John-L-CN/xiaozhi-speaker/releases/tag/" + tag);
        o.put("draft", draft);
        o.put("prerelease", pre);
        o.put("assets", assets);
        return o;
    }

    @Test
    public void assetVersionOnlyMatchesRemoteApks() {
        assertEquals("1.0.4", RemoteUpdatePolicy.assetVersion("tangbao-remote-v1.0.4.apk"));
        assertEquals("1.2.3", RemoteUpdatePolicy.assetVersion("tangbao-remote-v1.2.3.apk"));
        assertEquals("", RemoteUpdatePolicy.assetVersion("tangbao-speaker-v1.12.32-arm64-v8a.apk"));
        assertEquals("", RemoteUpdatePolicy.assetVersion("tangbao-remote.apk"));
        assertEquals("", RemoteUpdatePolicy.assetVersion("tangbao-remote-v1..4.apk"));
        assertEquals("", RemoteUpdatePolicy.assetVersion("tangbao-remote-v1.0.4.apk.tmp"));
        assertEquals("", RemoteUpdatePolicy.assetVersion(null));
    }

    @Test
    public void parseInfoPicksRemoteAssetAmongSpeakerApks() throws Exception {
        JSONArray arr = new JSONArray();
        arr.put(asset("tangbao-speaker-v1.12.32-arm64-v8a.apk",
                "https://github.com/John-L-CN/xiaozhi-speaker/releases/download/v1.12.32/speaker.apk", 1000, null));
        arr.put(asset("tangbao-remote-v1.0.4.apk",
                "https://github.com/John-L-CN/xiaozhi-speaker/releases/download/v1.12.32/tangbao-remote-v1.0.4.apk",
                123456, "sha256:ABCDEF0123456789"));
        RemoteUpdatePolicy.Info info = RemoteUpdatePolicy.parseInfo(release("v1.12.32", false, false, arr));
        assertNotNull(info);
        assertEquals("1.0.4", info.version);
        assertEquals("tangbao-remote-v1.0.4.apk", info.assetName);
        assertEquals("abcdef0123456789", info.digest);
        assertEquals(123456, info.size);
        assertTrue(info.isNewerThan("1.0.3"));
        assertTrue(info.isNewerThan("1.0.2"));
        assertFalse(info.isNewerThan("1.0.4"));
        assertFalse(info.isNewerThan("1.0.10"));
        assertEquals(-1, RemoteUpdatePolicy.compareVersions("1.0.2", "1.0.10"));
    }

    @Test
    public void parseInfoHandlesMissingRemoteAssetAndRejectsBadInputs() throws Exception {
        JSONArray onlySpeaker = new JSONArray();
        onlySpeaker.put(asset("tangbao-speaker-v1.12.32-arm64-v8a.apk",
                "https://github.com/John-L-CN/xiaozhi-speaker/releases/download/v1.12.32/a.apk", 1000, null));
        assertNull(RemoteUpdatePolicy.parseInfo(release("v1.12.32", false, false, onlySpeaker)));

        JSONArray badUrl = new JSONArray();
        badUrl.put(asset("tangbao-remote-v1.0.4.apk", "http://evil.example/x.apk", 1000, null));
        try {
            RemoteUpdatePolicy.parseInfo(release("v1.12.32", false, false, badUrl));
            fail("non-github url must be rejected");
        } catch (IllegalArgumentException expected) {
        }
        try {
            RemoteUpdatePolicy.parseInfo(release("v1.12.32", true, false, onlySpeaker));
            fail("draft release must be rejected");
        } catch (IllegalArgumentException expected) {
        }
        try {
            RemoteUpdatePolicy.parseInfo(release("v1.12.32", false, true, onlySpeaker));
            fail("prerelease must be rejected");
        } catch (IllegalArgumentException expected) {
        }
    }

    @Test
    public void mirrorUrlsWrapApiAndBrowserUrls() {
        assertTrue(RemoteUpdatePolicy.apiUrl(0).startsWith("https://gh-proxy.com/https://api.github.com/"));
        assertTrue(RemoteUpdatePolicy.apiUrl(99).startsWith("https://api.github.com/"));
        assertEquals("https://gh-proxy.com/https://github.com/x/a.apk",
                RemoteUpdatePolicy.downloadUrl(0, "https://github.com/x/a.apk"));
        assertEquals("https://github.com/x/a.apk", RemoteUpdatePolicy.downloadUrl(3, "https://github.com/x/a.apk"));
    }
}
