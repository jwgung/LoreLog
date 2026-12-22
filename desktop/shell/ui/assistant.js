"use strict";
// The main window's screens, bundled in the desktop app (Tauri webview): the day's records (timeline.js), to-dos and
// questions, one at a time by the address's hash. They are the phone app's screens, NOT served to browsers — it lives in the app and talks to the server's API over the network.
// The server address and token come from the app's config (via Tauri commands), not a login form in the page.
const $ = (id) => document.getElementById(id);
const invoke = window.__TAURI__?.core?.invoke;

let API_BASE = "";     // the server's base URL; API calls are made absolute with it
let token = "";
let wrong = null;      // the summary sentence the user is correcting
let busy = false;
let askOpen = false;   // the structure question (#63) is the last line: the next message answers it
const ASK_SHOWN = "lorelog.askShown";
const ASK_HINT = "오늘 일이나 기록에 대해 질문";

// The diary day rolls over at 04:00 (same as the phone app).
function diaryDay() {
  const d = new Date(Date.now() - 4 * 3600 * 1000);
  const p = (n) => String(n).padStart(2, "0");
  return `${d.getFullYear()}-${p(d.getMonth() + 1)}-${p(d.getDate())}`;
}

class Unauthorized extends Error {}
class NotConfigured extends Error {}
async function api(path, body) {
  if (!API_BASE || !token) throw new NotConfigured();
  const res = await fetch(API_BASE + path, {
    method: body === undefined ? "GET" : "POST",
    headers: { Authorization: `Bearer ${token}`, ...(body === undefined ? {} : { "Content-Type": "application/json" }) },
    body: body === undefined ? undefined : JSON.stringify(body),
  });
  if (res.status === 401) throw new Unauthorized();
  let data = {};
  try { data = await res.json(); } catch { /* empty body */ }
  return { status: res.status, data };
}

function el(tag, cls, text) {
  const e = document.createElement(tag);
  if (cls) e.className = cls;
  if (text !== undefined) e.textContent = text;
  return e;
}

// ---------- first run: where the vault lives ----------
function showChoose(msg = "") {
  $("app").hidden = true;
  $("setup").hidden = true;
  $("choose").hidden = false;
  $("chooseError").textContent = msg;
}
async function choose(mode) {
  $("chooseError").textContent = mode === "host" ? "서버를 시작하는 중…" : "";
  try {
    await invoke("choose_mode", { mode });
    $("choose").hidden = true;
    await boot();
  } catch (e) {
    $("chooseError").textContent = String(e);
  }
}
$("chooseHost").addEventListener("click", () => choose("host"));
$("chooseConnect").addEventListener("click", () => choose("connect"));

// ---------- first-run setup (server address + token) ----------
function showSetup(msg = "") {
  $("app").hidden = true;
  $("setup").hidden = false;
  $("setupError").textContent = msg;
  $("urlInput").focus();
}
$("setupForm").addEventListener("submit", async (ev) => {
  ev.preventDefault();
  const url = $("urlInput").value.trim();
  const tok = $("tokenInput").value.trim();
  try {
    await invoke("save_settings", { url, token: tok || null });
    $("tokenInput").value = "";
    await boot();
  } catch (e) {
    $("setupError").textContent = String(e);
  }
});

// ---------- chat ----------
function bubble(role, text, fixed) {
  const m = el("div", `msg ${role}`);
  if (fixed) m.append(el("span", "fixed", fixed));
  m.append(document.createTextNode(text));
  $("thread").append(m);
  scrollDown();
  return m;
}
function scrollDown() { const t = $("thread"); t.scrollTop = t.scrollHeight; }

// The records the answer quoted (#64), as one small line under it: day, kind and title, three at most.
function shortDay(d) {
  const p = String(d || "").split("-");
  if (p.length !== 3) return String(d || "");
  const md = `${Number(p[1])}/${Number(p[2])}`;
  return p[0] === String(new Date().getFullYear()) ? md : `${p[0]}/${md}`;
}
function sourcesLine(after, sources) {
  if (!Array.isArray(sources) || !sources.length) return;
  const shown = sources.slice(0, 3).map((s) => {
    const t = String(s.title || "");
    const title = t.length > 30 ? t.slice(0, 30) + "…" : t;
    return [shortDay(s.day), String(s.kind || ""), title ? `「${title}」` : ""].filter(Boolean).join(" ");
  });
  const more = sources.length - shown.length;
  after.after(el("div", "sources", `출처 · ${shown.join(" · ")}${more > 0 ? ` 외 ${more}건` : ""}`));
}

