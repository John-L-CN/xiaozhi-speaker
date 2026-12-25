package com.tangbao.speaker.update;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class UpdatePolicyTest {

    @Test
    public void normalizeVersionStripsPrefixAndPrereleaseSuffix() {
        assertEquals("1.12.4", UpdatePolicy.normalizeVersion("v1.12.4"));
        assertEquals("2.0", UpdatePolicy.normalizeVersion("release-2.0-beta.1"));
        assertEquals("", UpdatePolicy.normalizeVersion("latest"));
        assertEquals("", UpdatePolicy.normalizeVersion(null));
    }

    @Test
    public void compareVersionsHandlesMultiDigitSegments() {
        assertTrue(UpdatePolicy.compareVersions("1.12.10", "1.12.6") > 0);
        assertTrue(UpdatePolicy.compareVersions("1.12.4", "1.12.4") == 0);
        assertTrue(UpdatePolicy.compareVersions("v1.12.4", "1.12.4") == 0);
        assertTrue(UpdatePolicy.compareVersions("1.12", "1.12.0") == 0);
        assertTrue(UpdatePolicy.compareVersions("1.9.9", "1.12.0") < 0);
        assertTrue(UpdatePolicy.compareVersions("2.0", "1.99.99") > 0);
    }

    @Test
    public void isNewerOnlyForGreaterVersion() {
        assertTrue(UpdatePolicy.isNewer("v1.13.0", "1.12.6"));
        assertFalse(UpdatePolicy.isNewer("v1.12.6", "1.12.6"));
        assertFalse(UpdatePolicy.isNewer("v1.12.4", "1.12.6"));
    }

    @Test
    public void ignoresLegacyFullAssetsAndPicksStandardApk() throws Exception {
        String[] abi = {"armeabi-v7a"};
        JSONArray both = new JSONArray();
        both.put(new JSONObject().put("name", "speaker-v2.0.0-armeabi-v7a-full.apk"));
        assertNull(UpdatePolicy.pickAsset(both, abi));
        both.put(new JSONObject().put("name", "speaker-v2.0.0-armeabi-v7a.apk"));
        assertEquals(both.get(1), UpdatePolicy.pickAsset(both, abi));
    }

    @Test
    public void picksAssetForFirstSupportedAbi() throws Exception {
        JSONArray assets = assets();
        JSONObject arm64 = UpdatePolicy.pickAsset(assets,
                new String[]{"arm64-v8a", "armeabi-v7a", "armeabi"});
        assertNotNull(arm64);
        assertEquals("xiaozhi-speaker-1.13.0-arm64-v8a.apk", arm64.getString("name"));

        JSONObject x8664 = UpdatePolicy.pickAsset(assets, new String[]{"x86_64", "x86"});
        assertNotNull(x8664);
        assertEquals("xiaozhi-speaker-1.13.0-x86_64.apk", x8664.getString("name"));
    }

    @Test
    public void picksTangbaoNamedReleaseAssets() throws Exception {
        JSONArray assets = new JSONArray();
        assets.put(new JSONObject().put("name", "tangbao-speaker-v1.12.27-arm64-v8a.apk"));
        assets.put(new JSONObject().put("name", "tangbao-speaker-v1.12.27-universal.apk"));
        JSONObject arm64 = UpdatePolicy.pickAsset(assets, new String[]{"arm64-v8a"});
        assertNotNull(arm64);
        assertEquals("tangbao-speaker-v1.12.27-arm64-v8a.apk", arm64.getString("name"));
        JSONObject fallback = UpdatePolicy.pickAsset(assets, new String[]{"mips"});
        assertNotNull(fallback);
        assertEquals("tangbao-speaker-v1.12.27-universal.apk", fallback.getString("name"));
    }

    @Test
    public void picksUniversalWhenDeviceAbiHasNoDedicatedAsset() throws Exception {
        JSONArray assets = new JSONArray();
        assets.put(new JSONObject().put("name", "xiaozhi-speaker-1.13.0-arm64-v8a.apk"));
        assets.put(new JSONObject().put("name", "xiaozhi-speaker-1.13.0-universal.apk"));
        JSONObject picked = UpdatePolicy.pickAsset(assets, new String[]{"mips"});
        assertNotNull(picked);
        assertEquals("xiaozhi-speaker-1.13.0-universal.apk", picked.getString("name"));
    }

    @Test
    public void returnsNullWhenNoCompatibleAssetExists() throws Exception {
        JSONArray assets = new JSONArray();
        assets.put(new JSONObject().put("name", "xiaozhi-speaker-1.13.0-arm64-v8a.apk"));
        assertNull(UpdatePolicy.pickAsset(assets, new String[]{"mips"}));
        assertNull(UpdatePolicy.pickAsset(null, new String[]{"arm64-v8a"}));
    }

    @Test
    public void mirrorUrlsKeepGitHubFallback() {
        assertEquals("https://gh-proxy.com/" + UpdatePolicy.LATEST_API, UpdatePolicy.apiUrl(0));
        assertEquals(UpdatePolicy.LATEST_API,
                UpdatePolicy.apiUrl(UpdatePolicy.mirrorCount() - 1));
        String browser = "https://github.com/John-L-CN/xiaozhi-speaker/releases/download/v1.13.0/a.apk";
        assertEquals("https://gh-proxy.com/" + browser, UpdatePolicy.downloadUrl(0, browser));
        assertEquals(browser, UpdatePolicy.downloadUrl(UpdatePolicy.mirrorCount() - 1, browser));
    }

    @Test
    public void updateInfoRoundTripsThroughPersistedJson() throws Exception {
        UpdateManager.UpdateInfo info = new UpdateManager.UpdateInfo("1.13.0", "v1.13.0",
                "1.13.0 title", "https://github.com/John-L-CN/xiaozhi-speaker/releases/tag/v1.13.0",
                "xiaozhi-speaker-1.13.0-arm64-v8a.apk",
                "https://github.com/John-L-CN/xiaozhi-speaker/releases/download/v1.13.0/xiaozhi-speaker-1.13.0-arm64-v8a.apk",
                123456L, "abcdef");
        UpdateManager.UpdateInfo copy = UpdateManager.UpdateInfo.fromJson(info.toJson());
        assertNotNull(copy);
        assertEquals("1.13.0", copy.version);
        assertEquals("v1.13.0", copy.tag);
        assertEquals(123456L, copy.size);
        assertEquals("abcdef", copy.digest);
        assertEquals(info.assetName, copy.assetName);
        assertEquals(info.downloadUrl, copy.downloadUrl);
    }

    @Test
    public void updateInfoRejectsTraversalAndNonGithubUrl() throws Exception {
        JSONObject badName = new JSONObject()
                .put("version", "1.13.0")
                .put("assetName", "../evil.apk")
                .put("downloadUrl", "https://github.com/a/b.apk");
        assertNull(UpdateManager.UpdateInfo.fromJson(badName));
        JSONObject badUrl = new JSONObject()
                .put("version", "1.13.0")
                .put("assetName", "x.apk")
                .put("downloadUrl", "https://example.com/a.apk");
        assertNull(UpdateManager.UpdateInfo.fromJson(badUrl));
    }

    private static JSONArray assets() throws Exception {
        JSONArray a = new JSONArray();
        a.put(new JSONObject().put("name", "xiaozhi-speaker-1.13.0-armeabi-v7a.apk"));
        a.put(new JSONObject().put("name", "xiaozhi-speaker-1.13.0-arm64-v8a.apk"));
        a.put(new JSONObject().put("name", "xiaozhi-speaker-1.13.0-x86.apk"));
        a.put(new JSONObject().put("name", "xiaozhi-speaker-1.13.0-x86_64.apk"));
        a.put(new JSONObject().put("name", "xiaozhi-speaker-1.13.0-universal.apk"));
        return a;
    }
}
