"use strict";

// ---- tiện ích ----
const $ = (id) => document.getElementById(id);

function el(tag, props = {}, ...children) {
  const e = document.createElement(tag);
  for (const [k, v] of Object.entries(props)) {
    if (k === "class") e.className = v;
    else if (k === "text") e.textContent = v;
    else if (k.startsWith("on")) e.addEventListener(k.slice(2), v);
    else if (v === true) e.setAttribute(k, "");
    else if (v !== false && v != null) e.setAttribute(k, v);
  }
  for (const c of children.flat()) if (c != null && c !== false) e.append(c);
  return e;
}

async function api(path, method = "GET") {
  const opts = { method, headers: {} };
  if (method === "POST") opts.headers["X-Bootdeck"] = "1";
  const r = await fetch(path, opts);
  const body = await r.json().catch(() => ({}));
  if (!r.ok) throw new Error(body.error || ("HTTP " + r.status));
  return body;
}

let toastTimer;
function toast(msg, bad = false) {
  const t = $("toast");
  t.textContent = msg;
  t.className = "toast" + (bad ? " bad" : "");
  t.hidden = false;
  clearTimeout(toastTimer);
  toastTimer = setTimeout(() => (t.hidden = true), 6000);
}

function timeOf(ms, withDate = false) {
  const d = new Date(ms);
  const t = d.toLocaleTimeString("vi-VN", { hour12: false });
  if (!withDate) return t;
  return new Date().toDateString() === d.toDateString() ? t : d.toLocaleDateString("vi-VN") + " " + t;
}

const fmt = (n) => Number(n).toLocaleString("vi-VN");

/** Số trên menu bên trái; hot = cần chú ý (tô màu ngoại lệ). */
function setCount(id, text, hot = false) {
  const n = $(id);
  n.textContent = text ?? "";
  n.classList.toggle("hot", !!hot && !!text);
}

/** Chấm trạng thái kèm chữ. kind: ok | idle | wait | bad | neutral. */
function state(kind, text) {
  return el("span", { class: "state " + kind }, el("span", { class: "dot " + kind }), text);
}

// ---- màn hình ----
const tabs = ["doctor", "services", "logs", "kafka", "migrations"];
let current = null;

function showTab() {
  let name = location.hash.slice(1);
  if (!tabs.includes(name) || document.querySelector(`[data-tab=${name}]`).hidden) name = "doctor";
  current = name;
  for (const t of tabs) {
    $("tab-" + t).hidden = t !== name;
    const link = document.querySelector(`[data-tab=${t}]`);
    if (t === name) link.setAttribute("aria-current", "page");
    else link.removeAttribute("aria-current");
  }
  if (name === "doctor" && !doctorLoaded) loadDoctor();
  if (name === "services") pollServices();
  if (name === "logs") { startLogs(); if (errorsOpen) loadErrors(); }
  if (name === "kafka" && !kafkaLoaded) loadKafka();
  if (name === "migrations" && !migrationsLoaded) loadMigrations();
}
window.addEventListener("hashchange", showTab);

// ---- cài đặt ----
async function loadSettings() {
  const s = await api("/api/settings");
  $("set-notifications").checked = s.notifications;
  $("set-persist").checked = s.persistLogs;
  $("set-logdir").textContent = s.logDir ? "Log lưu ở " + s.logDir : "";
}

function toggleSettings(open) {
  $("settings").hidden = !open;
  $("settings-btn").setAttribute("aria-expanded", String(open));
  if (open) loadSettings().catch((err) => toast(err.message, true));
}
$("settings-btn").addEventListener("click", (e) => { e.stopPropagation(); toggleSettings($("settings").hidden); });
document.addEventListener("click", (e) => { if (!$("settings").hidden && !$("settings").contains(e.target)) toggleSettings(false); });
document.addEventListener("keydown", (e) => { if (e.key === "Escape" && !$("settings").hidden) { toggleSettings(false); $("settings-btn").focus(); } });
$("set-notifications").addEventListener("change", (e) => saveSetting("notifications", e.target.checked));
$("set-persist").addEventListener("change", (e) => saveSetting("persistLogs", e.target.checked));
$("set-test").addEventListener("click", () => saveSetting("notifications", true, "&test=1")
  .then(() => toast("Đã gửi thông báo thử. Không thấy thì xem Cài đặt Windows > Thông báo.")));

async function saveSetting(key, value, extra = "") {
  try {
    await api(`/api/settings?${key}=${value}${extra}`, "POST");
    await loadSettings();
  } catch (e) {
    toast(e.message, true);
  }
}