function renderSummary(draft) {
  const box = el("div", "summary box");
  box.append(el("h2", "", "하루 요약"));
  const ul = el("ul");
  for (const s of draft.summary || []) {
    const b = el("button", "", s);
    b.type = "button";
    b.setAttribute("aria-pressed", "false");
    b.addEventListener("click", () => {
      const on = b.getAttribute("aria-pressed") !== "true";
      ul.querySelectorAll("button").forEach((x) => x.setAttribute("aria-pressed", "false"));
      b.setAttribute("aria-pressed", String(on));
      setWrong(on ? s : null);
    });
    const li = el("li");
    li.append(b);
    ul.append(li);
  }
  box.append(ul, el("p", "hint", "틀린 문장이 있으면 눌러서 맞는 내용을 알려 주세요. 가만히 두면 맞는 것으로 알아요."));
  return box;
}

function setWrong(s) {
  wrong = s;
  $("wrongChip").hidden = !s;
  $("wrongText").textContent = s ? `이 문장이 틀렸어요: ${s}` : "";
  $("input").placeholder = s ? "맞는 내용을 알려 주세요" : ASK_HINT;
  if (s) $("input").focus();
}
$("wrongClear").addEventListener("click", () => {
  document.querySelectorAll(".summary button").forEach((x) => x.setAttribute("aria-pressed", "false"));
  setWrong(null);
});

// A day's summary, asked once a day for both the records and the questions screen: { draft } or { error }. The server
// may have to make it first, which can take a minute or two.
const drafts = new Map();
function draftOf(day) {
  if (!drafts.has(day)) {
    const p = readDraft(day);
    drafts.set(day, p);
    p.then((r) => r.error && drafts.delete(day), () => drafts.delete(day));   // ask again next time
  }
  return drafts.get(day);
}
async function readDraft(day) {
  for (let i = 0; i < 60; i++) {
    const r = await api(`/diary/${day}`);
    if (r.status === 200) return { draft: r.data };
    if (r.status !== 202) return { error: String(r.data.error || r.status) };
    await new Promise((ok) => setTimeout(ok, 3000));
  }
  return { error: "요약이 오래 걸립니다. 잠시 뒤에 다시 시도하세요." };
}

async function loadChat() {
  try { await fillChat(diaryDay()); }
  catch (e) {
    const wait = $("thread").querySelector(".msg.pending");
    if (wait) { wait.classList.remove("pending"); wait.textContent = "서버에 연결하지 못했어요."; }
    throw e;
  }
}
async function fillChat(day) {
  $("dayLabel").textContent = new Date(day + "T00:00").toLocaleDateString("ko-KR", { month: "long", day: "numeric", weekday: "short" });
  $("thread").replaceChildren();
  const pending = bubble("assistant", "하루 요약을 만들고 있어요…");
  pending.classList.add("pending");
  // what was said today is there at once, without waiting for the summary
  const hist = (await api(`/diary/${day}/chat`)).data.messages || [];
  for (const m of hist) {
    const b = bubble(m.role, m.text, m.wrong);
    if (m.role === "assistant") sourcesLine(b, m.sources);   // what an answer quoted, kept with it
  }
  const { draft, error } = await draftOf(day);
  if (!draft) { pending.classList.remove("pending"); pending.textContent = `하루 요약을 만들지 못했어요. (${error})`; return; }
  pending.replaceWith(renderSummary(draft));
  const spoken = hist.length || $("thread").querySelector(".msg.user");
  // the structure question not answered yet (#63), shown once: the day's question then waits
  const ask = typeof draft.ask === "string" && draft.ask && localStorage.getItem(ASK_SHOWN) !== draft.ask ? draft.ask : "";
  if (!spoken && draft.question && !ask) bubble("assistant", draft.question);
  if (ask) {
    bubble("assistant", ask);
    localStorage.setItem(ASK_SHOWN, ask);
    askOpen = true;
  }
}

