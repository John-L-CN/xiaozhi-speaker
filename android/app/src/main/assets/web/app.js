(function () {
  "use strict";

  const $ = (s, root = document) => root.querySelector(s);
  const $$ = (s, root = document) => Array.from(root.querySelectorAll(s));

  const state = {
    tab: "overview",
    cfg: null,
    status: null,
    seq: 0,
    events: [],
    alarms: [],
    editingAlarm: null,
    folderCur: "",
    folderParent: "",
    folderBuiltin: "",
    meterTimer: null,
    pollTimer: null,
    toastTimer: null,
    patchTimers: {},
    logs: [],
    logSeq: 0,
    logPaused: false,
    logTimer: null,
    seekingMusic: false
  };

  const TAB_TITLES = {
    overview: "总览与遥控",
    ai: "AI 对话服务",
    wake: "唤醒与音频",
    dialog: "打断与对话",
    music: "音乐与技能",
    alarms: "闹钟与倒计时",
    weather: "天气设置",
    display: "外观与相册",
    system: "后台安全与备份",
    logs: "运行日志"
  };

  function toast(msg, durationMs) {
    const el = $("#toast");
    el.textContent = msg;
    el.classList.remove("hidden");
    clearTimeout(state.toastTimer);
    state.toastTimer = setTimeout(() => el.classList.add("hidden"), durationMs || 2600);
  }

  function esc(s) {
    return String(s == null ? "" : s)
      .replace(/&/g, "&amp;").replace(/</g, "&lt;")
      .replace(/>/g, "&gt;").replace(/"/g, "&quot;");
  }

  // ─── 统一弹窗：选择列表 / 确认框 / 日期时间选择器（苹果风圆角卡片） ───
  const UI_ICON_CARET = '<svg viewBox="0 0 12 8" width="10" height="7" aria-hidden="true"><path d="M1 1.5l5 5 5-5" fill="none" stroke="currentColor" stroke-width="1.6" stroke-linecap="round" stroke-linejoin="round"/></svg>';
  let uiModal = null;

  function closeUiModal() {
    if (!uiModal) return;
    const old = uiModal;
    uiModal = null;
    if (old.parentNode) old.parentNode.removeChild(old);
  }

  function makeUiBackdrop(extraClass) {
    const wrap = document.createElement("div");
    wrap.className = "modal-backdrop ui-layer " + (extraClass || "");
    wrap.addEventListener("click", (e) => {
      if (e.target === wrap) closeUiModal();
    });
    return wrap;
  }

  function uiConfirm(message, onOk, opts = {}) {
    closeUiModal();
    const wrap = makeUiBackdrop("ui-confirm-backdrop");
    const card = document.createElement("div");
    card.className = "modal ui-confirm";
    card.setAttribute("role", "dialog");
    card.setAttribute("aria-modal", "true");

    const title = document.createElement("div");
    title.className = "ui-confirm-title";
    title.textContent = opts.title || "请确认";
    const msg = document.createElement("div");
    msg.className = "ui-confirm-msg";
    msg.textContent = message == null ? "" : String(message);

    const actions = document.createElement("div");
    actions.className = "ui-confirm-actions";
    const cancelBtn = document.createElement("button");
    cancelBtn.type = "button";
    cancelBtn.className = "btn";
    cancelBtn.textContent = opts.cancelText || "取消";
    const okBtn = document.createElement("button");
    okBtn.type = "button";
    okBtn.className = "btn " + (opts.danger ? "btn-danger" : "btn-primary");
    okBtn.textContent = opts.okText || (opts.danger ? "确定删除" : "确定");
    cancelBtn.addEventListener("click", closeUiModal);
    okBtn.addEventListener("click", () => {
      closeUiModal();
      if (typeof onOk === "function") onOk();
    });
    actions.appendChild(cancelBtn);
    actions.appendChild(okBtn);
    card.appendChild(title);
    card.appendChild(msg);
    card.appendChild(actions);
    wrap.appendChild(card);
    document.body.appendChild(wrap);
    uiModal = wrap;
    setTimeout(() => okBtn.focus(), 30);
  }

  function uiPicker(title, options, selectedIndex, onPick, opts = {}) {
    closeUiModal();
    const wrap = makeUiBackdrop("ui-picker-backdrop");
    const card = document.createElement("div");
    card.className = "modal ui-picker";
    card.setAttribute("role", "dialog");
    card.setAttribute("aria-modal", "true");

    if (title) {
      const h = document.createElement("div");
      h.className = "ui-picker-title";
      h.textContent = title;
      card.appendChild(h);
    }
    const list = document.createElement("div");
    list.className = "ui-picker-list";
    let selectedEl = null;
    options.forEach((opt, i) => {
      const btn = document.createElement("button");
      btn.type = "button";
      btn.className = "ui-picker-item" + (i === selectedIndex ? " selected" : "");
      btn.setAttribute("role", "option");
      btn.setAttribute("aria-selected", i === selectedIndex ? "true" : "false");
      const label = document.createElement("span");
      label.textContent = opt.label;
      const check = document.createElement("span");
      check.className = "ui-picker-check";
      check.textContent = "✓";
      btn.appendChild(label);
      btn.appendChild(check);
      btn.addEventListener("click", () => {
        closeUiModal();
        if (typeof onPick === "function") onPick(i, opt);
      });
      list.appendChild(btn);
      if (i === selectedIndex) selectedEl = btn;
    });
    card.appendChild(list);

    const cancel = document.createElement("button");
    cancel.type = "button";
    cancel.className = "ui-picker-cancel";
    cancel.textContent = opts.cancelText || "取消";
    cancel.addEventListener("click", closeUiModal);
    card.appendChild(cancel);

    wrap.appendChild(card);
    document.body.appendChild(wrap);
    uiModal = wrap;
    setTimeout(() => {
      if (selectedEl) selectedEl.scrollIntoView({ block: "nearest" });
    }, 20);
  }

  function pad2(n) {
    return String(n).padStart(2, "0");
  }

  function parseDateValue(raw) {
    const m = /^(\d{4})-(\d{2})-(\d{2})/.exec(raw || "");
    if (m) return { y: parseInt(m[1], 10), m: parseInt(m[2], 10), d: parseInt(m[3], 10) };
    const now = new Date();
    return { y: now.getFullYear(), m: now.getMonth() + 1, d: now.getDate() };
  }

  function parseTimeValue(raw) {
    const m = /^(\d{2}):(\d{2})/.exec(raw || "");
    if (m) return { h: parseInt(m[1], 10), mi: parseInt(m[2], 10) };
    const now = new Date();
    return { h: now.getHours(), mi: now.getMinutes() };
  }

  function daysInMonth(y, m) {
    return new Date(y, m, 0).getDate();
  }

  function uiDateTimePicker(kind, rawValue, title, onPick) {
    closeUiModal();
    const wrap = makeUiBackdrop("ui-datetime-backdrop");
    const card = document.createElement("div");
    card.className = "modal ui-datetime";
    card.setAttribute("role", "dialog");
    card.setAttribute("aria-modal", "true");

    const h = document.createElement("div");
    h.className = "ui-datetime-title";
    h.textContent = title || (kind === "time" ? "选择时间" : "选择日期");
    card.appendChild(h);

    const colsBox = document.createElement("div");
    colsBox.className = "ui-datetime-cols";
    card.appendChild(colsBox);

    const state = kind === "time" ? parseTimeValue(rawValue) : parseDateValue(rawValue);
    let pickedDay = kind === "date" ? state.d : 1;
    const columns = [];

    function addColumn(values, selectedIndex, format, onSelect) {
      const col = document.createElement("div");
      col.className = "ui-datetime-col";
      const colState = { el: col, values, selected: selectedIndex, buttons: [] };
      values.forEach((v, i) => {
        const btn = document.createElement("button");
        btn.type = "button";
        btn.className = "ui-datetime-item" + (i === selectedIndex ? " selected" : "");
        btn.textContent = format(v);
        btn.addEventListener("click", () => {
          if (colState.selected === i) return;
          colState.selected = i;
          colState.buttons.forEach((b, bi) => b.classList.toggle("selected", bi === i));
          if (onSelect) onSelect(v, i);
        });
        col.appendChild(btn);
        colState.buttons.push(btn);
      });
      columns.push(colState);
      colsBox.appendChild(col);
      return colState;
    }

    if (kind === "time") {
      const hours = [];
      for (let i = 0; i < 24; i++) hours.push(i);
      const minutes = [];
      for (let i = 0; i < 60; i++) minutes.push(i);
      addColumn(hours, state.h, (v) => pad2(v) + " 时", (v) => { state.h = v; });
      addColumn(minutes, state.mi, (v) => pad2(v) + " 分", (v) => { state.mi = v; });
    } else {
      const now = new Date();
      const yearNow = now.getFullYear();
      const years = [];
      for (let y = yearNow - 2; y <= yearNow + 6; y++) years.push(y);
      if (state.y < years[0]) years.unshift(state.y);
      if (state.y > years[years.length - 1]) years.push(state.y);
      const months = [];
      for (let m = 1; m <= 12; m++) months.push(m);
      let dayCol = null;

      function buildDayColumn() {
        if (dayCol) {
          if (dayCol.el.parentNode) dayCol.el.parentNode.removeChild(dayCol.el);
          const pos = columns.indexOf(dayCol);
          if (pos >= 0) columns.splice(pos, 1);
        }
        const max = daysInMonth(state.y, state.m);
        if (pickedDay > max) pickedDay = max;
        if (pickedDay < 1) pickedDay = 1;
        const days = [];
        for (let d = 1; d <= max; d++) days.push(d);
        dayCol = addColumn(days, pickedDay - 1, (v) => v + " 日", (v) => { pickedDay = v; });
      }

      addColumn(years, years.indexOf(state.y), (v) => v + " 年", (v) => {
        state.y = v;
        buildDayColumn();
      });
      addColumn(months, state.m - 1, (v) => pad2(v) + " 月", (v) => {
        state.m = v;
        buildDayColumn();
      });
      buildDayColumn();
    }

    const actions = document.createElement("div");
    actions.className = "ui-datetime-actions";
    const cancel = document.createElement("button");
    cancel.type = "button";
    cancel.className = "btn";
    cancel.textContent = "取消";
    cancel.addEventListener("click", closeUiModal);
    const ok = document.createElement("button");
    ok.type = "button";
    ok.className = "btn btn-primary";
    ok.textContent = "确定";
    ok.addEventListener("click", () => {
      const val = kind === "time"
        ? pad2(state.h) + ":" + pad2(state.mi)
        : state.y + "-" + pad2(state.m) + "-" + pad2(pickedDay);
      closeUiModal();
      if (typeof onPick === "function") onPick(val);
    });
    actions.appendChild(cancel);
    actions.appendChild(ok);
    card.appendChild(actions);

    wrap.appendChild(card);
    document.body.appendChild(wrap);
    uiModal = wrap;
    setTimeout(() => {
      columns.forEach((c) => {
        c.el.scrollTop = Math.max(0, c.selected * 39 - 80);
      });
    }, 20);
  }

  const SELECT_TITLES = {
    "llm-provider-preset": "选择 AI 大模型服务商",
    "llm-models-select": "选择对话模型",
    "doubao-voice-select": "选择豆包播报声音",
    "direct-asr-provider": "语音识别方式",
    "direct-tts-engine": "播报声音来源",
    "direct-search-provider": "搜索引擎来源",
    "music-search-source": "选择搜索平台",
    "am-ringtone": "选择铃声",
    "am-time": "选择时间",
    "am-fade": "渐强秒数",
    "am-snooze": "贪睡分钟",
    "am-maxring": "最长响铃时长",
    "am-add-kind": "添加触发规则",
    "log-level": "日志级别"
  };
  const CFG_TITLES = {
    "llm.provider": "选择 AI 大模型服务商",
    "llm.reasoningEffort": "选择 AI 思考深度",
    "llm.webSearchMode": "选择联网搜索方式",
    "llm.searchProvider": "搜索引擎来源",
    "asr.provider": "语音识别方式",
    "tts.engine": "播报声音来源",
    "ui.screenOffMin": "息屏时间",
    "album.transition": "相册切换特效",
    "album.motion": "画面动效"
  };

  function controlTitle(el) {
    if (el.id && SELECT_TITLES[el.id]) return SELECT_TITLES[el.id];
    if (el.dataset && el.dataset.cfg && CFG_TITLES[el.dataset.cfg]) return CFG_TITLES[el.dataset.cfg];
    if (el.classList && el.classList.contains("rule-bs-big")) return "大小周规则";
    const field = el.closest ? el.closest(".field") : null;
    if (field) {
      const lb = field.querySelector(".field-label");
      if (lb && lb.textContent.trim()) return lb.textContent.trim();
    }
    const row = el.closest ? el.closest(".row") : null;
    if (row) {
      const t = row.querySelector(".row-title");
      if (t && t.textContent.trim()) return t.textContent.trim();
    }
    return "";
  }

  function syncWrapVisibility(el, wrap) {
    const hide = el.classList.contains("hidden") || el.style.display === "none";
    if (wrap.classList.contains("hidden") !== hide) wrap.classList.toggle("hidden", hide);
  }

  function refreshSelectTrigger(sel) {
    const trigger = sel._uiTrigger;
    if (!trigger) return;
    const labelEl = trigger.querySelector(".select-label");
    const opt = sel.options && sel.selectedIndex >= 0 ? sel.options[sel.selectedIndex] : null;
    let text = opt ? String(opt.textContent || "").trim() : "";
    if (!text) text = "请选择";
    if (labelEl && labelEl.textContent !== text) labelEl.textContent = text;
    const dis = !!sel.disabled;
    if (trigger.disabled !== dis) trigger.disabled = dis;
    if (sel._uiWrap) syncWrapVisibility(sel, sel._uiWrap);
  }

  function formatDateValue(raw) {
    const m = /^(\d{4})-(\d{2})-(\d{2})/.exec(raw || "");
    return m ? m[1] + "-" + m[2] + "-" + m[3] : "";
  }

  function formatTimeValue(raw) {
    const m = /^(\d{2}):(\d{2})/.exec(raw || "");
    return m ? m[1] + ":" + m[2] : "";
  }

  function refreshDateTimeTrigger(input) {
    const trigger = input._uiTrigger;
    if (!trigger) return;
    const isTime = input.type === "time";
    const val = isTime ? formatTimeValue(input.value) : formatDateValue(input.value);
    const text = val || (isTime ? "选择时间" : "选择日期");
    const labelEl = trigger.querySelector(".select-label");
    if (labelEl && labelEl.textContent !== text) labelEl.textContent = text;
    const dis = !!input.disabled;
    if (trigger.disabled !== dis) trigger.disabled = dis;
    if (input._uiWrap) syncWrapVisibility(input, input._uiWrap);
  }

  function fireChange(el) {
    let ev;
    try {
      ev = new Event("change", { bubbles: true });
    } catch (_) {
      ev = document.createEvent("Event");
      ev.initEvent("change", true, true);
    }
    el.dispatchEvent(ev);
  }

  function buildControlWrap(el, wrapClass, nativeClass, triggerClass) {
    const wrap = document.createElement("span");
    wrap.className = wrapClass;
    const inlineW = el.style.width;
    if (inlineW && inlineW !== "100%") {
      if (inlineW === "auto") wrap.classList.add("auto");
      else wrap.style.width = inlineW;
    } else {
      wrap.style.width = "100%";
    }
    ["minWidth", "marginTop", "marginBottom", "marginLeft", "marginRight"].forEach((k) => {
      if (el.style[k]) wrap.style[k] = el.style[k];
    });
    el.parentNode.insertBefore(wrap, el);
    wrap.appendChild(el);
    el.classList.add(nativeClass);
    const trigger = document.createElement("button");
    trigger.type = "button";
    trigger.className = triggerClass;
    trigger.innerHTML = '<span class="select-label"></span><span class="select-caret">' + UI_ICON_CARET + '</span>';
    wrap.appendChild(trigger);
    el._uiWrap = wrap;
    el._uiTrigger = trigger;
    syncWrapVisibility(el, wrap);
    return trigger;
  }

  function enhanceSelect(sel) {
    if (!sel || sel._uiEnhanced || sel.multiple) return;
    sel._uiEnhanced = true;
    const trigger = buildControlWrap(sel, "select-wrap", "ui-native-select", "select-trigger");
    refreshSelectTrigger(sel);
    trigger.addEventListener("click", (e) => {
      e.preventDefault();
      e.stopPropagation();
      const options = Array.from(sel.options).map((o) => ({ label: String(o.textContent || "").trim(), value: o.value }));
      if (!options.length) return;
      uiPicker(controlTitle(sel) || "请选择", options, sel.selectedIndex, (idx) => {
        if (idx === sel.selectedIndex) return;
        sel.selectedIndex = idx;
        refreshSelectTrigger(sel);
        fireChange(sel);
      });
    });
    sel.addEventListener("change", () => refreshSelectTrigger(sel));
  }

  function enhanceDateTime(input) {
    if (!input || input._uiEnhanced) return;
    input._uiEnhanced = true;
    const trigger = buildControlWrap(input, "dt-wrap", "ui-native-datetime", "dt-trigger");
    refreshDateTimeTrigger(input);
    trigger.addEventListener("click", (e) => {
      e.preventDefault();
      e.stopPropagation();
      const kind = input.type === "time" ? "time" : "date";
      uiDateTimePicker(kind, input.value, controlTitle(input) || (kind === "time" ? "选择时间" : "选择日期"), (val) => {
        if (input.value === val) return;
        input.value = val;
        refreshDateTimeTrigger(input);
        fireChange(input);
      });
    });
    input.addEventListener("change", () => refreshDateTimeTrigger(input));
  }

  function enhanceAllControls() {
    $$("select:not(.ui-native-select)").forEach(enhanceSelect);
    $$('input[type="date"]:not(.ui-native-datetime), input[type="time"]:not(.ui-native-datetime)').forEach(enhanceDateTime);
  }

  function refreshAllTriggers() {
    $$("select.ui-native-select").forEach(refreshSelectTrigger);
    $$("input.ui-native-datetime").forEach(refreshDateTimeTrigger);
  }

  function installControlEnhancer() {
    enhanceAllControls();
    const obs = new MutationObserver(() => {
      enhanceAllControls();
      refreshAllTriggers();
    });
    obs.observe(document.body, {
      childList: true,
      subtree: true,
      attributes: true,
      attributeFilter: ["class", "style", "disabled"]
    });
    document.addEventListener("keydown", (e) => {
      if (e.key === "Escape" && uiModal) closeUiModal();
    });
  }
  async function api(url, opts = {}) {
    const o = Object.assign({ credentials: "same-origin" }, opts);
    if (o.json !== undefined) {
      o.body = JSON.stringify(o.json);
      o.headers = Object.assign({ "Content-Type": "application/json" }, o.headers || {});
      delete o.json;
    }
    const resp = await fetch(url, o);
    if (resp.status === 401) {
      showLogin(true);
      throw new Error("请先输入访问密码");
    }
    const text = await resp.text();
    let data = {};
    try { data = text ? JSON.parse(text) : {}; } catch (_) { data = { ok: false, msg: text }; }
    if (!resp.ok || data.ok === false) {
      throw new Error(data.msg || ("请求失败 (" + resp.status + ")"));
    }
    return data;
  }

  function setPath(obj, path, val) {
    const parts = path.split(".");
    let cur = obj;
    for (let i = 0; i < parts.length - 1; i++) {
      if (!cur[parts[i]] || typeof cur[parts[i]] !== "object") cur[parts[i]] = {};
      cur = cur[parts[i]];
    }
    cur[parts[parts.length - 1]] = val;
  }

  function getPath(obj, path, def) {
    if (!obj) return def;
    const parts = path.split(".");
    let cur = obj;
    for (const p of parts) {
      if (cur == null || typeof cur !== "object" || !(p in cur)) return def;
      cur = cur[p];
    }
    return cur === undefined ? def : cur;
  }

  function buildPatch(path, val) {
    const p = {};
    setPath(p, path, val);
    return p;
  }

  async function refreshVisionStatus() {
    const el = $("#vision-actual");
    if (!el) return;
    try {
      const r = await api("/api/vision/status");
      el.textContent = r.label || "未知";
      el.dataset.route = r.route || "";
    } catch (e) {
      el.textContent = "无法读取（" + e.message + "）";
    }
  }

  async function refreshAdvancedShizuku() {
    const sw = $("#adv-shizuku-switch");
    if (!sw) return;
    try {
      const r = await api("/api/advanced/shizuku");
      sw.checked = !!r.enabled;
      sw.dataset.code = r.code || "";
      $("#adv-shizuku-state").textContent = (r.label || "未知") + (r.usable ? " · 高级能力可用" : " · 高级能力未启用");
      const svc = r.serviceAvailable ? "Shizuku 服务可用" : "Shizuku 服务未连接";
      $("#adv-shizuku-detail").textContent = svc + " · 身份 " + (r.identityLabel || "未知")
        + " · " + (r.detail || "") + " · 当前可执行授权动作：" + (r.canRequestPermission ? "是" : "否");
    } catch (e) {
      $("#adv-shizuku-state").textContent = "读取失败（" + e.message + "）";
    }
  }

  function bindAdvancedShizuku() {
    const sw = $("#adv-shizuku-switch");
    if (!sw) return;
    sw.addEventListener("change", async () => {
      try {
        await api("/api/advanced/shizuku", { method: "POST", json: { enabled: sw.checked } });
        await refreshAdvancedShizuku();
        toast(sw.checked ? "已开启高级选项（未自动请求授权）" : "已关闭高级选项");
      } catch (e) {
        toast(e.message);
        refreshAdvancedShizuku();
      }
    });
    const btn = $("#btn-adv-shizuku-refresh");
    if (btn) btn.addEventListener("click", () => refreshAdvancedShizuku());
  }

  async function patchConfig(patchObj, quiet = false) {
    const res = await api("/api/config", { method: "PATCH", json: patchObj });
    state.cfg = res.config;
    syncConfigToDom();
    if (!quiet) toast("设置已保存");
  }

  function debouncePatch(path, val, ms = 180) {
    clearTimeout(state.patchTimers[path]);
    state.patchTimers[path] = setTimeout(() => {
      patchConfig(buildPatch(path, val), true).catch((e) => toast(e.message));
    }, ms);
  }

  // ─── 主题 & 导航 ───
  function initWebTheme() {
    const saved = localStorage.getItem("tangbao_web_theme") || "light";
    document.documentElement.setAttribute("data-theme", saved);
    $("#btn-theme-web").addEventListener("click", () => {
      const next = document.documentElement.getAttribute("data-theme") === "light" ? "dark" : "light";
      document.documentElement.setAttribute("data-theme", next);
      localStorage.setItem("tangbao_web_theme", next);
    });
  }

  function switchTab(tab) {
    state.tab = tab;
    $$("#nav .nav-item").forEach((b) => b.classList.toggle("active", b.dataset.tab === tab));
    $$(".tab-pane").forEach((p) => p.classList.toggle("hidden", p.dataset.pane !== tab));
    $("#page-title").textContent = TAB_TITLES[tab] || "Web 后台";
    if (tab === "alarms") {
      loadAlarms().catch(() => {});
      loadHolidays().catch(() => {});
    } else if (tab === "display") {
      loadAlbumPhotos().catch(() => {});
    } else if (tab === "wake") {
      loadTemplates().catch(() => {});
    } else if (tab === "ai") {
      refreshVisionStatus();
      if (typeof window.loadMemories === "function") window.loadMemories();
    } else if (tab === "system") {
      refreshAdvancedShizuku();
    }
    if (tab === "logs") {
      startLogPolling();
    } else {
      stopLogPolling();
    }
  }

  // ─── 鉴权 ───
  function showLogin(show) {
    $("#login-modal").classList.toggle("hidden", !show);
    if (show) {
      $("#login-err").textContent = "";
      setTimeout(() => $("#login-pin").focus(), 50);
    }
  }

  async function checkAuthAndBoot() {
    const auth = await api("/api/auth/status");
    $("#btn-logout").classList.toggle("hidden", !auth.authRequired);
    if (auth.authRequired && !auth.authenticated) {
      showLogin(true);
      return;
    }
    showLogin(false);
    await loadInitial();
    const hashTab = (location.hash || "").replace(/^#/, "");
    if (hashTab && Object.prototype.hasOwnProperty.call(TAB_TITLES, hashTab)) {
      switchTab(hashTab);
    }
    startPolling();
  }

  async function loadInitial() {
    const [cfgRes, stRes] = await Promise.all([
      api("/api/config"),
      api("/api/status?since=0")
    ]);
    state.cfg = cfgRes.config;
    syncConfigToDom();
    applyStatus(stRes);
    loadAlarms().catch(() => {});
    loadHolidays().catch(() => {});
    loadAlbumPhotos().catch(() => {});
  }

  function startPolling() {
    clearInterval(state.pollTimer);
    state.pollTimer = setInterval(async () => {
      if (document.hidden) return;
      try {
        const st = await api("/api/status?since=" + state.seq);
        $("#conn-banner").classList.add("hidden");
        applyStatus(st);
      } catch (e) {
        if (!String(e.message).includes("访问密码")) {
          $("#conn-banner").classList.remove("hidden");
        }
      }
    }, 2000);
  }

  // ─── 配置与 DOM 同步 ───
  function syncConfigToDom() {
    const cfg = state.cfg;
    if (!cfg) return;

    $$("[data-cfg]").forEach((el) => {
      const path = el.dataset.cfg;
      let val = getPath(cfg, path, "");
      if (path === "llm.reasoningEffort" && !String(val || "").trim()) {
        val = "none";
      } else if (path === "llm.provider" && !String(val || "").trim()) {
        val = "doubao_web";
      } else if (path === "llm.webSearchMode" && !String(val || "").trim()) {
        val = "auto";
      } else if (path === "llm.searchProvider" && !String(val || "").trim()) {
        val = "builtin";
      }
      if (el.type === "checkbox") {
        el.checked = !!val;
      } else if (document.activeElement !== el) {
        el.value = val == null ? "" : String(val);
      }
    });
    if (typeof window.ensureLlmEndpointPreset === "function") {
      window.ensureLlmEndpointPreset();
    }
    if (typeof updateAiModePanels === "function") {
      updateAiModePanels();
    }
    if (typeof refreshAllTriggers === "function") {
      refreshAllTriggers();
    }
    refreshVisionStatus();
    refreshAdvancedShizuku();

    $$("[data-seg]").forEach((seg) => {
      const path = seg.dataset.seg;
      let val = String(getPath(cfg, path, ""));
      // 旧配置没有档位：按灵敏度回显最接近的档位（只显示，不改配置）
      if (path === "wake.level" && !val) {
        const sens = parseFloat(getPath(cfg, "wake.sensitivity", 0.62));
        val = sens >= 0.735 ? "sensitive" : (sens <= 0.46 ? "conservative" : "standard");
      }
      // any 与 auto 等价（无 AEC 强回声时都会自动降级）
      if (path === "dialog.bargeIn" && val === "any") {
        val = "auto";
      }
      $$("button", seg).forEach((b) => b.classList.toggle("active", b.dataset.val === val));
    });

    $$("[data-manual-seg]").forEach((seg) => {
      const raw = String(getPath(cfg, seg.dataset.manualSeg, "lx_api"));
      const val = (raw === "lx_script" || !raw) ? "lx_api" : raw;
      $$("button", seg).forEach((b) => b.classList.toggle("active", b.dataset.val === val));
    });

    const words = getPath(cfg, "wake.words", []) || [];
    if (document.activeElement !== $("#wake-words-text")) {
      $("#wake-words-text").value = words.join(",");
    }
    $$(".wake-preset").forEach((cb) => {
      cb.checked = words.includes(cb.value);
    });

    updateSliderLabels();

    const web = cfg.web || {};
    $("#web-show-hint").checked = web.showHint !== false;
    if (document.activeElement !== $("#web-port-input")) {
      $("#web-port-input").value = web.port || 8080;
    }
    $("#btn-logout").classList.toggle("hidden", !web.hasPin);
    const albFolder = getPath(cfg, "album.folder", "");
    $("#album-folder-sub").textContent = albFolder || "未选择（仅相册模式需要）";
    if (document.activeElement !== $("#bg-html-input")) {
      $("#bg-html-input").value = getPath(cfg, "album.htmlSource", "builtin://starry_night");
    }
    if (document.activeElement !== $("#bg-video-input")) {
      $("#bg-video-input").value = getPath(cfg, "album.videoSource", "builtin://default_loop");
    }

    renderMusicSources();
    updateBookStatusHint();
  }

  function updateBookStatusHint() {
    const el = $("#book-status");
    if (!el || !state.cfg) return;
    const b = state.cfg.book || {};
    if (b.enabled && b.baseUrl && /^https?:\/\/[^/\s]+/.test(b.baseUrl)) {
      el.textContent = "已启用直连：" + b.baseUrl;
    } else if (b.baseUrl) {
      el.textContent = "已保存地址（尚未启用语音开关），可点「测试连接」";
    } else {
      el.textContent = "填好 ListenBook 地址即可让糖包音箱直接播放家庭绘本 MP3";
    }
  }

  function renderMusicSources() {
    const box = $("#music-source-list");
    if (!box || !state.cfg) return;
    const m = state.cfg.music || {};
    const list = Array.isArray(m.sources) ? m.sources : [];
    const activeId = m.activeSourceId || "";
    if (!list.length) {
      box.innerHTML = '<div class="stat-sub">暂无已导入音源。可在上方粘贴/选择 .js 或 .json，或在下方手动添加。</div>';
      return;
    }
    const modeLabel = (md) => md === "lx_script" ? "洛雪 JS 脚本" : md === "direct" ? "直链" : md === "lx_api" ? "聚合 API" : "自定义源";
    box.innerHTML = list.map((s) => {
      const isAct = s.id === activeId;
      const isJs = s.mode === "lx_script";
      const plats = Array.isArray(s.platforms) && s.platforms.length ? `（平台：${s.platforms.join("/")}）` : "";
      const addr = isJs ? (s.scriptFile || "") : (s.mode === "direct" ? (s.directUrl || "") : (s.base || s.directUrl || ""));
      const validUrl = isJs ? !!addr : /^https?:\/\/[^/\s]+/.test(addr);
      const urlText = isJs
        ? (addr ? `内置 JS 沙箱：${addr}${plats}` : "（脚本文件缺失）")
        : (addr ? (validUrl ? addr : addr + "（地址无效）") : "（未填写网址）");
      const badge = !s.enabled
        ? '<span class="pill" style="color:var(--orange);">已停用</span>'
        : (isAct ? '<span class="pill" style="color:var(--green);">当前首选</span>' : '<span class="pill">备用</span>');
      return `
        <div class="sub-card">
          <div style="flex:1; min-width:0;">
            <div class="row-title">${badge} ${esc(s.name || addr || "未命名音源")} <span style="font-size:12px; color:var(--text-dim);">· ${esc(modeLabel(s.mode))}</span></div>
            <div class="row-sub" style="word-break:break-all;">${esc(urlText)}</div>
          </div>
          <div class="btn-row">
            ${!isAct ? `<button class="btn btn-sm btn-primary ms-select" data-id="${esc(s.id)}">设为首选</button>` : ""}
            <button class="btn btn-sm ms-up" data-id="${esc(s.id)}">上移</button>
            <button class="btn btn-sm ms-test" data-id="${esc(s.id)}">测试</button>
            <button class="btn btn-sm ms-toggle" data-id="${esc(s.id)}">${s.enabled ? "停用" : "启用"}</button>
            <button class="btn btn-sm btn-danger ms-del" data-id="${esc(s.id)}">删除</button>
          </div>
        </div>`;
    }).join("");

    $$(".ms-select", box).forEach((b) => b.addEventListener("click", () =>
      api("/api/music/sources/select", { method: "POST", json: { id: b.dataset.id } })
        .then((r) => { state.cfg = r.config; syncConfigToDom(); toast("已切换首选音源"); })
        .catch((e) => toast(e.message))));
    $$(".ms-up", box).forEach((b) => b.addEventListener("click", () =>
      api("/api/music/sources/move", { method: "POST", json: { id: b.dataset.id, delta: -1 } })
        .then((r) => { state.cfg = r.config; syncConfigToDom(); })
        .catch((e) => toast(e.message))));
    $$(".ms-test", box).forEach((b) => b.addEventListener("click", () => {
      toast("正在测试音源…");
      api("/api/music/sources/test", { method: "POST", json: { id: b.dataset.id } })
        .then((r) => toast(r.reply || "音源测试可用"))
        .catch((e) => toast(e.message));
    }));
    $$(".ms-toggle", box).forEach((b) => b.addEventListener("click", () =>
      api("/api/music/sources/toggle", { method: "POST", json: { id: b.dataset.id } })
        .then((r) => { state.cfg = r.config; syncConfigToDom(); toast("已更新音源状态"); })
        .catch((e) => toast(e.message))));
    $$(".ms-del", box).forEach((b) => b.addEventListener("click", () => {
      uiConfirm("确定删除该音乐源？", () => {
        api("/api/music/sources?id=" + encodeURIComponent(b.dataset.id), { method: "DELETE" })
          .then((r) => { state.cfg = r.config; syncConfigToDom(); toast("已删除音源"); })
          .catch((e) => toast(e.message));
      }, { title: "删除音源", okText: "删除", danger: true });
    }));
  }

  function collectPrefixPatch(prefix) {
    const pane = $(`.tab-pane[data-pane="music"]`);
    const patch = {};
    $$(`[data-cfg^="${prefix}."]`, pane).forEach((el) => {
      if (el.type === "range") return;
      const p = el.dataset.cfg;
      let v = el.type === "checkbox" ? el.checked : el.value;
      if (el.type === "number") {
        v = parseInt(v || "0", 10);
        if (Number.isNaN(v)) v = 0;
      }
      setPath(patch, p, v);
    });
    return patch;
  }

  function updateSliderLabels() {
    const lvlRaw = String(getPath(state.cfg, "wake.level", "") || "");
    let lvl = lvlRaw;
    if (lvl !== "sensitive" && lvl !== "standard" && lvl !== "conservative") {
      const sens = parseFloat(getPath(state.cfg, "wake.sensitivity", 0.62));
      lvl = sens >= 0.735 ? "sensitive" : (sens <= 0.46 ? "conservative" : "standard");
    }
    const levelLabel = $("#wake-level-label");
    if (levelLabel) {
      levelLabel.textContent = lvl === "sensitive" ? "更灵敏 · 适合远场或说话轻声"
        : (lvl === "conservative" ? "更保守 · 减少电视/聊天误唤醒" : "标准 · 推荐");
    }
    const followEl = $('[data-cfg="dialog.followupMs"]');
    if (followEl && $("#dlg-follow-label")) {
      const follow = parseInt(followEl.value || "6000", 10);
      $("#dlg-follow-label").textContent = (follow / 1000).toFixed(1) + " 秒";
    }
    $("#ui-lines-label").textContent = $('[data-cfg="ui.captionLines"]').value + " 条";
    $("#ui-bright-label").textContent = Math.round(parseFloat($('[data-cfg="ui.brightness"]').value || "0.85") * 100) + "%";
    const cscale = parseFloat($('[data-cfg="ui.clockScale"]').value || "1");
    $("#ui-clock-scale-label").textContent = Math.round(cscale * 100) + "%";
    const coff = parseInt($('[data-cfg="ui.clockOffsetY"]').value || "0", 10);
    $("#ui-clock-offset-label").textContent = coff > 0 ? ("向下 " + coff + " dp")
      : (coff < 0 ? ("向上 " + Math.abs(coff) + " dp") : "居中 0 dp");
    const hideMs = parseInt($('[data-cfg="ui.autoHideMs"]').value || "5000", 10);
    $("#ui-autohide-label").textContent = hideMs <= 0 ? "不自动隐藏"
      : ("无操作 " + Math.round(hideMs / 1000) + " 秒后隐藏底部控制栏（保留状态与天气，点屏幕唤回）");
    $("#album-interval-label").textContent = $('[data-cfg="album.intervalSec"]').value + " 秒";
    $("#album-dim-label").textContent = Math.round(parseFloat($('[data-cfg="album.dim"]').value || "0.22") * 100) + "%";
  }

  function bindConfigControls() {
    $$("[data-cfg]").forEach((el) => {
      const path = el.dataset.cfg;
      if (el.type === "checkbox") {
        el.addEventListener("change", () => {
          // 保存失败（例如未授予相机权限）时把开关拨回配置里的真实值
          patchConfig(buildPatch(path, el.checked)).then(() => {
            if (path === "camera.allowPhoto" && el.checked) {
              toast("支持逆向豆包、逆向 DeepSeek 直接识图，也可在高级设置配置自定义视觉模型", 4500);
            }
          }).catch((e) => {
            toast(e.message);
            syncConfigToDom();
          });
        });
      } else if (el.type === "range") {
        el.addEventListener("input", () => {
          updateSliderLabels();
          debouncePatch(path, parseFloat(el.value));
        });
      } else if (el.tagName === "SELECT") {
        el.addEventListener("change", () => {
          const v = path === "ui.screenOffMin" ? parseInt(el.value, 10) : el.value;
          patchConfig(buildPatch(path, v)).catch((e) => toast(e.message));
        });
      } else if (path.startsWith("book.")) {
        el.addEventListener("change", () => {
          let v = el.value;
          if (path === "book.baseUrl") {
            v = String(v || "").trim().replace(/\/+$/, "");
            if (v && !/^https?:\/\/[^/\s]+/i.test(v)) {
              toast("绘本服务地址需以 http:// 或 https:// 开头");
              syncConfigToDom();
              return;
            }
          }
          patchConfig(buildPatch(path, v)).catch((e) => { toast(e.message); syncConfigToDom(); });
        });
      }
    });

    $$("[data-seg]").forEach((seg) => {
      const path = seg.dataset.seg;
      $$("button", seg).forEach((b) => {
        b.addEventListener("click", () => {
          patchConfig(buildPatch(path, b.dataset.val)).catch((e) => toast(e.message));
        });
      });
    });

    $$("[data-manual-seg]").forEach((seg) => {
      $$("button", seg).forEach((b) => {
        b.addEventListener("click", () => {
          $$("button", seg).forEach((btn) => btn.classList.toggle("active", btn === b));
        });
      });
    });
  }

  // ─── 实时状态渲染 ───
  const VOICE_LABELS = {
    sleep: "待机中", waked: "已唤醒", listening: "聆听中",
    thinking: "思考中", speaking: "播报中", followup: "等待追问"
  };

  function applyStatus(st) {
    state.status = st;
    if (st.seq) state.seq = Math.max(state.seq, st.seq);
    if (Array.isArray(st.events) && st.events.length) {
      state.events = state.events.concat(st.events).slice(-60);
    }

    const svc = st.service || {};
    const eng = st.engines || {};
    const mus = st.music || {};
    const vol = st.volume || {};
    const web = st.web || {};
    const dev = st.device || {};

    $("#side-model").textContent = dev.model || "Web 后台管理";
    $("#side-url").textContent = web.primaryUrl || "";

    // 顶栏状态胶囊：糖包音箱云端已下线，显示本地服务是否在运行
    const vs = svc.voiceState || "sleep";
    $("#pill-voice-text").textContent = VOICE_LABELS[vs] || vs;
    $("#pill-voice-dot").className = "dot " + (vs === "sleep" ? "ok" : "live");
    if ($("#pill-xz-text")) {
      $("#pill-xz-text").textContent = svc.running ? "直连 AI 运行中" : "直连 AI 待机";
      $("#pill-xz-dot").className = "dot " + (svc.running ? "ok" : "err");
    }

    // 总览页
    $("#ov-svc-switch").checked = !!(svc.enabled || svc.running);
    $("#ov-svc-state").textContent = svc.running ? "运行中" : (svc.enabled ? "已启用（启动中）" : "未开启");
    $("#ov-svc-sub").textContent = "录音权限：" + (svc.micPermission ? "已授予" : "未授予") + " · 相册权限：" + (svc.imagesPermission ? "已授予" : "未授予");
    if ($("#ov-runtime-sub")) {
      const rt = st.runtime || {};
      const upd = rt.updatedAtMs ? new Date(rt.updatedAtMs).toLocaleTimeString("zh-CN", { hour12: false }) : "--";
      const upMin = Math.floor((rt.uptimeMs || 0) / 60000);
      const aec = rt.aecPathActive ? "AEC 已启用" : (rt.aecEffectApi ? "AEC 接口可用" : "AEC 未启用");
      const mem = rt.pssKb ? (rt.pssKb / 1024).toFixed(0) + "MB（堆 " + ((rt.heapUsedKb || 0) / 1024).toFixed(0) + "MB）" : "未知";
      $("#ov-runtime-sub").textContent = "运行 " + upMin + " 分钟 · 内存 " + mem + " · 线程 " + (rt.threads || 0)
        + " · 音频源 " + (rt.audioSource || "未知")
        + " · " + (rt.micMuted ? "麦克风已静音" : (svc.micPermission === false ? "麦克风未授权" : (String(rt.audioSource || "").indexOf("未启动") >= 0 ? "麦克风未启动" : "麦克风开启")))
        + " · " + aec + " · " + (rt.playing ? "播报/播放中" : "空闲")
        + " · 监听 配置" + (rt.configListeners || 0) + "/核心" + (rt.coreListeners || 0)
        + " · 更新 " + upd
        + " · 唤醒候选 " + (eng.kwsCandidates || 0) + "（通过 " + (eng.kwsAccepted || 0)
        + " / 拒绝 " + (eng.kwsRejected || 0) + " / 丢帧 " + (eng.kwsDroppedFrames || 0)
        + (eng.lastWakeLatencyMs >= 0 ? " / 唤醒耗时 " + eng.lastWakeLatencyMs + "ms" : "")
        + " · 追问误触发 " + ((svc && svc.falseBargeCount) || 0) + "）"
        + (rt.lastError ? " · 最近错误：" + rt.lastError : "");
    }
    if ($("#ov-stage-sub")) {
      const sg = st.stage || {};
      const parts = [];
      if (sg.asr_ms != null) parts.push("识别 " + sg.asr_ms + "ms");
      if (sg.organize_ms != null) parts.push("纠错 " + sg.organize_ms + "ms");
      if (sg.llm_first_token_ms != null) parts.push("模型首字 " + sg.llm_first_token_ms + "ms");
      if (sg.llm_ms != null) parts.push("模型共 " + sg.llm_ms + "ms");
      if (sg.tool_ms != null) parts.push("工具 " + sg.tool_ms + "ms");
      const labels = { asr_ms: "识别", organize_ms: "纠错", llm_first_token_ms: "首字", llm_ms: "模型", tool_ms: "工具", tts_split_ms: "分句", tts_synth_ms: "合成", tts_play_ms: "播放" };
      for (const [key, label] of Object.entries(labels)) {
        const t = sg.timings && sg.timings[key];
        if (t && t.count > 0) parts.push(label + " P50/P95 " + t.p50 + "/" + t.p95 + "ms（" + t.count + " 次）");
      }
      if (sg.web_mode) parts.push("会话 " + sg.web_mode + " · " + (sg.prompt_bytes || 0) + " 字节");
      if (sg.rate_limit_remaining_ms) parts.push("限流剩余 " + Math.ceil(sg.rate_limit_remaining_ms / 1000) + "s");
      if (sg.login_invalid) parts.push("登录/凭据已失效，请更新 Cookie 或 Token");
      $("#ov-stage-sub").textContent = parts.length ? ("阶段：" + parts.join(" · ")) : "阶段：暂无数据";
    }

    if ($("#ov-xz-state")) {
      const provName = { doubao_web: "豆包网页版", deepseek_web: "DeepSeek 网页版", deepseek: "DeepSeek 官方" }[
        (state.cfg && getPath(state.cfg, "llm.provider", "doubao_web")) || "doubao_web"
      ] || "自定义大模型";
      $("#ov-xz-state").textContent = "直连 AI";
      $("#ov-xz-sub").textContent = provName + " · 端侧直连大模型";
    }

    $("#ov-vol-val").textContent = (vol.percent || 0) + "%" + (vol.muted ? "（静音）" : "");
    if (document.activeElement !== $("#ov-vol-slider")) {
      $("#ov-vol-slider").value = vol.percent || 0;
    }
    $("#ov-mute-btn").textContent = vol.muted ? "取消静音" : "静音";

    if (st.weather) {
      const w = st.weather;
      const summary = `${w.city || ""} ${Math.round(w.temp || 0)}° ${w.desc || ""}（${Math.round(w.low || 0)}° ~ ${Math.round(w.high || 0)}°）`;
      $("#ov-weather-sub").textContent = summary;
      $("#weather-card-main").textContent = `${w.city || ""} ${Math.round(w.temp || 0)}° ${w.desc || ""}`;
      $("#weather-card-sub").textContent = `最高 ${Math.round(w.high || 0)}° · 最低 ${Math.round(w.low || 0)}°`;
    }

    const tagPrefix = mus.isBook ? "[绘本] " : (mus.playlistName ? `[歌单《${mus.playlistName}》] ` : (mus.name ? "[音乐] " : ""));
    const idxText = mus.total > 1 && mus.index > 0 ? ` (${mus.index}/${mus.total})` : "";
    const modeSuffix = mus.playModeText ? ` · ${mus.playModeText}` : "";
    $("#ov-music-state").textContent = (mus.text || "未播放") + modeSuffix + idxText;
    if ($("#ov-m-mode")) {
      $("#ov-m-mode").textContent = mus.playModeText || "顺序播放";
    }
    $("#ov-music-title").textContent = mus.name
      ? (tagPrefix + mus.name + (mus.artist ? " - " + mus.artist : ""))
      : "暂无播放曲目";
    $("#ov-m-pause").textContent = mus.paused ? "继续" : "暂停";
    const durMs = Math.max(0, mus.durationMs || 0);
    const posMs = Math.max(0, mus.positionMs || 0);
    const seekEl = $("#ov-m-seek");
    if (seekEl) {
      seekEl.disabled = durMs <= 0;
      if (!state.seekingMusic) {
        seekEl.value = durMs > 0 ? Math.min(1000, Math.round((posMs * 1000) / durMs)) : 0;
        $("#ov-m-pos").textContent = fmtMediaMs(posMs);
      }
      $("#ov-m-dur").textContent = durMs > 0 ? fmtMediaMs(durMs) : "--:--";
    }

    // 糖包音箱 AI 官方云端已下线（相关 DOM 与操作已移除）

    // 引擎状态
    $("#wake-engine-sub").textContent = eng.kwsReady
      ? `本地 KWS 就绪：${eng.kwsWords || ""}（门限 ${Math.round((eng.kwsThreshold || 0.25) * 100)}%）`
      : `本地 KWS：${eng.kwsReason || "待常驻服务启动后加载"}`;
    const aecSub = $("#audio-aec-sub");
    if (aecSub) {
      aecSub.textContent = svc.aecPathActive
        ? `当前已启用 AEC：${svc.audioPath || "通话采集链路"}`
        : (svc.aecEffectApi
          ? "AEC 可用；对话时自动启用系统通话链路，待机放歌保持远场拾音"
          : "未暴露 AEC 效果接口；对话时仍会启用 HAL 通话链路，实际以采集路径日志为准");
    }
    $("#asr-model-sub").textContent = eng.asrReady
      ? "端侧识别引擎已就绪"
      : `${eng.asrInstalled ? "模型已安装" : "模型未安装"}（${Math.round((eng.asrBytes || 0) / 1048576)} MB）${eng.asrReason ? " · " + eng.asrReason : ""}`;

    // 字幕与错误
    const capBox = $("#ov-captions");
    const lines = [];
    (st.captions || []).forEach((c) => {
      lines.push(`<div class="cap-item"><span class="cap-role ${esc(c.role)}">${c.role === "user" ? "我" : "糖包音箱"}</span><span>${esc(c.text)}</span></div>`);
    });
    if (st.partialUser) lines.push(`<div class="cap-item"><span class="cap-role user">我…</span><span>${esc(st.partialUser)}</span></div>`);
    if (st.partialReply) lines.push(`<div class="cap-item"><span class="cap-role assistant">糖包音箱…</span><span>${esc(st.partialReply)}</span></div>`);
    capBox.innerHTML = lines.length ? lines.join("") : '<div class="stat-sub">暂无对话记录</div>';
    capBox.scrollTop = capBox.scrollHeight;

    const err = st.lastError || "";
    $("#ov-last-error").textContent = "最近错误：" + (err || "无");
    $("#ov-err-badge").textContent = err ? "有异常" : "";

    // 事件日志
    const evEl = $("#ov-events");
    if (state.events.length) {
      evEl.innerHTML = state.events.slice(-40).map((ev) => {
        const t = new Date(ev.ts || Date.now()).toLocaleTimeString();
        return `<div>[${esc(t)}] <b>${esc(ev.type)}</b> ${esc(JSON.stringify(ev.data || {}))}</div>`;
      }).join("");
      evEl.scrollTop = evEl.scrollHeight;
    }

    // 倒计时与设备信息
    renderTimers(st.timers || []);
    $("#web-urls-list").innerHTML = "当前可访问地址：<br>" + (web.urls || []).map(esc).join("<br>")
      + `<br>mDNS：${esc(web.mdns || "")}`;
    $("#sys-device-info").innerHTML = `应用版本：${esc(dev.appVersion || "")}<br>型号：${esc(dev.model || "")}（${esc(dev.device || "")}）<br>系统：${esc(dev.android || "")} · ABI：${esc(dev.abi || "")}`;

    const info = $("#sys-device-info");
    info.appendChild(document.createElement("br"));
    info.appendChild(document.createTextNode("音箱系统网页组件：" + (dev.webViewMajor ? "Chromium " + dev.webViewMajor : "版本未知")));
    if (dev.webViewTip) {
      info.appendChild(document.createElement("br"));
      info.appendChild(document.createTextNode(dev.webViewTip));
    }

    // 软件更新状态
    const upd = st.update || {};
    const curVer = upd.installedVersion || dev.appVersion || "";
    if ($("#upd-version")) {
      $("#upd-version").textContent = "当前版本 " + (curVer ? "v" + curVer : "—")
        + (upd.version && upd.updateAvailable ? " → 可更新 v" + upd.version : "");
      let updLine = upd.message || "尚未检查更新";
      if (upd.downloading && upd.progress > 0) updLine += "（" + upd.progress + "%）";
      if (upd.error) updLine += " · " + upd.error;
      $("#upd-status").textContent = updLine;
      const checkBtn = $("#btn-update-check");
      if (checkBtn) {
        checkBtn.disabled = !!(upd.checking || upd.downloading);
        checkBtn.textContent = upd.checking ? "检查中…" : (upd.downloading ? "下载中…" : "检查更新");
      }
      const instBtn = $("#btn-update-install");
      if (instBtn) {
        instBtn.disabled = !upd.downloaded;
        instBtn.textContent = upd.downloaded
          ? ("安装已下载版本" + (upd.version ? " v" + upd.version : ""))
          : "安装已下载版本";
      }
    }
  }

  // ─── 各页动作绑定 ───
  function bindActions() {
    $("#btn-login-submit").addEventListener("click", async () => {
      try {
        await api("/api/auth/login", { method: "POST", json: { pin: $("#login-pin").value } });
        $("#login-pin").value = "";
        showLogin(false);
        await loadInitial();
        startPolling();
      } catch (e) {
        $("#login-err").textContent = e.message;
      }
    });
    $("#login-pin").addEventListener("keydown", (e) => {
      if (e.key === "Enter") $("#btn-login-submit").click();
    });
    $("#btn-logout").addEventListener("click", async () => {
      await api("/api/auth/logout", { method: "POST" });
      showLogin(true);
    });

    $("#btn-top-listen").addEventListener("click", () =>
      api("/api/voice/action", { method: "POST", json: { action: "start_listen" } })
        .then(() => toast("已进入聆听状态")).catch((e) => toast(e.message)));
    $("#btn-top-stop").addEventListener("click", () =>
      api("/api/voice/action", { method: "POST", json: { action: "stop_speak" } })
        .then(() => toast("已停止播报")).catch((e) => toast(e.message)));

    $("#ov-svc-switch").addEventListener("change", (e) => {
      api("/api/service", { method: "POST", json: { on: e.target.checked } })
        .then(() => toast(e.target.checked ? "常驻聆听已开启" : "常驻聆听已停止"))
        .catch((err) => { e.target.checked = !e.target.checked; toast(err.message); });
    });

    $("#ov-vol-slider").addEventListener("input", (e) => {
      $("#ov-vol-val").textContent = e.target.value + "%";
    });
    $("#ov-vol-slider").addEventListener("change", (e) => {
      api("/api/volume", { method: "POST", json: { percent: parseInt(e.target.value, 10) } })
        .catch((err) => toast(err.message));
    });
    $("#ov-mute-btn").addEventListener("click", () => {
      const muted = !!(state.status && state.status.volume && state.status.volume.muted);
      api("/api/volume", { method: "POST", json: { mute: !muted } })
        .then(() => toast(!muted ? "已静音" : "已取消静音"))
        .catch((e) => toast(e.message));
    });

    const sendCmd = () => {
      const text = $("#ov-cmd-input").value.trim();
      if (!text) return toast("先输入指令文本");
      api("/api/voice/simulate", { method: "POST", json: { text } })
        .then((r) => toast(r.local ? "已执行本地技能" : "已转交对话处理"))
        .catch((e) => toast(e.message));
    };
    $("#ov-cmd-send").addEventListener("click", sendCmd);
    $("#ov-cmd-input").addEventListener("keydown", (e) => { if (e.key === "Enter") sendCmd(); });
    $$(".quick-cmd").forEach((b) => b.addEventListener("click", () => {
      $("#ov-cmd-input").value = b.dataset.text;
      sendCmd();
    }));

    $("#ov-clear-err").addEventListener("click", () =>
      api("/api/error/clear", { method: "POST" }).then(() => toast("已清除错误记录")));

    if ($("#ov-m-mode")) {
      $("#ov-m-mode").addEventListener("click", () =>
        api("/api/music/control", { method: "POST", json: { action: "cycleMode" } })
          .then((r) => toast("播放模式：" + (r.playModeText || "")))
          .catch((e) => toast(e.message)));
    }
    $("#ov-m-prev").addEventListener("click", () =>
      api("/api/music/control", { method: "POST", json: { action: "prev" } }));
    $("#ov-m-back15").addEventListener("click", () =>
      api("/api/music/control", { method: "POST", json: { action: "seekBy", deltaMs: -15000 } }));
    $("#ov-m-pause").addEventListener("click", () => {
      const paused = !!(state.status && state.status.music && state.status.music.paused);
      api("/api/music/control", { method: "POST", json: { action: paused ? "resume" : "pause" } });
    });
    $("#ov-m-fwd15").addEventListener("click", () =>
      api("/api/music/control", { method: "POST", json: { action: "seekBy", deltaMs: 15000 } }));
    $("#ov-m-next").addEventListener("click", () =>
      api("/api/music/control", { method: "POST", json: { action: "next" } }));
    $("#ov-m-stop").addEventListener("click", () =>
      api("/api/music/control", { method: "POST", json: { action: "stop" } }));
    const seekEl = $("#ov-m-seek");
    if (seekEl) {
      seekEl.addEventListener("input", () => {
        state.seekingMusic = true;
        const dur = (state.status && state.status.music && state.status.music.durationMs) || 0;
        const preview = Math.round((dur * parseInt(seekEl.value || "0", 10)) / 1000);
        $("#ov-m-pos").textContent = fmtMediaMs(preview);
      });
      seekEl.addEventListener("change", () => {
        const dur = (state.status && state.status.music && state.status.music.durationMs) || 0;
        const targetMs = Math.round((dur * parseInt(seekEl.value || "0", 10)) / 1000);
        state.seekingMusic = false;
        api("/api/music/control", { method: "POST", json: { action: "seek", positionMs: targetMs } });
      });
    }

    // 直连模式：LLM 预设（默认逆向豆包，第二选项逆向 DeepSeek）与模型拉取、豆包 TTS 扫码/Cookie
    const LLM_PRESETS = {
      doubao_web: { endpoint: "", model: "doubao-fast" },
      deepseek_web: { endpoint: "", model: "deepseek-web" },
      deepseek: { endpoint: "https://api.deepseek.com/v1", model: "deepseek-chat" },
      qwen: { endpoint: "https://dashscope.aliyuncs.com/compatible-mode/v1", model: "qwen-plus" },
      siliconflow: { endpoint: "https://api.siliconflow.cn/v1", model: "Qwen/Qwen2.5-7B-Instruct" },
      ark: { endpoint: "https://ark.cn-beijing.volces.com/api/v3", model: "" },
      tokenrhythm: { endpoint: "https://tokenrhythm.studio/v1", model: "gpt-4o-mini" },
      openai: { endpoint: "https://api.openai.com/v1", model: "gpt-4o-mini" },
      custom: { endpoint: "", model: "" }
    };
    function ensureLlmEndpointPreset() {
      const presetSel = $("#llm-provider-preset");
      const epEl = $('[data-cfg="llm.endpoint"]');
      const mEl = $('[data-cfg="llm.model"]');
      const prov = (presetSel && presetSel.value) || getPath(state.cfg, "llm.provider", "doubao_web") || "doubao_web";
      const p = LLM_PRESETS[prov];
      if (!p) return;
      if (epEl && !epEl.value.trim() && p.endpoint) {
        epEl.value = p.endpoint;
      }
      if (prov.endsWith("_web") && epEl) {
        epEl.value = "";
      }
      if (mEl && !mEl.value.trim() && p.model) {
        mEl.value = p.model;
      }
    }
    window.ensureLlmEndpointPreset = ensureLlmEndpointPreset;

    function updateAiModePanels() {
      const pDm = $("#panel-mode-direct");
      if (pDm) pDm.classList.remove("hidden");

      const asrSel = $("#direct-asr-provider");
      const isDoubaoAsr = !asrSel || asrSel.value !== "openai";
      if ($("#direct-asr-doubao-box")) $("#direct-asr-doubao-box").classList.toggle("hidden", !isDoubaoAsr);
      if ($("#direct-asr-custom-box")) $("#direct-asr-custom-box").classList.toggle("hidden", isDoubaoAsr);

      const ttsSel = $("#direct-tts-engine");
      const ttsEng = ttsSel ? ttsSel.value : "doubao";
      if ($("#direct-tts-doubao-box")) $("#direct-tts-doubao-box").classList.toggle("hidden", ttsEng !== "doubao");
      if ($("#direct-tts-cloud-box")) $("#direct-tts-cloud-box").classList.toggle("hidden", ttsEng !== "cloud");
      if ($("#direct-tts-system-box")) $("#direct-tts-system-box").classList.toggle("hidden", ttsEng !== "system");

      const searchSel = $("#direct-search-provider");
      const searchProv = searchSel ? searchSel.value : "builtin";
      if ($("#direct-search-custom-box")) {
        $("#direct-search-custom-box").classList.toggle("hidden", searchProv === "builtin");
      }
    }
    window.updateAiModePanels = updateAiModePanels;
    if ($("#direct-asr-provider")) $("#direct-asr-provider").addEventListener("change", updateAiModePanels);
    if ($("#direct-tts-engine")) $("#direct-tts-engine").addEventListener("change", updateAiModePanels);
    if ($("#direct-search-provider")) $("#direct-search-provider").addEventListener("change", updateAiModePanels);

    const presetSel = $("#llm-provider-preset");
    if (presetSel) {
      presetSel.addEventListener("change", () => {
        const p = LLM_PRESETS[presetSel.value];
        if (!p) return;
        const epEl = $('[data-cfg="llm.endpoint"]');
        const mEl = $('[data-cfg="llm.model"]');
        if (presetSel.value.endsWith("_web")) {
          if (epEl) epEl.value = "";
        } else if (p.endpoint && epEl) {
          epEl.value = p.endpoint;
        }
        if (p.model && mEl) mEl.value = p.model;
        if (presetSel.value === "custom" && $("#direct-adv-details")) {
          $("#direct-adv-details").open = true;
        }
      });
    }
    if ($("#btn-save-ai")) {
      $("#btn-save-ai").addEventListener("click", () => saveSectionFields("ai"));
    }

    // 长期记忆列表加载、删除、清空
    async function loadMemories() {
      const listEl = $("#direct-memory-list");
      const sumEl = $("#direct-memory-summary");
      if (!listEl) return;
      try {
        const r = await api("/api/memory/list");
        const items = Array.isArray(r.items) ? r.items : [];
        if (sumEl) sumEl.textContent = "音箱记住的内容（共 " + items.length + " 条）";
        if (!items.length) {
          listEl.innerHTML = '<div class="stat-sub">暂无记忆。对话时可以说「记住我喜欢喝美式」让音箱记住。</div>';
          return;
        }
        listEl.innerHTML = items.map((it) => `
          <div class="sub-card" style="padding:8px 10px;">
            <div style="flex:1; min-width:0; font-size:13px; word-break:break-word;">${esc(it.content || it.text || "")}</div>
            <button class="btn btn-sm btn-danger mem-del" data-id="${esc(it.id || "")}">删除</button>
          </div>`).join("");
        $$(".mem-del", listEl).forEach((b) => b.addEventListener("click", () => {
          api("/api/memory/delete", { method: "POST", json: { id: b.dataset.id } })
            .then(() => { toast("已删除记忆"); loadMemories(); })
            .catch((e) => toast(e.message));
        }));
      } catch (e) {
        if (sumEl) sumEl.textContent = "音箱记住的内容";
        listEl.innerHTML = '<div class="stat-sub">读取记忆失败：' + esc(e.message) + '</div>';
      }
    }
    window.loadMemories = loadMemories;
    if ($("#btn-mem-refresh")) $("#btn-mem-refresh").addEventListener("click", loadMemories);
    if ($("#btn-mem-clear")) {
      $("#btn-mem-clear").addEventListener("click", () => {
        uiConfirm("确定清空音箱记住的全部内容？此操作不可恢复。", () => {
          api("/api/memory/clear", { method: "POST" })
            .then(() => { toast("已清空全部记忆"); loadMemories(); })
            .catch((e) => toast(e.message));
        }, { title: "清空长期记忆", okText: "清空", danger: true });
      });
    }
    loadMemories();

    if ($("#btn-fetch-llm-models")) {
      $("#btn-fetch-llm-models").addEventListener("click", async () => {
        ensureLlmEndpointPreset();
        const ep = ($('[data-cfg="llm.endpoint"]') || {}).value || "";
        const key = ($('[data-cfg="llm.apiKey"]') || {}).value || "";
        if (!ep.trim()) return toast("请先在高级设置填写 LLM 接口地址");
        toast("正在拉取模型列表…");
        try {
          const r = await api("/api/direct/llm-models", { method: "POST", json: { endpoint: ep.trim(), apiKey: key.trim() } });
          const models = r.models || [];
          const sel = $("#llm-models-select");
          if (!models.length) return toast("模型列表为空");
          sel.innerHTML = '<option value="">-- 选择拉取到的模型（共 ' + models.length + ' 个）--</option>'
            + models.map((m) => '<option value="' + esc(m) + '">' + esc(m) + '</option>').join("");
          sel.classList.remove("hidden");
          toast("已拉取 " + models.length + " 个模型");
        } catch (e) {
          toast(e.message);
        }
      });
    }
    if ($("#llm-models-select")) {
      $("#llm-models-select").addEventListener("change", (ev) => {
        const val = ev.target.value;
        if (val && $('[data-cfg="llm.model"]')) {
          $('[data-cfg="llm.model"]').value = val;
        }
      });
    }
    if ($("#btn-test-asr")) {
      $("#btn-test-asr").addEventListener("click", async () => {
        await saveSectionFields("ai");
        toast("正在测试 ASR 连通性…");
        api("/api/direct/test-asr", { method: "POST", json: {} })
          .then((r) => toast(r.reply || "ASR 连通正常"))
          .catch((e) => toast(e.message));
      });
    }
    $("#btn-test-llm").addEventListener("click", async () => {
      ensureLlmEndpointPreset();
      await saveSectionFields("ai");
      toast("正在测试 LLM…");
      api("/api/direct/test-llm", { method: "POST" })
        .then((r) => toast("LLM 回复：" + (r.reply || "ok")))
        .catch((e) => toast(e.message));
    });
    $("#btn-test-tts").addEventListener("click", async () => {
      await saveSectionFields("ai");
      api("/api/direct/test-tts", { method: "POST", json: { text: "你好，我是糖包音箱，语音合成正常。" } })
        .then(() => toast("已发起测试播报"))
        .catch((e) => toast(e.message));
    });

    // 豆包 TTS 状态、音色、扫码登录、Cookie 管理
    let dbQrTimer = null;
    let dbQrToken = "";
    const stopDbQrPoll = () => {
      if (dbQrTimer) { clearInterval(dbQrTimer); dbQrTimer = null; }
      dbQrToken = "";
    };
    const refreshDbTtsStatus = () => api("/api/doubao/tts/status")
      .then((r) => {
        const el = $("#db-tts-status");
        if (!el) return;
        el.textContent = r.loggedIn
          ? ("状态：已登录 · " + (r.accountHint || "凭据有效"))
          : "状态：未登录（请扫码或粘贴 Cookie）";
      }).catch(() => {});
    const loadDbVoices = () => api("/api/doubao/tts/voices")
      .then((r) => {
        const sel = $("#doubao-voice-select");
        if (!sel) return;
        const cur = (state.cfg && state.cfg.tts && state.cfg.tts.doubaoVoice) || r.defaultVoice || "";
        const vs = r.voices || [];
        sel.innerHTML = vs.map((v) => '<option value="' + esc(v.styleId) + '">' + esc(v.name) + '（' + esc(v.gender) + '）</option>').join("");
        if (cur) sel.value = cur;
      }).catch(() => {});
    refreshDbTtsStatus();
    loadDbVoices();
    if ($("#btn-db-status-refresh")) $("#btn-db-status-refresh").addEventListener("click", refreshDbTtsStatus);
    if ($("#btn-db-logout")) {
      $("#btn-db-logout").addEventListener("click", () => {
        stopDbQrPoll();
        api("/api/doubao/tts/logout", { method: "POST" })
          .then(() => { toast("已退出豆包 TTS 登录"); refreshDbTtsStatus(); })
          .catch((e) => toast(e.message));
      });
    }
    (function initDbCaptureHelp() {
      const cmdEl = $("#db-capture-cmd");
      const cmd = "powershell -ExecutionPolicy Bypass -File .\\capture-doubao-cookie.ps1 -Device " + location.origin;
      if (cmdEl) cmdEl.textContent = cmd;
      const copyBtn = $("#btn-db-capture-copy");
      if (copyBtn) {
        copyBtn.addEventListener("click", () => {
          const done = () => toast("命令已复制，到下载目录执行即可");
          if (navigator.clipboard && navigator.clipboard.writeText) {
            navigator.clipboard.writeText(cmd).then(done).catch(() => fallbackCopy(cmd, done));
          } else {
            fallbackCopy(cmd, done);
          }
        });
      }
      function fallbackCopy(text, done) {
        const ta = document.createElement("textarea");
        ta.value = text;
        ta.style.position = "fixed";
        ta.style.opacity = "0";
        document.body.appendChild(ta);
        ta.select();
        try { document.execCommand("copy"); done(); } catch (_) { toast("请手动选中命令复制"); }
        document.body.removeChild(ta);
      }
    })();
    if ($("#btn-db-cookie-save")) {
      $("#btn-db-cookie-save").addEventListener("click", () => {
        const raw = ($("#db-cookie-input") || {}).value || "";
        if (!raw.trim()) return toast("请粘贴豆包 Cookie 或浏览器 Copy as cURL 文本");
        api("/api/doubao/tts/cookie", { method: "POST", json: { cookie: raw.trim() } })
          .then((r) => {
            $("#db-cookie-input").value = "";
            toast("Cookie 已保存：" + (r.accountHint || ""));
            refreshDbTtsStatus();
          }).catch((e) => toast(e.message));
      });
    }
    if ($("#btn-db-qr-start")) {
      $("#btn-db-qr-start").addEventListener("click", async () => {
        stopDbQrPoll();
        const box = $("#db-qr-box");
        const img = $("#db-qr-img");
        const msg = $("#db-qr-msg");
        if (box) box.classList.remove("hidden");
        if (msg) msg.textContent = "正在获取豆包登录二维码…";
        try {
          const r = await api("/api/doubao/tts/qr/start", { method: "POST" });
          dbQrToken = r.token || "";
          if (img && r.qrImage) img.src = r.qrImage;
          if (msg) msg.textContent = "请使用手机豆包或抖音 App 扫码登录";
          dbQrTimer = setInterval(async () => {
            if (!dbQrToken) return stopDbQrPoll();
            try {
              const p = await api("/api/doubao/tts/qr/poll?token=" + encodeURIComponent(dbQrToken));
              if (p.status === "confirmed") {
                stopDbQrPoll();
                if (msg) msg.textContent = p.message || "登录成功！";
                toast("豆包 TTS 登录成功");
                refreshDbTtsStatus();
              } else if (p.status === "scanned") {
                if (msg) msg.textContent = p.message || "已扫码，请在手机确认登录";
              } else if (p.status === "refreshed") {
                if (p.token) dbQrToken = p.token;
                if (img && p.qrImage) img.src = p.qrImage;
                if (msg) msg.textContent = "二维码已自动刷新，请重新扫码";
              } else if (p.status === "expired" || p.status === "failed") {
                stopDbQrPoll();
                if (msg) msg.textContent = p.message || "二维码已失效，请重新获取或手动粘贴 Cookie";
              }
            } catch (err) {
              if (msg) msg.textContent = "轮询异常：" + err.message;
            }
          }, 2000);
        } catch (e) {
          if (msg) msg.textContent = "获取二维码失败：" + e.message;
          toast(e.message);
        }
      });
    }

    // 唤醒词与音频
    $$(".wake-preset").forEach((cb) => cb.addEventListener("change", () => {
      const cur = $("#wake-words-text").value.split(/[,，\n;；]/).map((s) => s.trim()).filter(Boolean);
      const custom = cur.filter((w) => !["糖包糖包", "你好糖包", "糖包你好"].includes(w));
      const presets = $$(".wake-preset").filter((x) => x.checked).map((x) => x.value);
      $("#wake-words-text").value = presets.concat(custom).join(",");
    }));
    $("#btn-wake-validate").addEventListener("click", () => {
      api("/api/wake/validate", { method: "POST", json: { words: $("#wake-words-text").value } })
        .then((r) => {
          const w = (r.warnings || []).join("；");
          $("#wake-validate-msg").textContent = "生效唤醒词：" + (r.labels || []).join("、") + (w ? " · 提示：" + w : "");
        }).catch((e) => toast(e.message));
    });
    $("#btn-wake-save").addEventListener("click", () => {
      const arr = $("#wake-words-text").value.split(/[,，\n;；]/).map((s) => s.trim()).filter(Boolean);
      if (!arr.length) return toast("至少保留一个唤醒词");
      patchConfig({ wake: { words: arr } })
        .then(() => toast("唤醒词已热重载"))
        .catch((e) => toast(e.message));
    });

    $("#btn-meter-toggle").addEventListener("click", () => {
      if (state.meterTimer) {
        clearInterval(state.meterTimer);
        state.meterTimer = null;
        $("#btn-meter-toggle").textContent = "开启电平监测";
        return;
      }
      $("#btn-meter-toggle").textContent = "停止电平监测";
      state.meterTimer = setInterval(async () => {
        try {
          const d = await api("/api/diag");
          const db = Math.max(-60, Math.min(0, d.vad_db != null ? d.vad_db : (d.micDb || -60)));
          $("#mic-db-label").textContent = db.toFixed(1) + " dBFS";
          $("#mic-meter-fill").style.width = (((db + 60) / 60) * 100).toFixed(1) + "%";
        } catch (_) {}
      }, 500);
    });

    $("#btn-asr-install").addEventListener("click", () =>
      api("/api/asr-model/install", { method: "POST" }).then((r) => toast(r.msg || "已触发")).catch((e) => toast(e.message)));
    $("#btn-asr-delete").addEventListener("click", () => {
      uiConfirm("确定删除本地 43MB 离线识别模型？", () => {
        api("/api/asr-model/delete", { method: "POST" }).then((r) => toast(r.msg)).catch((e) => toast(e.message));
      }, { title: "删除端侧模型", okText: "删除", danger: true });
    });

    // 家庭绘本馆（ListenBook）
    $("#btn-book-save").addEventListener("click", () =>
      patchConfig(collectPrefixPatch("book")).then(() => toast("绘本配置已保存")).catch((e) => toast(e.message)));
    $("#btn-book-test").addEventListener("click", async () => {
      const p = collectPrefixPatch("book");
      await patchConfig(p);
      $("#book-status").textContent = "正在测试连接…";
      api("/api/book/test", { method: "POST", json: { baseUrl: (p.book || {}).baseUrl || "", token: (p.book || {}).token || "" } })
        .then((r) => { $("#book-status").textContent = r.reply || "连接成功"; toast(r.reply || "连接成功"); })
        .catch((e) => { $("#book-status").textContent = "连接失败：" + e.message; toast(e.message); });
    });
    $("#btn-book-refresh").addEventListener("click", async () => {
      try {
        await patchConfig(collectPrefixPatch("book"), true);
        const res = await api("/api/book/list?limit=30");
        const books = res.books || [];
        const box = $("#book-list");
        if (!books.length) {
          box.innerHTML = '<div class="stat-sub">书库暂无绘本或未找到匹配专辑</div>';
          return;
        }
        box.innerHTML = books.map((b) => `
          <div class="sub-card">
            <div style="flex:1; min-width:0;"><div class="row-title">${esc(b.title)}</div><div class="row-sub">共 ${b.chapterCount || 0} 集${b.description ? " · " + esc(b.description) : ""}</div></div>
            <button class="btn btn-sm btn-primary play-book-btn" data-id="${b.id}" data-title="${esc(b.title)}">播放</button>
          </div>`).join("");
        $$(".play-book-btn", box).forEach((btn) => btn.addEventListener("click", () => {
          api("/api/book/play", { method: "POST", json: { albumId: parseInt(btn.dataset.id, 10), resume: true } })
            .then((r) => toast(r.reply || "开始播放绘本"))
            .catch((e) => toast(e.message));
        }));
      } catch (e) {
        toast(e.message);
      }
    });
    async function saveBookBeforePlay() {
      const p = collectPrefixPatch("book");
      if (p.book && p.book.baseUrl) p.book.enabled = true;
      await patchConfig(p, true);
    }
    $("#btn-book-random").addEventListener("click", async () => {
      try {
        await saveBookBeforePlay();
        const r = await api("/api/book/play", { method: "POST", json: { random: true } });
        toast(r.reply || "已随机开始播放");
      } catch (e) { toast(e.message); }
    });
    $("#btn-book-play").addEventListener("click", async () => {
      const query = $("#book-play-kw").value.trim();
      try {
        await saveBookBeforePlay();
        const r = await api("/api/book/play", { method: "POST", json: { query, random: !query } });
        toast(r.reply || "开始播放绘本");
      } catch (e) { toast(e.message); }
    });

    // 音乐
    $("#btn-music-import").addEventListener("click", () => {
      const raw = $("#music-import-json").value;
      if (new Blob([raw]).size > 4 * 1024 * 1024) return toast("音源内容超过 4MB 上限");
      const content = raw.trim();
      if (!content) return toast("先粘贴洛雪音源 .js / JSON 内容");
      api("/api/music/import", { method: "POST", json: { content } })
        .then((r) => {
          state.cfg = r.config;
          syncConfigToDom();
          toast(r.count > 1 ? `已导入 ${r.count} 个音源` : "音源导入成功");
        }).catch((e) => toast(e.message));
    });
    $("#music-import-file").addEventListener("change", async (e) => {
      const f = e.target.files[0];
      if (!f) return;
      e.target.value = "";
      if (f.size > 4 * 1024 * 1024) return toast("文件超过 4MB 上限");
      try {
        $("#music-import-json").value = await f.text();
        $("#btn-music-import").click();
      } catch (err) {
        toast("读取音源文件失败");
      }
    });
    async function saveManualMusicSource(asNew) {
      const mp = (collectPrefixPatch("music").music) || {};
      const curMusic = (state.cfg && state.cfg.music) || {};
      const activeIdRaw = curMusic.activeSourceId || "";
      const activeEntry = Array.isArray(curMusic.sources)
        ? curMusic.sources.find((x) => x.id === activeIdRaw)
        : null;
      const activeIsScript = curMusic.mode === "lx_script" || (activeEntry && activeEntry.mode === "lx_script");
      const activeId = (asNew || activeIsScript) ? "" : activeIdRaw;
      const segBtn = $('[data-manual-seg="music.mode"] button.active');
      const manualMode = (segBtn && segBtn.dataset.val) || (activeIsScript ? "lx_api" : getPath(state.cfg, "music.mode", "lx_api"));
      await patchConfig({ music: { timeoutMs: mp.timeoutMs || 15000, limit: mp.limit || 8 } });
      const res = await api("/api/music/sources", {
        method: "POST",
        json: {
          source: {
            id: activeId,
            name: (activeIsScript && mp.sourceName === curMusic.sourceName) ? "" : (mp.sourceName || ""),
            mode: manualMode,
            source: getPath(state.cfg, "music.source", "all"),
            quality: getPath(state.cfg, "music.quality", "320k"),
            base: mp.base || "",
            apiKey: mp.apiKey || "",
            searchPath: mp.searchPath || "",
            urlPath: mp.urlPath || "",
            directUrl: mp.directUrl || "",
            enabled: true
          }
        }
      });
      state.cfg = res.config;
      syncConfigToDom();
      toast(activeIsScript ? "当前为 JS 脚本源，已保留原脚本并新增一条手动源" : (asNew ? "已添加到音源列表并设为首选" : "已保存当前音源"));
    }
    const PLAT_LABELS = { tx: "QQ", wy: "网易云", kw: "酷我", kg: "酷狗", mg: "咪咕" };
    $("#btn-save-music").addEventListener("click", () => saveManualMusicSource(false).catch((e) => toast(e.message)));
    $("#btn-add-music-source").addEventListener("click", () => saveManualMusicSource(true).catch((e) => toast(e.message)));
    $("#btn-music-search").addEventListener("click", async () => {
      const keyword = $("#music-search-kw").value.trim();
      const source = ($("#music-search-source") && $("#music-search-source").value) || "";
      if (!keyword) return toast("请输入搜索关键词");
      toast("正在搜歌…");
      try {
        const res = await api("/api/music/search", { method: "POST", json: { keyword, source } });
        const tracks = res.tracks || [];
        const box = $("#music-results");
        if (!tracks.length) {
          box.innerHTML = '<div class="stat-sub">没有搜到匹配歌曲</div>';
          return;
        }
        box.innerHTML = tracks.map((t, idx) => {
          const pl = PLAT_LABELS[(t.source || "").toLowerCase()] || (t.source || "");
          const dur = t.interval ? ` · ${esc(t.interval)}` : "";
          return `
          <div class="sub-card">
            <div><div class="row-title">${esc(t.name)}</div><div class="row-sub">[${esc(pl)}] ${esc(t.artist || "未知歌手")}${dur}</div></div>
            <div class="btn-row">
              <button class="btn btn-sm loop-track-btn" data-idx="${idx}">单曲循环</button>
              <button class="btn btn-sm btn-primary play-track-btn" data-idx="${idx}">播放</button>
            </div>
          </div>`;
        }).join("");
        $$(".play-track-btn", box).forEach((btn) => btn.addEventListener("click", () => {
          api("/api/music/play", { method: "POST", json: { track: tracks[parseInt(btn.dataset.idx, 10)] } })
            .then(() => toast("已开始播放"))
            .catch((e) => toast(e.message));
        }));
        $$(".loop-track-btn", box).forEach((btn) => btn.addEventListener("click", () => {
          api("/api/music/play", { method: "POST", json: { track: tracks[parseInt(btn.dataset.idx, 10)], playMode: "single" } })
            .then(() => toast("已开始单曲循环"))
            .catch((e) => toast(e.message));
        }));
      } catch (e) {
        toast(e.message);
      }
    });
    $("#btn-music-play-kw").addEventListener("click", () => {
      const query = $("#music-search-kw").value.trim();
      const source = ($("#music-search-source") && $("#music-search-source").value) || "";
      api("/api/music/play", { method: "POST", json: { query, source } })
        .then(() => toast("已开始播放")).catch((e) => toast(e.message));
    });
    if ($("#btn-playlist-search")) {
      $("#btn-playlist-search").addEventListener("click", async () => {
        const keyword = $("#playlist-search-kw").value.trim();
        const source = ($("#music-search-source") && $("#music-search-source").value) || "";
        if (!keyword) return toast("请输入歌单关键词，如：睡前");
        toast("正在模糊搜索歌单…");
        try {
          const res = await api("/api/music/playlists/search", { method: "POST", json: { keyword, source, limit: 5 } });
          const playlists = res.playlists || [];
          const box = $("#playlist-results");
          if (!playlists.length) {
            box.innerHTML = '<div class="stat-sub">没有找到匹配的歌单</div>';
            return;
          }
          box.innerHTML = playlists.map((p, idx) => {
            const pl = PLAT_LABELS[(p.source || "").toLowerCase()] || (p.source || "");
            const meta = `[${esc(pl)}] ${p.trackCount || 0}首` + (p.author ? ` · ${esc(p.author)}` : "");
            return `
            <div class="sub-card">
              <div><div class="row-title">${idx + 1}. ${esc(p.name)}</div><div class="row-sub">${meta}</div></div>
              <div class="btn-row">
                <button class="btn btn-sm play-pl-btn" data-idx="${idx}" data-mode="shuffle">随机播放</button>
                <button class="btn btn-sm btn-primary play-pl-btn" data-idx="${idx}" data-mode="order">顺序播放</button>
              </div>
            </div>`;
          }).join("");
          $$(".play-pl-btn", box).forEach((btn) => btn.addEventListener("click", () => {
            const p = playlists[parseInt(btn.dataset.idx, 10)];
            const mode = btn.dataset.mode || "order";
            toast("正在加载歌单曲目…");
            api("/api/music/playlists/play", {
              method: "POST",
              json: { id: p.id, source: p.source, name: p.name, playMode: mode }
            }).then(() => toast((mode === "shuffle" ? "随机播放歌单：" : "顺序播放歌单：") + p.name))
              .catch((e) => toast(e.message));
          }));
        } catch (e) {
          toast(e.message);
        }
      });
    }

    // 天气
    $("#btn-weather-save").addEventListener("click", async () => {
      await saveSectionFields("weather");
      toast("正在获取天气…");
      api("/api/weather/refresh", { method: "POST" })
        .then(() => toast("天气已刷新")).catch((e) => toast(e.message));
    });
    $("#btn-weather-locate").addEventListener("click", async () => {
      toast("正在查询音箱的网络出口位置…");
      try {
        const { locate } = await api("/api/weather/locate", { method: "POST", json: { preview: true } });
        const { city, lat, lon } = locate;
        uiConfirm("网络出口位于「" + city + "」，可能与实际位置不同。是否替换已保存的位置？", async () => {
          try {
            const r = await api("/api/weather/locate", { method: "POST", json: { city, lat, lon } });
            state.cfg = r.config;
            syncConfigToDom();
            toast("已更新天气位置：" + city);
          } catch (e) { toast(e.message); }
        }, { title: "确认 IP 定位", okText: "使用此位置", cancelText: "保留原位置" });
      } catch (e) { toast(e.message); }
    });

    // 闹钟 & 倒计时
    $("#btn-alarm-add").addEventListener("click", () => openAlarmModal(null));
    $("#btn-alarm-close").addEventListener("click", () => $("#alarm-modal").classList.add("hidden"));
    $("#btn-holiday-refresh").addEventListener("click", () => {
      toast("正在更新节假日日历…");
      api("/api/holidays/refresh", { method: "POST" }).then((st) => {
        renderHolidayStatus(st);
        toast("节假日数据已更新");
      }).catch((e) => toast(e.message));
    });
    $("#btn-timer-create").addEventListener("click", () => {
      const mins = parseInt($("#timer-mins").value || "10", 10);
      const label = $("#timer-label").value.trim();
      api("/api/timers", { method: "POST", json: { minutes: mins, label } })
        .then((r) => { renderTimers(r.timers || []); toast("已设置倒计时"); })
        .catch((e) => toast(e.message));
    });
    $("#btn-timers-clear").addEventListener("click", () =>
      api("/api/timers", { method: "DELETE" }).then(() => { renderTimers([]); toast("已取消全部倒计时"); }));

    // 相册目录与上传
    $("#btn-bg-html-apply").addEventListener("click", () => {
      const url = $("#bg-html-input").value.trim() || "builtin://starry_night";
      patchConfig({ album: { enabled: true, mode: "html", htmlSource: url } })
        .then(() => toast("已应用 HTML 网页背景"))
        .catch((e) => toast(e.message));
    });
    $("#btn-bg-default").addEventListener("click", () => {
      patchConfig({ album: { enabled: true, mode: "video", videoSource: "builtin://default_loop" } })
        .then(() => toast("已恢复默认动态壁纸"))
        .catch((e) => toast(e.message));
    });
    $("#btn-bg-video-apply").addEventListener("click", () => {
      const url = $("#bg-video-input").value.trim();
      if (!url) return toast("请输入视频网址或 local:// 文件名");
      patchConfig({ album: { enabled: true, mode: "video", videoSource: url } })
        .then(() => toast("已应用视频背景"))
        .catch((e) => toast(e.message));
    });
    const uploadBg = async (file, type) => {
      if (!file) return;
      toast(`正在上传${type === "video" ? "视频" : "HTML"}背景…`);
      const buf = await file.arrayBuffer();
      const res = await api(`/api/background/upload?type=${type}&name=${encodeURIComponent(file.name)}`, {
        method: "POST",
        headers: { "Content-Type": "application/octet-stream" },
        body: buf
      });
      state.cfg = res.config || state.cfg;
      syncConfigToDom();
      toast(`已设为当前${type === "video" ? "视频" : "HTML"}背景`);
    };
    $("#bg-html-upload").addEventListener("change", (e) => {
      const f = e.target.files && e.target.files[0];
      e.target.value = "";
      uploadBg(f, "html").catch((err) => toast(err.message));
    });
    $("#bg-video-upload").addEventListener("change", (e) => {
      const f = e.target.files && e.target.files[0];
      e.target.value = "";
      uploadBg(f, "video").catch((err) => toast(err.message));
    });

    $("#btn-album-browse").addEventListener("click", () => {
      $("#folder-modal").classList.remove("hidden");
      loadFolder(getPath(state.cfg, "album.folder", ""));
    });
    $("#btn-folder-close").addEventListener("click", () => $("#folder-modal").classList.add("hidden"));
    $("#btn-folder-up").addEventListener("click", () => {
      if (state.folderParent) loadFolder(state.folderParent);
    });
    $("#btn-folder-use").addEventListener("click", async () => {
      await patchConfig({ album: { folder: state.folderCur, enabled: true, mode: "photos" } });
      $("#folder-modal").classList.add("hidden");
      loadAlbumPhotos();
    });
    $("#btn-folder-builtin").addEventListener("click", async () => {
      if (!state.folderBuiltin) return;
      await patchConfig({ album: { folder: state.folderBuiltin, enabled: true, mode: "photos" } });
      $("#folder-modal").classList.add("hidden");
      loadAlbumPhotos();
    });
    $("#album-upload-input").addEventListener("change", async (e) => {
      const files = Array.from(e.target.files || []);
      if (!files.length) return;
      for (const f of files) {
        const buf = await f.arrayBuffer();
        await api("/api/album/upload?autoUse=1&name=" + encodeURIComponent(f.name), {
          method: "POST",
          headers: { "Content-Type": "application/octet-stream" },
          body: buf
        });
      }
      e.target.value = "";
      toast("已上传 " + files.length + " 张照片");
      const cfg = await api("/api/config");
      state.cfg = cfg.config;
      syncConfigToDom();
      loadAlbumPhotos();
    });

    // Web 后台自身配置 & 备份
    $("#web-show-hint").addEventListener("change", async (e) => {
      try {
        await api("/api/web/config", { method: "POST", json: { showHint: e.target.checked } });
        toast(e.target.checked ? "已在主屏显示访问地址" : "已隐藏主屏地址提示");
      } catch (err) {
        e.target.checked = !e.target.checked;
        toast(err.message);
      }
    });
    if ($("#btn-update-check")) {
      $("#btn-update-check").addEventListener("click", async () => {
        try {
          await api("/api/update/check", { method: "POST" });
          toast("已开始检查更新…");
        } catch (e) {
          toast(e.message);
        }
      });
    }
    if ($("#btn-update-install")) {
      $("#btn-update-install").addEventListener("click", async () => {
        try {
          const r = await api("/api/update/install", { method: "POST" });
          toast(r.msg || "已拉起系统安装器");
        } catch (e) {
          toast(e.message);
        }
      });
    }
    $("#btn-web-save").addEventListener("click", async () => {
      const port = parseInt($("#web-port-input").value || "8080", 10);
      const showHint = $("#web-show-hint").checked;
      const pin = $("#web-pin-input").value.trim();
      const body = { enabled: true, port, showHint };
      if (pin.length > 0) body.pin = pin;
      const res = await api("/api/web/config", { method: "POST", json: body });
      $("#web-pin-input").value = "";
      toast(res.restarting ? `端口已改为 ${res.port}，正在切换…` : "Web 后台设置已保存");
      if (res.restarting && String(location.port) !== String(res.port)) {
        setTimeout(() => {
          location.href = `${location.protocol}//${location.hostname}:${res.port}/`;
        }, 900);
      }
    });
    $("#btn-web-clear-pin").addEventListener("click", async () => {
      await api("/api/web/config", { method: "POST", json: { clearPin: true } });
      toast("已清除访问密码（局域网免密直连）");
      loadInitial();
    });
    $("#btn-backup-export").addEventListener("click", () => {
      window.open("/api/backup", "_blank");
    });
    $("#backup-import-file").addEventListener("change", async (e) => {
      const f = e.target.files[0];
      if (!f) return;
      try {
        const doc = JSON.parse(await f.text());
        await api("/api/backup/restore", { method: "POST", json: doc });
        toast("备份已恢复");
        await loadInitial();
      } catch (err) {
        toast("恢复失败：" + err.message);
      }
      e.target.value = "";
    });
    $("#btn-config-reset").addEventListener("click", () => {
      uiConfirm("确定恢复默认配置？（保留设备绑定与 Web 后台配置）", async () => {
        const res = await api("/api/config/reset", { method: "POST" });
        state.cfg = res.config;
        syncConfigToDom();
        toast("已恢复默认设置");
      }, { title: "恢复默认配置", okText: "恢复默认", danger: true });
    });
  }

  async function saveSectionFields(tabPaneName) {
    if (tabPaneName === "ai" && typeof window.ensureLlmEndpointPreset === "function") {
      window.ensureLlmEndpointPreset();
    }
    const pane = $(`.tab-pane[data-pane="${tabPaneName}"]`);
    const patch = {};
    $$("[data-cfg]", pane).forEach((el) => {
      if (el.type === "checkbox" || el.type === "range") return;
      const p = el.dataset.cfg;
      let v = el.value;
      if (el.type === "number") {
        v = el.step && el.step.includes(".") ? parseFloat(v || "0") : parseInt(v || "0", 10);
        if (Number.isNaN(v)) v = 0;
      }
      setPath(patch, p, v);
    });
    await patchConfig(patch);
  }

  async function loadTemplates() {
    const res = await api("/api/wake/templates");
    const words = res.words || [];
    $("#wake-tpl-list").textContent = words.length
      ? ("旧版录制模板：" + words.join("、"))
      : "当前使用端侧免录制 KWS 词表";
  }

  // ─── 闹钟编辑器 ───
  async function loadAlarms() {
    const res = await api("/api/alarms");
    state.alarms = res.alarms || [];
    const box = $("#alarm-list");
    if (!state.alarms.length) {
      box.innerHTML = '<div class="stat-sub">还没有闹钟，点右上角「+ 新建闹钟」添加</div>';
      return;
    }
    box.innerHTML = state.alarms.map((a) => {
      const hh = String(a.hour).padStart(2, "0");
      const mm = String(a.minute).padStart(2, "0");
      const next = a.nextInfo && a.nextInfo.nextAtMs > 0
        ? `下次 ${a.nextInfo.date} ${a.nextInfo.time} (${a.nextInfo.weekday})`
        : "当前规则不会触发";
      return `
        <div class="sub-card">
          <div style="flex:1; min-width:0;">
            <div class="row-title" style="font-size:20px;">${hh}:${mm} <span style="font-size:14px; color:var(--text-dim);">${esc(a.label || "")}</span>${a.skipNext ? ' <span class="pill" style="color:var(--orange);">跳过下一次</span>' : ""}</div>
            <div class="row-sub">${esc(a.desc || "")} · ${esc(next)}</div>
          </div>
          <div class="btn-row">
            <label class="switch"><input type="checkbox" class="al-toggle" data-id="${esc(a.id)}" ${a.enabled ? "checked" : ""}><span class="slider"></span></label>
            <button class="btn btn-sm al-edit" data-id="${esc(a.id)}">编辑</button>
            <button class="btn btn-sm al-skip" data-id="${esc(a.id)}">${a.skipNext ? "取消跳过" : "跳过一次"}</button>
            <button class="btn btn-sm btn-danger al-del" data-id="${esc(a.id)}">删除</button>
          </div>
        </div>`;
    }).join("");

    $$(".al-toggle", box).forEach((sw) => sw.addEventListener("change", () =>
      api("/api/alarms/toggle", { method: "POST", json: { id: sw.dataset.id, enabled: sw.checked } })
        .then(() => loadAlarms()).catch((e) => toast(e.message))));
    $$(".al-edit", box).forEach((b) => b.addEventListener("click", () => {
      const a = state.alarms.find((x) => x.id === b.dataset.id);
      if (a) openAlarmModal(JSON.parse(JSON.stringify(a)));
    }));
    $$(".al-skip", box).forEach((b) => b.addEventListener("click", () =>
      api("/api/alarms/skip", { method: "POST", json: { id: b.dataset.id } })
        .then(() => loadAlarms()).catch((e) => toast(e.message))));
    $$(".al-del", box).forEach((b) => b.addEventListener("click", () => {
      uiConfirm("确定删除这条闹钟？", () => {
        api("/api/alarms?id=" + encodeURIComponent(b.dataset.id), { method: "DELETE" })
          .then(() => { toast("已删除闹钟"); loadAlarms(); }).catch((e) => toast(e.message));
      }, { title: "删除闹钟", okText: "删除", danger: true });
    }));
  }

  function mondayIsoOfToday() {
    const d = new Date();
    const day = d.getDay();
    const diff = day === 0 ? -6 : (1 - day);
    d.setDate(d.getDate() + diff);
    return d.toISOString().slice(0, 10);
  }

  function defaultRule(kind) {
    const today = new Date().toISOString().slice(0, 10);
    switch (kind) {
      case "once": return { kind, date: today };
      case "weekdays": return { kind, days: [1, 2, 3, 4, 5] };
      case "interval": return { kind, days: 3, anchor: today };
      case "monthlyDay": return { kind, day: 1 };
      case "specificDates": return { kind, dates: ["0101"] };
      case "shift": return { kind, anchor: today, cycle: ["day", "night", "off", "off"], dayHour: 7, dayMinute: 30, nightHour: 19, nightMinute: 30 };
      case "bigSmallWeek": return { kind, big: true, anchorMonday: mondayIsoOfToday() };
      default: return { kind };
    }
  }

  function openAlarmModal(alarm) {
    const a = alarm || {
      id: "", hour: 7, minute: 30, enabled: true, label: "闹钟",
      ringtone: "system", vibrate: true, fadeSec: 20, snoozeMin: 9,
      speakWeather: false, skipNext: false, maxRingSec: 300,
      rules: [{ kind: "daily" }]
    };
    if (!Array.isArray(a.rules) || !a.rules.length) a.rules = [{ kind: "daily" }];
    state.editingAlarm = a;
    $("#alarm-modal-title").textContent = a.id ? "编辑闹钟" : "新建闹钟";
    $("#am-time").value = String(a.hour).padStart(2, "0") + ":" + String(a.minute).padStart(2, "0");
    $("#am-label").value = a.label || "闹钟";
    $("#am-ringtone").value = a.ringtone || "system";
    $("#am-fade").value = String(a.fadeSec ?? 20);
    $("#am-snooze").value = String(a.snoozeMin ?? 9);
    $("#am-maxring").value = String(a.maxRingSec ?? 300);
    $("#am-vibrate").checked = a.vibrate !== false;
    $("#am-weather").checked = !!a.speakWeather;
    $("#am-skip").checked = !!a.skipNext;
    $("#am-preview").textContent = "";
    renderAlarmRules();
    if (typeof refreshAllTriggers === "function") {
      refreshAllTriggers();
    }
    $("#alarm-modal").classList.remove("hidden");
  }

  function renderAlarmRules() {
    const rules = state.editingAlarm.rules;
    const box = $("#am-rules");
    const wkNames = ["一", "二", "三", "四", "五", "六", "日"];
    box.innerHTML = rules.map((r, idx) => {
      let body = "";
      if (r.kind === "daily") body = '<span class="stat-sub">每天同一时间响铃</span>';
      else if (r.kind === "legalWorkday") body = '<span class="stat-sub">法定工作日（自动跳过假日、含调休补班）</span>';
      else if (r.kind === "legalRestDay") body = '<span class="stat-sub">法定休息日（周末 + 法定假日）</span>';
      else if (r.kind === "once") body = `<input type="date" class="rule-once" data-idx="${idx}" value="${esc(r.date || "")}">`;
      else if (r.kind === "weekdays") {
        const ds = r.days || [];
        body = `<div class="week-chips">${wkNames.map((n, wi) => `<button type="button" class="chip rule-wk ${ds.includes(wi + 1) ? "active" : ""}" data-idx="${idx}" data-day="${wi + 1}">周${n}</button>`).join("")}</div>`;
      } else if (r.kind === "interval") {
        body = `<div class="btn-row"><span class="stat-sub">每隔</span><input type="number" class="rule-int-days" data-idx="${idx}" min="2" max="365" value="${r.days || 3}" style="width:80px;"><span class="stat-sub">天 · 基准日</span><input type="date" class="rule-int-anchor" data-idx="${idx}" value="${esc(r.anchor || "")}" style="width:150px;"></div>`;
      } else if (r.kind === "monthlyDay") {
        body = `<div class="btn-row"><span class="stat-sub">每月</span><input type="number" class="rule-mday" data-idx="${idx}" min="-1" max="31" value="${r.day || 1}" style="width:90px;"><span class="stat-sub">号（-1 代表月末）</span></div>`;
      } else if (r.kind === "specificDates") {
        body = `<input type="text" class="rule-dates" data-idx="${idx}" value="${esc((r.dates || []).join(","))}" placeholder="例如：1225,2026-05-01">`;
      } else if (r.kind === "bigSmallWeek") {
        body = `<div class="btn-row"><select class="rule-bs-big" data-idx="${idx}" style="width:130px;"><option value="true" ${r.big ? "selected" : ""}>本周大周</option><option value="false" ${!r.big ? "selected" : ""}>本周小周</option></select><span class="stat-sub">基准周一</span><input type="date" class="rule-bs-mon" data-idx="${idx}" value="${esc(r.anchorMonday || "")}" style="width:150px;"></div>`;
      } else if (r.kind === "shift") {
        const cy = r.cycle || ["day", "night", "off", "off"];
        const dh = String(r.dayHour ?? 7).padStart(2, "0") + ":" + String(r.dayMinute ?? 30).padStart(2, "0");
        const nh = String(r.nightHour ?? 19).padStart(2, "0") + ":" + String(r.nightMinute ?? 30).padStart(2, "0");
        body = `
          <div class="btn-row" style="margin-bottom:6px;"><span class="stat-sub">起始日</span><input type="date" class="rule-sh-anchor" data-idx="${idx}" value="${esc(r.anchor || "")}" style="width:145px;"><span class="stat-sub">白班</span><input type="time" class="rule-sh-day" data-idx="${idx}" value="${dh}" style="width:105px;"><span class="stat-sub">夜班</span><input type="time" class="rule-sh-night" data-idx="${idx}" value="${nh}" style="width:105px;"></div>
          <div class="shift-chips">${cy.map((c, ci) => `<button type="button" class="chip active rule-sh-cell" data-idx="${idx}" data-ci="${ci}">${c === "day" ? "白" : c === "night" ? "夜" : "休"}</button>`).join("")}
            <button type="button" class="btn btn-sm rule-sh-add" data-idx="${idx}">+1天</button>
            <button type="button" class="btn btn-sm rule-sh-pop" data-idx="${idx}">-1天</button></div>`;
      }
      return `<div class="sub-card" style="flex-direction:column; align-items:stretch;">
        <div class="btn-row" style="justify-content:space-between;"><b>${esc(r.kind)}</b><button type="button" class="btn btn-sm btn-danger rule-del" data-idx="${idx}">移除</button></div>
        <div>${body}</div>
      </div>`;
    }).join("");

    $$(".rule-del", box).forEach((b) => b.addEventListener("click", () => {
      if (rules.length <= 1) return toast("至少保留一条规则");
      rules.splice(parseInt(b.dataset.idx, 10), 1);
      renderAlarmRules();
    }));
    $$(".rule-once", box).forEach((el) => el.addEventListener("change", () => { rules[el.dataset.idx].date = el.value; }));
    $$(".rule-wk", box).forEach((b) => b.addEventListener("click", () => {
      const r = rules[b.dataset.idx];
      const d = parseInt(b.dataset.day, 10);
      r.days = r.days || [];
      r.days = r.days.includes(d) ? r.days.filter((x) => x !== d) : r.days.concat(d).sort();
      renderAlarmRules();
    }));
    $$(".rule-int-days", box).forEach((el) => el.addEventListener("change", () => { rules[el.dataset.idx].days = Math.max(2, parseInt(el.value || "3", 10)); }));
    $$(".rule-int-anchor", box).forEach((el) => el.addEventListener("change", () => { rules[el.dataset.idx].anchor = el.value; }));
    $$(".rule-mday", box).forEach((el) => el.addEventListener("change", () => { rules[el.dataset.idx].day = parseInt(el.value || "1", 10) || 1; }));
    $$(".rule-dates", box).forEach((el) => el.addEventListener("change", () => { rules[el.dataset.idx].dates = el.value.split(/[,，\s]+/).filter(Boolean); }));
    $$(".rule-bs-big", box).forEach((el) => el.addEventListener("change", () => { rules[el.dataset.idx].big = el.value === "true"; }));
    $$(".rule-bs-mon", box).forEach((el) => el.addEventListener("change", () => { rules[el.dataset.idx].anchorMonday = el.value; }));
    $$(".rule-sh-anchor", box).forEach((el) => el.addEventListener("change", () => { rules[el.dataset.idx].anchor = el.value; }));
    $$(".rule-sh-day", box).forEach((el) => el.addEventListener("change", () => {
      const [h, m] = el.value.split(":").map((n) => parseInt(n, 10));
      rules[el.dataset.idx].dayHour = h || 0;
      rules[el.dataset.idx].dayMinute = m || 0;
    }));
    $$(".rule-sh-night", box).forEach((el) => el.addEventListener("change", () => {
      const [h, m] = el.value.split(":").map((n) => parseInt(n, 10));
      rules[el.dataset.idx].nightHour = h || 0;
      rules[el.dataset.idx].nightMinute = m || 0;
    }));
    $$(".rule-sh-cell", box).forEach((b) => b.addEventListener("click", () => {
      const cy = rules[b.dataset.idx].cycle;
      const ci = parseInt(b.dataset.ci, 10);
      const order = ["day", "night", "off"];
      cy[ci] = order[(order.indexOf(cy[ci]) + 1) % 3];
      renderAlarmRules();
    }));
    $$(".rule-sh-add", box).forEach((b) => b.addEventListener("click", () => {
      rules[b.dataset.idx].cycle.push("off");
      renderAlarmRules();
    }));
    $$(".rule-sh-pop", box).forEach((b) => b.addEventListener("click", () => {
      if (rules[b.dataset.idx].cycle.length > 1) rules[b.dataset.idx].cycle.pop();
      renderAlarmRules();
    }));
  }

  function collectEditingAlarm() {
    const a = state.editingAlarm;
    const [hh, mm] = ($("#am-time").value || "07:30").split(":").map((x) => parseInt(x, 10));
    a.hour = Number.isNaN(hh) ? 7 : hh;
    a.minute = Number.isNaN(mm) ? 30 : mm;
    a.label = $("#am-label").value.trim() || "闹钟";
    a.ringtone = $("#am-ringtone").value;
    a.fadeSec = parseInt($("#am-fade").value, 10);
    a.snoozeMin = parseInt($("#am-snooze").value, 10);
    a.maxRingSec = parseInt($("#am-maxring").value, 10);
    a.vibrate = $("#am-vibrate").checked;
    a.speakWeather = $("#am-weather").checked;
    a.skipNext = $("#am-skip").checked;
    return a;
  }

  $("#am-add-kind").addEventListener("change", (e) => {
    if (!e.target.value) return;
    state.editingAlarm.rules.push(defaultRule(e.target.value));
    e.target.value = "";
    if (typeof refreshAllTriggers === "function") refreshAllTriggers();
    renderAlarmRules();
  });
  $("#btn-am-preview").addEventListener("click", () => {
    api("/api/alarms/preview", { method: "POST", json: collectEditingAlarm() })
      .then((r) => {
        const i = r.nextInfo || {};
        $("#am-preview").textContent = i.nextAtMs > 0
          ? `预计下次响铃：${i.date} ${i.time}（${i.weekday} · ${i.desc || ""}）`
          : "当前规则没有即将到来的响铃时间";
      }).catch((e) => toast(e.message));
  });
  $("#btn-am-save").addEventListener("click", () => {
    api("/api/alarms", { method: "POST", json: collectEditingAlarm() })
      .then(() => {
        $("#alarm-modal").classList.add("hidden");
        toast("闹钟已保存");
        loadAlarms();
      }).catch((e) => toast(e.message));
  });

  async function loadHolidays() {
    const st = await api("/api/holidays");
    renderHolidayStatus(st);
  }

  function renderHolidayStatus(st) {
    if (st.stale || !(st.years || []).length) {
      $("#holiday-status").textContent = "节假日数据未加载，法定工作日暂按周一至周五计算";
    } else {
      $("#holiday-status").textContent = `已加载 ${(st.years || []).join("、")} 年 · 共 ${st.days || 0} 条记录（含 ${st.offDays || 0} 个调休/假日）`;
    }
  }

  function renderTimers(list) {
    const box = $("#timer-list");
    if (!list.length) {
      box.innerHTML = '<div class="stat-sub">当前没有运行中的倒计时</div>';
      return;
    }
    box.innerHTML = list.map((t) => {
      const m = Math.floor((t.remainSec || 0) / 60);
      const s = (t.remainSec || 0) % 60;
      return `<div class="sub-card"><div><b>${esc(t.label || "倒计时")}</b></div><div class="pill">剩余 ${m} 分 ${s} 秒</div></div>`;
    }).join("");
  }

  // ─── 相册浏览器与照片列表 ───
  async function loadFolder(path) {
    const res = await api("/api/album/folders?path=" + encodeURIComponent(path || ""));
    state.folderCur = res.current || "";
    state.folderParent = res.parent || "";
    state.folderBuiltin = res.builtinFolder || "";
    $("#folder-cur-path").textContent = "当前：" + state.folderCur;
    const box = $("#folder-list");
    if (res.blocked) {
      box.innerHTML = '<div class="stat-sub">设备未授外部存储权限，可点上方「使用内置上传目录」并通过网页上传照片</div>';
      return;
    }
    const folders = res.folders || [];
    box.innerHTML = folders.length ? folders.map((f) => `
      <div class="sub-card" style="cursor:pointer;" data-path="${esc(f.path)}">
        <div><div class="row-title">${esc(f.name)}</div><div class="row-sub">${f.count || 0} 张图片</div></div>
        <span class="pill">打开</span>
      </div>`).join("") : '<div class="stat-sub">该目录下没有子文件夹，可点「选用当前目录」</div>';
    $$(".sub-card[data-path]", box).forEach((el) => el.addEventListener("click", () => loadFolder(el.dataset.path)));
  }

  async function loadAlbumPhotos() {
    const res = await api("/api/album/photos");
    const grid = $("#album-photos");
    const list = res.photos || [];
    if (!list.length) {
      grid.innerHTML = '<div class="stat-sub">当前目录暂无图片，可点击「上传照片」直接从浏览器传图到音箱</div>';
      return;
    }
    grid.innerHTML = list.slice(0, 60).map((p) => `
      <div class="photo-tile">
        <img loading="lazy" src="/api/album/thumb?path=${encodeURIComponent(p.path)}" alt="${esc(p.name)}">
        ${p.deletable ? `<button class="photo-del" data-name="${esc(p.name)}" title="删除">×</button>` : ""}
      </div>`).join("");
    $$(".photo-del", grid).forEach((b) => b.addEventListener("click", () => {
      api("/api/album/photo?name=" + encodeURIComponent(b.dataset.name), { method: "DELETE" })
        .then(() => { toast("已删除照片"); loadAlbumPhotos(); }).catch((e) => toast(e.message));
    }));
  }

  // ─── 运行日志 ───
  const LOG_LEVEL_NUM = { V: 2, D: 3, I: 4, W: 5, E: 6 };

  function logLevelNum(lvl) {
    return LOG_LEVEL_NUM[lvl] || 4;
  }

  function pad2(n, width) {
    let s = String(n);
    const w = width || 2;
    while (s.length < w) s = "0" + s;
    return s;
  }

  function logTimeText(ts) {
    const d = new Date(ts);
    return pad2(d.getHours()) + ":" + pad2(d.getMinutes()) + ":" + pad2(d.getSeconds())
      + "." + pad2(d.getMilliseconds(), 3);
  }

  function fileSizeText(bytes) {
    if (!bytes) return "无";
    if (bytes < 1024) return bytes + " B";
    if (bytes < 1024 * 1024) return (bytes / 1024).toFixed(1) + " KB";
    return (bytes / 1048576).toFixed(1) + " MB";
  }

  function fmtMediaMs(ms) {
    if (!ms || ms <= 0) return "00:00";
    const total = Math.floor(ms / 1000);
    const s = total % 60;
    const m = Math.floor(total / 60) % 60;
    const h = Math.floor(total / 3600);
    const pad = (n) => (n < 10 ? "0" + n : String(n));
    return h > 0 ? `${h}:${pad(m)}:${pad(s)}` : `${pad(m)}:${pad(s)}`;
  }

  function stopLogPolling() {
    if (state.logTimer) {
      clearInterval(state.logTimer);
      state.logTimer = null;
    }
  }

  function startLogPolling() {
    stopLogPolling();
    state.logTimer = setInterval(pollLogs, 1500);
    pollLogs();
  }

  async function pollLogs() {
    if (state.logPaused || state.tab !== "logs" || document.hidden) return;
    try {
      const r = await api("/api/logs?since=" + state.logSeq + "&limit=500");
      if (r.seq) state.logSeq = Math.max(state.logSeq, r.seq);
      if (Array.isArray(r.entries) && r.entries.length) {
        state.logs = state.logs.concat(r.entries).slice(-3000);
        renderLogs();
      }
      if (typeof r.fileBytes === "number") {
        $("#log-file-info").textContent = "落盘日志：" + fileSizeText(r.fileBytes)
          + "（内存 " + (r.total || 0) + " 条）";
      }
    } catch (e) {
      // 轮询失败交给主轮询的断连横幅提示，这里不打断页面
    }
  }

  function renderLogs() {
    const box = $("#log-list");
    if (!box) return;
    const minLvl = parseInt($("#log-level").value || "2", 10);
    const tag = $("#log-tag-filter").value.trim().toLowerCase();
    const q = $("#log-text-filter").value.trim().toLowerCase();
    const rows = state.logs.filter((e) => {
      if (logLevelNum(e.lvl) < minLvl) return false;
      if (tag && String(e.tag || "").toLowerCase().indexOf(tag) < 0) return false;
      if (q) {
        const hay = (e.msg || "") + "\n" + (e.stack || "");
        if (hay.toLowerCase().indexOf(q) < 0) return false;
      }
      return true;
    });
    const shown = rows.slice(-500);
    const atBottom = box.scrollHeight - box.scrollTop - box.clientHeight < 28;
    const keepTop = box.scrollTop;
    box.innerHTML = shown.length ? shown.map((e) => {
      const lvl = String(e.lvl || "I");
      const stack = e.stack ? '<div class="log-stack">' + esc(e.stack) + "</div>" : "";
      return '<div class="log-row lvl-' + lvl.toLowerCase() + '">'
        + '<span class="log-time">' + logTimeText(e.ts) + "</span>"
        + '<span class="log-lvl">' + esc(lvl) + "</span>"
        + '<span class="log-tag">' + esc(e.tag) + "</span>"
        + '<span class="log-msg">' + esc(e.msg) + stack + "</span></div>";
    }).join("") : '<div class="stat-sub">暂无日志，稍等一下或换个级别 / 关键字</div>';
    $("#log-count").textContent = rows.length + " / " + state.logs.length + " 条";
    if ($("#log-autoscroll").checked && atBottom) {
      box.scrollTop = box.scrollHeight;
    } else {
      box.scrollTop = keepTop;
    }
  }

  async function downloadLogExport(format) {
    const params = new URLSearchParams();
    params.set("format", format);
    params.set("logcat", $("#log-inc-logcat").checked ? "1" : "0");
    params.set("threads", $("#log-inc-threads").checked ? "1" : "0");
    toast(format === "zip" ? "正在打包诊断包…" : "正在生成日志文件…");
    try {
      const resp = await fetch("/api/logs/export?" + params.toString(), { credentials: "same-origin" });
      if (resp.status === 401) {
        showLogin(true);
        throw new Error("请先输入访问密码");
      }
      if (!resp.ok) {
        const text = await resp.text();
        let msg = text;
        try {
          msg = JSON.parse(text).msg || text;
        } catch (_) {
          // 非 JSON 直接展示原文
        }
        throw new Error(msg || ("导出失败 (" + resp.status + ")"));
      }
      const blob = await resp.blob();
      const d = new Date();
      const name = "tangbao-log-" + d.getFullYear() + pad2(d.getMonth() + 1) + pad2(d.getDate())
        + "-" + pad2(d.getHours()) + pad2(d.getMinutes()) + pad2(d.getSeconds())
        + "." + (format === "zip" ? "zip" : "txt");
      const url = URL.createObjectURL(blob);
      const a = document.createElement("a");
      a.href = url;
      a.download = name;
      document.body.appendChild(a);
      a.click();
      a.remove();
      setTimeout(() => URL.revokeObjectURL(url), 3000);
      toast("已开始下载 " + name);
    } catch (e) {
      toast(e.message);
    }
  }

  function bindLogActions() {
    const exportTxt = () => downloadLogExport("txt");
    const exportZip = () => downloadLogExport("zip");
    $("#btn-log-export-txt").addEventListener("click", exportTxt);
    $("#btn-log-export-zip").addEventListener("click", exportZip);
    $("#btn-backup-log").addEventListener("click", exportTxt);
    $("#btn-log-clear").addEventListener("click", () => {
      uiConfirm("清空设备上的运行日志（内存与落盘文件）？已导出的文件不受影响。", async () => {
        try {
          const r = await api("/api/logs/clear", { method: "POST" });
          state.logs = [];
          state.logSeq = 0;
          renderLogs();
          toast("已清空 " + (r.cleared || 0) + " 条设备日志");
        } catch (e) {
          toast(e.message);
        }
      }, { title: "清空运行日志", okText: "清空", danger: true });
    });
    $("#btn-log-clear-view").addEventListener("click", () => {
      state.logs = [];
      renderLogs();
      toast("已清空页面视图");
    });
    $("#btn-log-pause").addEventListener("click", () => {
      state.logPaused = !state.logPaused;
      $("#btn-log-pause").textContent = state.logPaused ? "继续刷新" : "暂停刷新";
      $("#btn-log-pause").classList.toggle("btn-primary", state.logPaused);
      if (!state.logPaused) pollLogs();
    });
    ["#log-level", "#log-tag-filter", "#log-text-filter", "#log-autoscroll"].forEach((sel) => {
      $(sel).addEventListener("input", renderLogs);
      $(sel).addEventListener("change", renderLogs);
    });
  }

  // ─── 启动 ───
  initWebTheme();
  installControlEnhancer();
  $$("#nav .nav-item").forEach((b) => b.addEventListener("click", () => switchTab(b.dataset.tab)));
  bindConfigControls();
  bindActions();
  bindAdvancedShizuku();
  bindLogActions();
  checkAuthAndBoot().catch((e) => toast(e.message));
})();