// ---- Doctor ----
let doctorLoaded = false;
const SEV = { ERROR: "Lỗi", WARN: "Cảnh báo", INFO: "Gợi ý", OK: "Ổn" };

async function loadDoctor() {
  doctorLoaded = true;
  const btn = $("doctor-rescan");
  btn.disabled = true;
  btn.textContent = "Đang quét…";
  try {
    renderDoctor(await api("/api/doctor"));
  } catch (e) {
    toast(e.message, true);
  } finally {
    btn.disabled = false;
    btn.textContent = "Quét lại";
  }
}

function renderDoctor(r) {
  const s = r.summary;
  const ws = r.workspace;
  const services = ws.composeFiles.reduce((n, c) => n + c.services.length, 0);
  $("doctor-meta").textContent = `${ws.projects.length} dự án Java · ${services} service trong docker-compose · `
    + `quét lúc ${timeOf(Date.now())}, mất ${(r.elapsedMs / 1000).toLocaleString("vi-VN", { maximumFractionDigits: 2 })} giây`;
  const part = (n, word, cls) => el("span", { class: n ? cls : "" }, el("b", { text: n }), " " + word);
  $("doctor-summary").replaceChildren(part(s.ERROR, "lỗi", "bad"), " · ", part(s.WARN, "cảnh báo", "warn"), " · ",
    part(s.INFO, "gợi ý", ""), " · ", part(s.OK, "mục ổn", ""));
  setCount("badge-doctor", (s.ERROR + s.WARN) || "", s.ERROR + s.WARN > 0);

  const fix = r.findings.filter((f) => f.severity === "ERROR" || f.severity === "WARN");
  const tips = r.findings.filter((f) => f.severity === "INFO");
  const ok = r.findings.filter((f) => f.severity === "OK");
  const out = [];
  if (!r.findings.length) out.push(el("p", { class: "empty", text: "Không có luật nào áp dụng cho thư mục này." }));
  if (fix.length) out.push(el("h2", { class: "group-title", text: "Cần sửa" }), el("ul", { class: "findings" }, fix.map(findingRow)));
  else if (r.findings.length) out.push(el("p", { class: "empty", text: "Không có lỗi hay cảnh báo nào." }));
  if (tips.length) out.push(el("h2", { class: "group-title", text: "Gợi ý" }), el("ul", { class: "findings" }, tips.map(findingRow)));
  if (ok.length) out.push(el("details", { class: "ok-list" }, el("summary", { text: `${ok.length} mục đã ổn` }),
    el("ul", { class: "findings" }, ok.map(findingRow))));
  $("findings").replaceChildren(...out);
}

function findingRow(f) {
  const ok = f.severity === "OK";
  const body = el("div", {}, el("div", { class: "title" }, f.title, el("span", { class: "code", text: f.code })));
  if (!ok && f.details.length) body.append(el("ul", {}, f.details.map((d) => el("li", { text: d }))));
  if (!ok && f.fix && f.fix.hint) {
    body.append(el("div", { class: "hint" }, el("code", { text: f.fix.hint }),
      el("button", { class: "btn small", text: "Chép", onclick: () => navigator.clipboard.writeText(f.fix.hint).then(() => toast("Đã chép")) })));
  }
  const action = !ok && f.fix && f.fix.action
    ? el("button", { class: "btn" + (f.severity === "ERROR" ? " primary" : ""), text: f.fix.label, onclick: (e) => applyFix(f, e.target) })
    : null;
  return el("li", { class: "finding " + f.severity }, el("span", { class: "sev", text: SEV[f.severity] }), body, action);
}

async function applyFix(f, btn) {
  btn.disabled = true;
  btn.textContent = "Đang sửa…";
  try {
    const r = await api("/api/fix?id=" + encodeURIComponent(f.id), "POST");
    toast(r.message, !r.ok);
  } catch (e) {
    toast(e.message, true);
  }
  await loadDoctor();
}

$("doctor-rescan").addEventListener("click", loadDoctor);

// ---- Services: đo nền để cột trái luôn đúng; bảng chỉ vẽ khi đang mở ----
let servicesTimer = null;
let lastServices = null;
const MODE_LABEL = { OFF: "Tắt", IMAGE: "Image", CODE: "Code" };

function health(s) {
  if (s.pending) return state("wait", s.pending.toLowerCase());
  if (s.error) return state("bad", "dừng bất ngờ");
  if (s.mode === "OFF") return state("idle", "tắt");
  switch (s.health) {
    case "UP": return state("ok", "khoẻ");
    case "DOWN": return state("bad", "không khoẻ");
    case "STARTING": return state("wait", "đang bật");
    default: return state("neutral", "đang chạy");
  }
}