async function send(text) {
  if (busy) return;
  busy = true;
  $("send").disabled = true;
  const w = wrong;
  bubble("user", text, w);
  const wait = bubble("assistant", "…");
  wait.classList.add("pending");
  document.querySelectorAll(".summary button").forEach((x) => x.setAttribute("aria-pressed", "false"));
  setWrong(null);
  // the first message after the structure question answers it (#63), unless it corrects a sentence
  const about = !w && askOpen ? { about: "ask" } : {};
  askOpen = false;
  try {
    const r = await api(`/diary/${diaryDay()}/chat`, { message: text, ...(w ? { wrong: w } : about) });
    wait.classList.remove("pending");
    wait.textContent = r.status === 200 ? r.data.reply : "답을 받지 못했어요. 말씀하신 내용은 저장됐어요.";
    if (r.status === 200 && r.data.changed) wait.after(el("div", "sources", String(r.data.changed)));
    if (r.status === 200) sourcesLine(wait, r.data.sources);
  } catch (e) {
    if (e instanceof Unauthorized) return showSetup("토큰이 맞지 않거나 바뀌었어요. 다시 넣어 주세요.");
    wait.classList.remove("pending");
    wait.textContent = "서버에 연결하지 못했어요.";
  } finally {
    busy = false;
    $("send").disabled = false;
    scrollDown();
  }
}
$("composer").addEventListener("submit", (ev) => {
  ev.preventDefault();
  const text = $("input").value.trim();
  if (!text) return;
  $("input").value = "";
  autosize();
  send(text);
});
$("input").addEventListener("keydown", (ev) => {
  if (ev.key === "Enter" && !ev.shiftKey && !ev.isComposing) { ev.preventDefault(); $("composer").requestSubmit(); }
});
$("quickAsk").addEventListener("submit", (ev) => {
  ev.preventDefault();
  const text = $("quickText").value.trim();
  if (!text || busy) return;
  $("quickText").value = "";
  location.hash = "#ask";
  send(text);
});
function autosize() { const i = $("input"); i.style.height = "auto"; i.style.height = Math.min(i.scrollHeight, 160) + "px"; }
$("input").addEventListener("input", autosize);

// ---------- dictation: record, convert to 16 kHz mono wav, let the server transcribe ----------
const ICON_MIC = $("mic").innerHTML;
const ICON_STOP = '<svg viewBox="0 0 24 24"><rect x="6" y="6" width="12" height="12" rx="2"/></svg>';
const MAX_RECORD_MS = 8 * 60 * 1000;   // 8 minutes of 16 kHz mono 16-bit is about 15 MB; the server accepts 20 MB
let rec = null;

