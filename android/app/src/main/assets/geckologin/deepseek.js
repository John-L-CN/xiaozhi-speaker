// Content script for chat.deepseek.com: reads localStorage.userToken after login
// and relays it to the background script -> native app.
(function () {
  "use strict";
  var last = "";

  function extract() {
    try {
      var raw = localStorage.getItem("userToken");
      if (!raw) return "";
      var s = String(raw).trim();
      if (!s) return "";
      if (s.charAt(0) === '"') {
        try { s = JSON.parse(s); } catch (e) {}
      }
      if (s && typeof s === "object" && s.value) {
        s = s.value;
      }
      s = String(s == null ? "" : s).trim();
      if (/^bearer\s+/i.test(s)) s = s.slice(7).trim();
      if (!s || s === "null" || s === "undefined") return "";
      return s;
    } catch (e) {
      return "";
    }
  }

  function tick() {
    var t = extract();
    if (t && t !== last) {
      last = t;
      try {
        browser.runtime.sendMessage({ type: "deepseek_token", token: t });
      } catch (e) {}
    }
  }

  setInterval(tick, 1200);
  tick();
})();