async function pollServices(rescan = false) {
  clearTimeout(servicesTimer);
  let busy = false;
  try {
    const r = await api("/api/services" + (rescan ? "?rescan=1" : ""));
    lastServices = r;
    busy = r.busy;
    renderRail(r);
    if (current === "services") renderServices(r);
  } catch (e) {
    if (current === "services") toast(e.message, true);
  }
  const delay = busy ? 1000 : current === "services" ? 3000 : 6000;
  servicesTimer = setTimeout(() => { if (!document.hidden) pollServices(); }, delay);
}

function renderRail(r) {
  const running = r.services.filter((s) => s.mode !== "OFF").length;
  setCount("badge-services", `${running}/${r.services.length}`);
  $("engine").replaceChildren(r.dockerRunning ? state("ok", "Docker đang chạy") : state("bad", "Docker chưa chạy"));
  const row = (s) => el("li", {}, el("button", {
    class: s.mode === "OFF" ? "off" : "", title: `${s.name}: xem log`,
    onclick: () => { location.hash = "#logs"; showLogsOf(s.name); },
  }, health(s).firstChild, el("span", { class: "name", text: s.name }),
    el("span", { class: "how", text: s.mode === "OFF" ? "" : s.mode === "EXTERNAL" ? "ngoài" : s.mode.toLowerCase() })));
  const infra = r.services.filter((s) => s.infra), apps = r.services.filter((s) => !s.infra);
  $("roster").replaceChildren(
    infra.length ? el("li", { class: "group", text: "Hạ tầng" }) : null, ...infra.map(row),
    apps.length ? el("li", { class: "group", text: "Ứng dụng" }) : null, ...apps.map(row));
}

function renderServices(r) {
  const running = r.services.filter((s) => s.mode !== "OFF").length;
  $("services-meta").textContent = `${running} trên ${r.services.length} service đang chạy`
    + (r.warnings.length ? ` · ${r.warnings.length} cảnh báo phụ thuộc` : "");
  $("docker-off").hidden = r.dockerRunning;
  $("presets").replaceChildren(...r.presets.map((p) => el("button", {
    class: p.active ? "on" : "", text: p.label, disabled: r.busy || p.active,
    onclick: () => act(`/api/presets/apply?id=${encodeURIComponent(p.id)}`),
  })));
  $("warnings").replaceChildren(...r.warnings.map((w) => el("li", {}, w.message, el("span", { class: "via", text: "qua " + w.via }))));

  const row = (s) => {
    const seg = el("span", { class: "seg" }, ["OFF", "IMAGE", "CODE"].map((m) => el("button", {
      class: s.mode === m ? "on" : "",
      text: MODE_LABEL[m],
      title: m === "IMAGE" ? (s.image || "") : m === "CODE" && s.profile ? "profile " + s.profile : null,
      "aria-pressed": String(s.mode === m),
      disabled: s.mode === m || !!s.pending || (m === "IMAGE" && (!s.canImage || !r.dockerRunning)) || (m === "CODE" && !s.canCode)
        || s.mode === "EXTERNAL",
      onclick: () => act(`/api/services/mode?name=${encodeURIComponent(s.name)}&mode=${m}`),
    })));
    const running = s.mode !== "OFF";
    return el("tr", { class: running ? "" : "off" },
      el("td", { class: "key", text: s.name }),
      el("td", { class: "num port", text: s.port ?? "" }),
      el("td", {}, seg, s.mode === "EXTERNAL" ? el("span", { class: "ext", text: "chạy ngoài Bootdeck" }) : null),
      el("td", {}, health(s)),
      el("td", { class: "links" },
        s.links.map((l) => el("a", { href: l.url, target: "_blank", rel: "noopener", class: "link" + (running ? "" : " dim"),
          title: running ? l.url : l.url + " (service đang tắt)", text: l.label })),
        s.loggers ? el("button", { class: "textbtn", text: "Mức log", onclick: () => openLoggers(s.name) }) : null),
      el("td", { class: "detail" }, s.detail || "",
        s.pending ? el("span", { class: "pending", text: s.pending + "…" }) : null,
        s.error ? el("span", { class: "err", text: s.error }) : null));
  };
  const infra = r.services.filter((s) => s.infra), apps = r.services.filter((s) => !s.infra);
  const group = (title) => el("tr", {}, el("th", { colspan: 6, scope: "rowgroup", text: title }));
  $("service-rows").replaceChildren(
    ...(infra.length ? [group("Hạ tầng"), ...infra.map(row)] : []),
    ...(apps.length ? [group("Ứng dụng"), ...apps.map(row)] : []));
}