function encodeWav(samples, rate) {
  const buf = new ArrayBuffer(44 + samples.length * 2);
  const v = new DataView(buf);
  const str = (o, t) => [...t].forEach((c, i) => v.setUint8(o + i, c.charCodeAt(0)));
  str(0, "RIFF"); v.setUint32(4, 36 + samples.length * 2, true); str(8, "WAVEfmt ");
  v.setUint32(16, 16, true); v.setUint16(20, 1, true); v.setUint16(22, 1, true);
  v.setUint32(24, rate, true); v.setUint32(28, rate * 2, true); v.setUint16(32, 2, true); v.setUint16(34, 16, true);
  str(36, "data"); v.setUint32(40, samples.length * 2, true);
  samples.forEach((x, i) => v.setInt16(44 + i * 2, Math.max(-1, Math.min(1, x)) * 0x7fff, true));
  return new Blob([buf], { type: "audio/wav" });
}
async function toWav(blob) {
  const ctx = new AudioContext();
  const decoded = await ctx.decodeAudioData(await blob.arrayBuffer());
  ctx.close();
  const off = new OfflineAudioContext(1, Math.ceil(decoded.duration * 16000), 16000);
  const src = off.createBufferSource();
  src.buffer = decoded;
  src.connect(off.destination);
  src.start();
  return encodeWav((await off.startRendering()).getChannelData(0), 16000);
}
function micState(state) {   // idle | rec | work
  const m = $("mic");
  m.classList.toggle("rec", state === "rec");
  m.disabled = state === "work";
  m.innerHTML = state === "rec" ? ICON_STOP : ICON_MIC;
  m.title = state === "rec" ? "끝내기" : "말하기";
  m.setAttribute("aria-label", m.title);
  if (state === "work") $("input").placeholder = "받아 적는 중…";
  else if (!wrong) $("input").placeholder = ASK_HINT;
}
async function startRecording() {
  if (!navigator.mediaDevices?.getUserMedia) { $("input").placeholder = "마이크를 쓸 수 없어요"; return; }
  let stream;
  try { stream = await navigator.mediaDevices.getUserMedia({ audio: true }); }
  catch { $("input").placeholder = "마이크 권한이 필요해요"; return; }
  const chunks = [];
  const mr = new MediaRecorder(stream);
  mr.ondataavailable = (e) => e.data.size && chunks.push(e.data);
  mr.onstop = async () => {
    stream.getTracks().forEach((t) => t.stop());
    clearTimeout(rec?.timer);
    rec = null;
    micState("work");
    let note = "";   // shown in the input after the mic returns to idle (idle resets the placeholder)
    try {
      const wav = await toWav(new Blob(chunks, { type: mr.mimeType }));
      const res = await fetch(API_BASE + "/transcribe", { method: "POST", headers: { Authorization: `Bearer ${token}` }, body: wav });
      if (res.status === 401) return showSetup("연결이 끊겼어요. 토큰을 다시 넣어 주세요.");
      const { text = "" } = await res.json().catch(() => ({}));
      if (text) { const i = $("input"); i.value = (i.value ? i.value + " " : "") + text; autosize(); i.focus(); }
      else note = "잘 들리지 않았어요. 다시 말해 주세요";
    } catch { note = "받아 적지 못했어요"; }
    finally { micState("idle"); if (note) $("input").placeholder = note; }
  };
  mr.start();
  rec = { mr, timer: setTimeout(() => mr.state === "recording" && mr.stop(), MAX_RECORD_MS) };
  micState("rec");
}
$("mic").addEventListener("click", () => (rec ? rec.mr.stop() : startRecording()));

// ---------- to-dos ----------
const ICON_CHECK = '<svg viewBox="0 0 24 24"><path d="M20 6 9 17l-5-5"/></svg>';
const ICON_X = '<svg viewBox="0 0 24 24"><path d="M18 6 6 18"/><path d="m6 6 12 12"/></svg>';
function iconButton(svg, label, onClick) {
  const b = el("button", "icon");
  b.type = "button";
  b.title = label;
  b.setAttribute("aria-label", label);
  b.innerHTML = svg;   // constant markup defined above, never user text
  b.addEventListener("click", onClick);
  return b;
}
async function actTodo(id, action) { await api(`/todos/${id}`, { action }); await loadTodos(false); }

// Where it was found and when it is due; a due day that is today or past stands out.
function metaLine(t) {
  const meta = [t.source, t.due].filter(Boolean).join(" · ");
  const late = /^\d{4}-\d{2}-\d{2}$/.test(t.due || "") && t.due <= new Date().toLocaleDateString("sv-SE");
  return meta ? el("div", late ? "src late" : "src", meta) : "";
}
function textButton(cls, label, onClick) {
  const b = el("button", cls, label);
  b.type = "button";
  b.addEventListener("click", onClick);
  return b;
}

// A proposal the assistant found in the records: the user takes it (it becomes a to-do) or dismisses it.
function proposedRow(t) {
  const li = el("li", "todo proposed");
  const body = el("div", "t", t.title);
  body.append(metaLine(t));
  const acts = el("div", "acts");
  acts.append(textButton("btn", "추가", () => actTodo(t.id, "accept")), textButton("btn secondary", "제외", () => actTodo(t.id, "dismiss")));
  li.append(body, acts);
  return li;
}

