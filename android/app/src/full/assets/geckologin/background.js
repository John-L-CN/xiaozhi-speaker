// dsh-login-helper background script (GeckoView built-in extension, MV2).
// Polls Doubao cookies via browser.cookies and forwards login state to the app
// through native messaging; also relays the DeepSeek token from the content script.
(function () {
  "use strict";
  var NATIVE_APP = "dshLogin";
  var AUTH_KEYS = ["sessionid", "sessionid_ss", "sid_tt", "sid_guard", "uid_tt", "uid_tt_ss"];
  var lastCookieSig = "";
  var lastToken = "";

  function send(payload) {
    try {
      var p = browser.runtime.sendNativeMessage(NATIVE_APP, JSON.stringify(payload));
      if (p && typeof p.catch === "function") {
        p.catch(function () {});
      }
    } catch (e) {}
  }

  function pollCookies() {
    try {
      browser.cookies.getAll({ domain: "doubao.com" }).then(function (list) {
        var cookies = [];
        var hasAuth = false;
        (list || []).forEach(function (c) {
          if (!c || !c.name || !c.value) return;
          cookies.push({ name: String(c.name), value: String(c.value), domain: String(c.domain || "") });
          if (AUTH_KEYS.indexOf(String(c.name)) >= 0) hasAuth = true;
        });
        if (!hasAuth) {
          lastCookieSig = "";
          return;
        }
        cookies.sort(function (a, b) {
          return a.name < b.name ? -1 : (a.name > b.name ? 1 : 0);
        });
        var sig = cookies.map(function (c) { return c.name + "=" + c.value; }).join("; ");
        if (sig === lastCookieSig) return;
        lastCookieSig = sig;
        send({ type: "doubao_cookies", cookies: cookies });
      }).catch(function () {});
    } catch (e) {}
  }

  setInterval(pollCookies, 1500);
  pollCookies();

  browser.runtime.onMessage.addListener(function (msg) {
    if (!msg) return;
    if (msg.type === "deepseek_token" && msg.token) {
      var t = String(msg.token);
      if (t === lastToken) return;
      lastToken = t;
      send({ type: "deepseek_token", token: t });
    }
  });
})();