async function act(path) {
  try {
    const r = await api(path, "POST");
    toast(r.message);
  } catch (e) {
    toast(e.message, true);
  }
  pollServices();
}

$("services-rescan").addEventListener("click", () => pollServices(true));
document.addEventListener("visibilitychange", () => { if (!document.hidden) pollServices(); });

// ---- Mức log ----
let loggerService = null;
let loggerData = null;

async function openLoggers(service) {
  loggerService = service;
  $("loggers-title").textContent = "Mức log của " + service;
  $("loggers-via").textContent = "Đang đọc…";
  $("loggers-rows").replaceChildren();
  $("loggers").showModal();
  await reloadLoggers();
}

async function reloadLoggers() {
  try {
    loggerData = await api("/api/loggers?service=" + encodeURIComponent(loggerService));
    $("loggers-via").textContent = `${fmt(loggerData.loggers.length)} logger, đọc qua ${loggerData.via.toUpperCase()}`;
    $("loggers-level").replaceChildren(...loggerData.levels.map((l) => el("option", { value: l, text: l })),
      el("option", { value: "", text: "Bỏ mức riêng" }));
    $("loggers-level").value = "DEBUG";
    $("loggers-names").replaceChildren(...loggerData.loggers.filter((l) => !l.name.includes("$")).slice(0, 400)
      .map((l) => el("option", { value: l.name })));
    renderLoggers();
  } catch (e) {
    $("loggers-via").textContent = "";
    $("loggers-rows").replaceChildren(el("tr", {}, el("td", { colspan: 3, class: "err", text: e.message })));
  }
}

function renderLoggers() {
  if (!loggerData) return;
  const q = $("loggers-filter").value.trim().toLowerCase();
  const rows = loggerData.loggers.filter((l) => !q || l.name.toLowerCase().includes(q)).slice(0, 300);
  $("loggers-rows").replaceChildren(...rows.map((l) => {
    const sel = el("select", { "aria-label": "Mức riêng của " + l.name },
      el("option", { value: "", text: "—" }), loggerData.levels.map((v) => el("option", { value: v, text: v })));
    sel.value = l.configured || "";
    sel.addEventListener("change", () => setLogger(l.name, sel.value));
    return el("tr", { class: l.configured ? "set" : "" },
      el("td", { text: l.name }), el("td", { text: l.effective || "" }), el("td", {}, sel));
  }));
}

async function setLogger(name, level) {
  try {
    const r = await api(`/api/loggers?service=${encodeURIComponent(loggerService)}&logger=${encodeURIComponent(name)}&level=${level}`, "POST");
    toast(r.message);
    await reloadLoggers();
  } catch (e) {
    toast(e.message, true);
  }
}

$("loggers-apply").addEventListener("click", () => {
  const name = $("loggers-name").value.trim();
  if (name) setLogger(name, $("loggers-level").value);
});
$("loggers-filter").addEventListener("input", renderLoggers);

// ---- Logs ----
const MAX_LINES = 10000;
const MAX_DOM = 2000;
const LEVELS = { TRACE: 0, DEBUG: 1, INFO: 2, WARN: 3, ERROR: 4 };
const FRAME = /^\s+(at |\.\.\. \d+ (more|common frames omitted))/;
const logs = [];
const services = new Map();      // tên → { on, color }
const filter = { level: "", text: "", trace: "" };
let source = null;
let paused = false;
let clearedAfter = 0;
let liveFrames = new Map();      // service → nhóm dòng stack đang mở trong màn hình trực tiếp
let solo = null;                 // service đang được xem riêng: service mới xuất hiện sẽ bị ẩn

function startLogs() {
  if (source) return;
  source = new EventSource("/api/logs/stream?after=0");
  source.onmessage = (ev) => onLines(JSON.parse(ev.data));
  source.onerror = () => { $("log-status").textContent = "Mất kết nối với Bootdeck, đang thử lại…"; };
  source.onopen = () => updateLogStatus();
}

function colorFor(name) {
  let h = 0;
  for (const c of name) h = (h * 31 + c.charCodeAt(0)) >>> 0;
  return "svc-" + (h % 8);
}

function serviceEntry(name) {
  if (!services.has(name)) services.set(name, { on: !solo || solo === name, color: colorFor(name) });
  return services.get(name);
}