function todoRow(t, done) {
  const li = el("li", `todo${done ? " done" : ""}`);
  const body = el("div", "t");
  body.append(el(done ? "s" : "span", "", t.title));
  if (!done) {
    body.append(metaLine(t));
    const check = iconButton(`<span>${ICON_CHECK}</span>`, "완료", () => actTodo(t.id, "done"));
    check.className = "icon check";
    li.append(check, body, iconButton(ICON_X, "삭제", () => actTodo(t.id, "dismiss")));
  } else {
    if (t.auto) body.append(el("div", "auto", "답장을 보내서 자동으로 완료됨"));
    li.append(body, textButton("btn text", "다시 열기", () => actTodo(t.id, "reopen")));
  }
  return li;
}

let todoTimer = null;
async function loadTodos(extract) {
  if (extract) api("/todos/extract", {}).catch(() => {});
  const { data } = await api("/todos");
  const proposed = data.proposed || [];
  $("todoProposed").replaceChildren(...proposed.map(proposedRow));
  $("proposedBox").hidden = proposed.length === 0;
  $("todoOpen").replaceChildren(...(data.open || []).map((t) => todoRow(t, false)));
  $("todoDone").replaceChildren(...(data.done || []).map((t) => todoRow(t, true)));
  const n = (data.open || []).length + proposed.length;
  Nav.todos(n);
  $("todoNone").textContent = "할 일이 없습니다.";
  $("todoNone").hidden = n > 0 || !!data.extracting;
  $("extracting").hidden = !data.extracting;
  clearTimeout(todoTimer);
  if (data.extracting) todoTimer = setTimeout(() => loadTodos(false), 4000);
}
$("todoAdd").addEventListener("submit", async (ev) => {
  ev.preventDefault();
  const text = $("todoText").value.trim();
  if (!text) return;
  $("todoText").value = "";
  await api("/todos", { text });
  await loadTodos(false);
});

// ---------- which screen ----------
function view() {
  const v = ["records", "todos", "ask"].find((x) => location.hash === "#" + x) || "records";
  $("views").dataset.view = v;
  Nav.select(v);
  if (v === "ask") { scrollDown(); $("input").focus(); }
}
window.addEventListener("hashchange", view);

// ---------- start ----------
function onError(e) {
  if (e instanceof Unauthorized) showSetup("토큰이 맞지 않거나 바뀌었어요.");
  else if (e instanceof NotConfigured) showSetup();
  else console.error(e);
}
async function start() {
  $("setup").hidden = true;
  $("app").hidden = false;
  // a question to ask, from the schedule (#62): put in the input, not sent
  const ask = new URLSearchParams(location.search).get("ask");
  if (ask) {
    $("input").value = ask.slice(0, 500);
    autosize();
    $("input").focus();
    history.replaceState(null, "", "index.html#ask");
  }
  view();
  Timeline.start();
  loadChat().catch(onError);
  loadTodos(true).catch((e) => {
    $("todoNone").textContent = "할 일을 불러오지 못했습니다.";
    $("todoNone").hidden = false;
    onError(e);
  });
}

// Read the server address and token from the app's config (set in settings). If not configured, show setup.
async function boot() {
  if (!invoke) { showSetup("이 화면은 데스크톱 앱 안에서만 동작합니다."); return; }
  try {
    const s = await invoke("server_config");   // { mode, base, token }
    if (!s.mode) { showChoose(); return; }
    if (s.host_error) { showChoose(`이 PC의 서버를 시작하지 못했습니다: ${s.host_error}`); return; }
    // a new vault on this PC with no model yet: the first-run guide (#69), until the user closes it once
    if (s.mode === "host" && !localStorage.getItem("lorelog.welcomeDone")) {
      const m = await invoke("models_get").catch(() => null);
      if (m && !m.chat_url) { location.href = "welcome.html"; return; }
    }
    API_BASE = (s.base || "").replace(/\/+$/, "");
    token = s.token || "";
    if (API_BASE && token) start(); else showSetup();
  } catch (e) {
    showSetup(String(e));
  }
}

boot();