let errorPoll = null;
function onLines(lines) {
  let newService = false;
  let sawError = false;
  for (const l of lines) {
    logs.push(l);
    if (l.level === "ERROR") sawError = true;
    if (!services.has(l.service)) { serviceEntry(l.service); newService = true; }
  }
  if (logs.length > MAX_LINES) logs.splice(0, logs.length - MAX_LINES);
  if (newService) renderServiceChips();
  if (sawError && !errorPoll) errorPoll = setTimeout(() => { errorPoll = null; loadErrors(); }, 1500);
  if (paused) return;
  const view = $("log-view");
  const atBottom = view.scrollHeight - view.scrollTop - view.clientHeight < 40;
  appendLines(view, lines.filter(matches), liveFrames);
  while (view.childElementCount > MAX_DOM) view.firstElementChild.remove();
  if (atBottom) view.scrollTop = view.scrollHeight;
  updateLogStatus();
}

/** Thêm dòng vào màn hình; các dòng "at ..." của stack trace gom thành một nhóm thu gọn ngay sau dòng exception. */
function appendLines(view, lines, frames) {
  for (const l of lines) {
    if (FRAME.test(l.text)) {
      let g = frames.get(l.service);
      if (!g || (!g.isConnected && view.isConnected)) {
        g = stackGroup();
        frames.set(l.service, g);
        view.append(g);
      }
      const list = g.querySelector(".frames");
      list.append(lineEl(l));
      g.querySelector(".toggle").textContent = `${g.classList.contains("open") ? "▾" : "▸"} ${list.childElementCount} dòng stack`;
      continue;
    }
    frames.delete(l.service);
    view.append(lineEl(l));
  }
}

function stackGroup() {
  const g = el("div", { class: "stack" });
  const toggle = el("button", { class: "toggle", text: "▸ 0 dòng stack", "aria-expanded": "false" });
  toggle.addEventListener("click", () => {
    const open = g.classList.toggle("open");
    toggle.setAttribute("aria-expanded", String(open));
    toggle.textContent = toggle.textContent.replace(/^[▸▾]/, open ? "▾" : "▸");
  });
  g.append(toggle, el("div", { class: "frames" }));
  return g;
}

function matches(l) {
  if (l.seq <= clearedAfter) return false;
  const s = services.get(l.service);
  if (s && !s.on) return false;
  if (filter.level && (LEVELS[l.level] ?? 2) < LEVELS[filter.level]) return false;
  if (filter.trace && l.traceId !== filter.trace) return false;
  if (filter.text && !l.text.toLowerCase().includes(filter.text)) return false;
  return true;
}

function lineEl(l) {
  const d = new Date(l.time);
  const time = timeOf(l.time) + "." + String(d.getMilliseconds()).padStart(3, "0");
  const msg = el("span", { class: "m" });
  const at = l.traceId ? l.text.toLowerCase().indexOf(l.traceId) : -1;
  if (at >= 0) {
    msg.append(l.text.slice(0, at),
      el("span", { class: "tid", title: "Chỉ xem các dòng của trace này", text: l.text.slice(at, at + l.traceId.length), onclick: () => setTrace(l.traceId) }),
      l.text.slice(at + l.traceId.length));
  } else {
    msg.textContent = l.text;
  }
  const old = new Date().toDateString() !== d.toDateString();
  return el("div", { class: `ll lv-${l.level || "NONE"} src-${l.source}`, title: old ? d.toLocaleString("vi-VN") : null },
    el("span", { class: "t", text: time }),
    el("span", { class: "s " + (services.get(l.service)?.color || ""), text: l.service, title: l.service + " · " + l.source }),
    el("span", { class: "l", text: l.level }),
    msg);
}

function rerender() {
  const view = $("log-view");
  const shown = [];
  for (let i = logs.length - 1; i >= 0 && shown.length < MAX_DOM; i--) if (matches(logs[i])) shown.push(logs[i]);
  const frag = document.createDocumentFragment();
  appendLines(frag, shown.reverse(), new Map());
  view.replaceChildren(frag);
  liveFrames = new Map();
  view.scrollTop = view.scrollHeight;
  updateLogStatus();
}

function updateLogStatus() {
  if (!source) return;
  const hidden = [...services.values()].filter((s) => !s.on).length;
  $("log-status").textContent = `${fmt(logs.length)} dòng trong bộ nhớ`
    + (hidden ? ` · ẩn ${hidden} service` : "") + (paused ? " · đang tạm dừng" : "");
}

function renderServiceChips() {
  const names = [...services.keys()].sort();
  $("log-services").replaceChildren(...names.map((n) => {
    const s = services.get(n);
    return el("button", {
      class: "chip " + s.color + (s.on ? "" : " off"), text: n, "aria-pressed": String(s.on),
      title: "Bấm để ẩn hoặc hiện. Bấm đúp để chỉ xem service này.",
      onclick: () => { solo = null; s.on = !s.on; renderServiceChips(); rerender(); },
      ondblclick: () => { onlyService(n); rerender(); },
    });
  }));
}

function onlyService(name) {
  solo = name;
  serviceEntry(name);
  for (const [k, v] of services) v.on = k === name;
  renderServiceChips();
}

function showLogsOf(name) {
  onlyService(name);
  rerender();
}

function setTrace(id) {
  filter.trace = id;
  const chip = $("log-trace");
  chip.hidden = !id;
  chip.textContent = id ? "trace " + id.slice(0, 12) + "…  ×" : "";
  chip.title = id ? "Bỏ lọc theo trace " + id : "";
  rerender();
}

$("log-trace").addEventListener("click", () => setTrace(""));
$("log-level").addEventListener("change", (e) => { filter.level = e.target.value; rerender(); });
let textTimer;
$("log-text").addEventListener("input", (e) => {
  clearTimeout(textTimer);
  textTimer = setTimeout(() => { filter.text = e.target.value.trim().toLowerCase(); rerender(); }, 200);
});
$("log-pause").addEventListener("click", (e) => {
  paused = !paused;
  e.target.textContent = paused ? "Tiếp tục" : "Tạm dừng";
  if (!paused) rerender();
  updateLogStatus();
});
$("log-clear").addEventListener("click", () => {
  clearedAfter = logs.length ? logs[logs.length - 1].seq : 0;
  rerender();
});

// Xuất: các dòng khớp bộ lọc hiện tại, trong khoảng thời gian đã chọn
$("log-export").addEventListener("click", (e) => {
  const range = $("log-export-range").value;
  let from = 0;
  if (range === "today") { const d = new Date(); d.setHours(0, 0, 0, 0); from = d.getTime(); }
  else if (range !== "0") from = Date.now() - Number(range);
  const on = [...services].filter(([, v]) => v.on).map(([k]) => k);
  const params = new URLSearchParams({ from, level: filter.level, text: filter.text, trace: filter.trace });
  if (on.length && on.length < services.size) params.set("services", on.join(","));
  e.currentTarget.href = "/api/logs/export?" + params;
});

// ---- Lỗi gom theo loại ----
let errorsOpen = false;

$("log-errors").addEventListener("click", (e) => {
  errorsOpen = !errorsOpen;
  $("error-panel").hidden = !errorsOpen;
  e.currentTarget.setAttribute("aria-expanded", String(errorsOpen));
  if (errorsOpen) loadErrors();
});
$("errors-reset").addEventListener("click", async () => {
  await api("/api/errors/clear", "POST").catch((e) => toast(e.message, true));
  loadErrors();
});

async function loadErrors() {
  let r;
  try {
    r = await api("/api/errors");
  } catch (e) {
    return;
  }
  const total = r.groups.reduce((n, g) => n + g.count, 0);
  $("log-errors-count").textContent = total ? fmt(total) : "";
  $("log-errors-count").classList.toggle("hot", total > 0);
  setCount("badge-logs", total ? fmt(total) : "", total > 0);
  if (!errorsOpen) return;
  if (!r.groups.length) {
    $("error-rows").replaceChildren(el("li", { class: "none", text: "Chưa gặp lỗi nào." }));
    return;
  }
  $("error-rows").replaceChildren(...r.groups.map((g) => el("li", {
    title: g.name, tabindex: "0",
    onclick: () => focusError(g),
    onkeydown: (e) => { if (e.key === "Enter") focusError(g); },
  },
    el("div", { class: "what" }, el("span", { class: "name", text: g.name.split(".").pop() }),
      el("span", { class: "count", text: fmt(g.count) + " lần" })),
    el("div", { class: "where" }, el("span", { class: services.get(g.service)?.color || "", text: g.service }),
      ` · ${g.kind === "exception" ? "exception" : "dòng ERROR"} · gần nhất ${timeOf(g.lastTime, true)}`),
    el("div", { class: "why", text: g.rootCause || g.message }))));
}

function focusError(g) {
  onlyService(g.service);
  $("log-text").value = g.kind === "exception" ? g.name : g.message.slice(0, 60);
  filter.text = $("log-text").value.toLowerCase();
  $("log-level").value = "";
  filter.level = "";
  rerender();
}

// ---- Kafka ----
let kafkaLoaded = false;
let kafkaTopic = null;

async function loadKafka() {
  kafkaLoaded = true;
  const btn = $("kafka-refresh");
  btn.disabled = true;
  $("kafka-meta").textContent = "Đang đọc từ Kafka, mất vài giây…";
  try {
    renderKafka(await api("/api/kafka"));
  } catch (e) {
    $("kafka-meta").textContent = "";
    $("kafka-body").replaceChildren(el("p", { class: "alert", text: e.message }));
  } finally {
    btn.disabled = false;
  }
}

function renderKafka(r) {
  if (!r.running) {
    $("kafka-meta").textContent = "";
    setCount("badge-kafka", "");
    $("kafka-body").replaceChildren(el("p", { class: "alert", text: `Kafka (${r.service}) chưa chạy. Bật nó ở màn Services.` }));
    return;
  }
  const lag = r.groups.reduce((n, g) => n + g.lag, 0);
  setCount("badge-kafka", lag ? fmt(lag) : "");
  $("kafka-meta").textContent = `${r.topics.length} topic · ${r.groups.length} consumer group · broker ${r.bootstrap}`
    + ` trong container ${r.container} · đọc lúc ${timeOf(Date.now())}`;
  const topics = el("table", { class: "ledger" },
    el("thead", {}, el("tr", {}, el("th", { scope: "col", text: "Topic" }), el("th", { scope: "col", class: "num", text: "Partition" }),
      el("th", { scope: "col", class: "num", text: "Số message" }))),
    el("tbody", {}, r.topics.length ? r.topics.map((t) => el("tr", {
      class: "clickable" + (t.name === kafkaTopic ? " selected" : ""), "data-topic": t.name, tabindex: "0",
      title: "Xem message mới nhất", onclick: () => loadMessages(t.name),
      onkeydown: (e) => { if (e.key === "Enter") loadMessages(t.name); },
    }, el("td", { class: "key mono", text: t.name }), el("td", { class: "num", text: t.partitions }),
      el("td", { class: "num", text: fmt(t.messages) })))
      : el("tr", {}, el("td", { colspan: 3, class: "empty", text: "Chưa có topic nào." }))));
  const groups = el("table", { class: "ledger" },
    el("thead", {}, el("tr", {}, el("th", { scope: "col", text: "Consumer group" }), el("th", { scope: "col", text: "Trạng thái" }),
      el("th", { scope: "col", class: "num", text: "Lag" }))),
    el("tbody", {}, r.groups.length ? r.groups.map((g) => el("tr", {},
      el("td", {}, el("div", { class: "key mono", text: g.group }),
        el("div", { class: "per-topic" }, Object.entries(g.topics).map(([t, n]) => el("div", { text: `${t}: ${fmt(n)}` })))),
      el("td", {}, g.active ? state("ok", "đang đọc") : state("idle", "không có consumer")),
      el("td", { class: "num" + (g.lag > 0 ? " lag-hot" : ""), text: fmt(g.lag) })))
      : el("tr", {}, el("td", { colspan: 3, class: "empty", text: "Chưa có consumer group nào." }))));
  $("kafka-body").replaceChildren(
    el("div", { class: "cols" }, el("div", {}, el("h2", { text: "Topic" }), topics),
      el("div", {}, el("h2", { text: "Consumer group" }), groups)),
    el("div", { id: "kafka-messages", class: "messages" }));
  if (kafkaTopic) loadMessages(kafkaTopic);
}

async function loadMessages(topic) {
  kafkaTopic = topic;
  document.querySelectorAll("#kafka-body tr[data-topic]").forEach((tr) => tr.classList.toggle("selected", tr.dataset.topic === topic));
  const box = $("kafka-messages");
  const title = (n) => el("h2", {}, "Message mới nhất trong ", el("span", { class: "mono", text: topic }), n != null ? ` (${n})` : "");
  box.replaceChildren(title(), el("p", { class: "sub", text: "Đang đọc…" }));
  try {
    const r = await api("/api/kafka/messages?limit=30&topic=" + encodeURIComponent(topic));
    if (!r.messages.length) {
      box.replaceChildren(title(), el("p", { class: "empty", text: "Topic này đang trống." }));
      return;
    }
    box.replaceChildren(title(r.messages.length), ...r.messages.map((m) => {
      let value = m.value;
      try { value = JSON.stringify(JSON.parse(m.value), null, 2); } catch (_) { /* không phải JSON */ }
      return el("details", { class: "msg" },
        el("summary", {},
          el("span", { class: "when", text: m.timestamp > 0 ? timeOf(m.timestamp, true) : "không có giờ" }),
          el("span", { class: "pos", text: `p${m.partition} · offset ${m.offset}` }),
          el("span", { class: "key", text: m.key ?? "" }),
          el("span", { class: "preview", text: m.value.slice(0, 200) })),
        el("pre", { text: value }));
    }));
  } catch (e) {
    box.replaceChildren(title(), el("p", { class: "alert", text: e.message }));
  }
}

$("kafka-refresh").addEventListener("click", loadKafka);

// ---- Migration ----
let migrationsLoaded = false;
const MIG_STATUS = {
  ok: ["ok", "đã chạy hết"], pending: ["wait", "còn migration chưa chạy"], problem: ["bad", "có vấn đề"],
  warn: ["wait", "lệch với mã nguồn"], off: ["idle", "database đang tắt"], unknown: ["idle", "không xem được"], error: ["bad", "lỗi khi đọc"],
};
const MIG_GROUPS = {
  failed: ["Chạy lỗi", "Flyway sẽ không chạy tiếp cho tới khi sửa (flyway repair hoặc sửa tay bảng lịch sử)."],
  modified: ["Đã chạy nhưng file bị sửa", "Flyway sẽ báo lỗi validate khi khởi động. Đừng sửa migration đã chạy, hãy tạo migration mới."],
  pending: ["Chưa chạy", "Sẽ chạy lần tới service khởi động."],
  outOfOrder: ["Chưa chạy, phiên bản thấp hơn bản đã chạy", "Flyway mặc định báo lỗi. Cần spring.flyway.out-of-order=true hoặc đổi số phiên bản."],
  repeatablePending: ["Migration lặp lại (R__) mới hoặc đã sửa", "Sẽ chạy lại lần tới service khởi động."],
  missing: ["Có trong database nhưng không còn trong mã", "Thường do database đang theo một nhánh khác. Flyway mặc định báo lỗi validate."],
};

async function loadMigrations() {
  migrationsLoaded = true;
  const btn = $("migrations-refresh");
  btn.disabled = true;
  if (current === "migrations") $("migrations-body").replaceChildren(el("p", { class: "sub", text: "Đang đọc bảng lịch sử…" }));
  try {
    const r = await api("/api/migrations");
    const bad = r.projects.filter((p) => ["problem", "error"].includes(p.status)).length;
    const todo = r.projects.filter((p) => ["pending", "warn"].includes(p.status)).length;
    setCount("badge-migrations", (bad + todo) || "", bad > 0);
    $("migrations-body").replaceChildren(...r.projects.map(migrationBlock));
  } catch (e) {
    $("migrations-body").replaceChildren(el("p", { class: "alert", text: e.message }));
  } finally {
    btn.disabled = false;
  }
}

function migrationBlock(p) {
  const [kind, label] = MIG_STATUS[p.status] || ["neutral", p.status];
  const fact = (value, word) => value != null ? el("span", {}, el("b", { text: fmt(value) }), " " + word) : null;
  const block = el("section", { class: "project" },
    el("div", { class: "project-head" }, el("h2", { text: p.project }), el("span", { class: "tool", text: p.tool }), state(kind, label)),
    el("div", { class: "facts" },
      fact(p.localCount, "trong mã"), fact(p.appliedCount, "đã chạy"),
      p.latest ? el("span", {}, "mới nhất: ", el("b", { text: p.latest })) : null,
      p.database ? el("span", { class: "mono", text: p.database }) : null),
    p.message ? el("p", { class: "sub", text: p.message }) : null);
  for (const [key, [title, help]] of Object.entries(MIG_GROUPS)) {
    const rows = p.groups?.[key];
    if (!rows || !rows.length) continue;
    block.append(el("div", { class: "mig-group " + key },
      el("h3", { text: `${title} (${rows.length})` }), el("p", { text: help }),
      el("ul", {}, rows.map((m) => el("li", {}, `${m.version ? "V" + m.version + " " : ""}${m.description}`,
        el("span", { class: "file", text: m.script + (m.note ? " · " + m.note : "") }))))));
  }
  if (p.applied?.length) {
    block.append(el("details", { class: "history" }, el("summary", { text: `Lịch sử đã chạy (${p.applied.length})` }),
      el("ul", {}, p.applied.map((a) => el("li", { class: a.success ? "" : "err" },
        `${a.version ? "V" + a.version : "R"} ${a.description}`, el("span", { class: "when", text: a.installedOn }))))));
  }
  return block;
}

$("migrations-refresh").addEventListener("click", loadMigrations);

// ---- khởi động ----
api("/api/info").then((i) => {
  const name = i.root.split(/[\\/]/).filter(Boolean).pop();
  $("ws-name").textContent = name;
  $("root").textContent = i.root;
  $("root").title = i.root;
  document.title = name + " · Bootdeck";
  document.querySelector("[data-tab=kafka]").hidden = !i.kafka;
  document.querySelector("[data-tab=migrations]").hidden = !i.migrations;
  showTab();
  if (!doctorLoaded) loadDoctor();
  if (i.migrations && !migrationsLoaded) loadMigrations();
}).catch((e) => { toast(e.message, true); showTab(); });
pollServices();
loadErrors();
