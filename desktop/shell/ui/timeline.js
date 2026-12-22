"use strict";
// The day's records, the first screen: what the server grouped into blocks (GET /timeline), in time order, with the
// day's summary on top. A block opens to the records it was made of. It uses api(), el(), $() and draftOf() of
// assistant.js, which calls Timeline.start() once it is connected. Every value from the server goes in as text.
const Timeline = (() => {
  const S = (inner) => `<svg viewBox="0 0 24 24" aria-hidden="true">${inner}</svg>`;
  const ICON = {
    voice: S('<path d="M12 19v3"/><path d="M19 10v2a7 7 0 0 1-14 0v-2"/><rect x="9" y="2" width="6" height="13" rx="3"/>'),
    call: S('<path d="M22 16.92v3a2 2 0 0 1-2.18 2 19.79 19.79 0 0 1-8.63-3.07 19.5 19.5 0 0 1-6-6 19.79 19.79 0 0 1-3.07-8.67A2 2 0 0 1 4.11 2h3a2 2 0 0 1 2 1.72 12.84 12.84 0 0 0 .7 2.81 2 2 0 0 1-.45 2.11L8.09 9.91a16 16 0 0 0 6 6l1.27-1.27a2 2 0 0 1 2.11-.45 12.84 12.84 0 0 0 2.81.7A2 2 0 0 1 22 16.92z"/>'),
    message: S('<path d="M21 15a2 2 0 0 1-2 2H7l-4 4V5a2 2 0 0 1 2-2h14a2 2 0 0 1 2 2z"/>'),
    app: S('<rect width="7" height="7" x="3" y="3" rx="1"/><rect width="7" height="7" x="14" y="3" rx="1"/><rect width="7" height="7" x="14" y="14" rx="1"/><rect width="7" height="7" x="3" y="14" rx="1"/>'),
    pc: S('<rect width="20" height="14" x="2" y="3" rx="2"/><path d="M8 21h8"/><path d="M12 17v4"/>'),
    place: S('<path d="M20 10c0 4.993-5.539 10.193-7.399 11.799a1 1 0 0 1-1.202 0C9.539 20.193 4 14.993 4 10a8 8 0 0 1 16 0"/><circle cx="12" cy="10" r="3"/>'),
    notification: S('<path d="M10.268 21a2 2 0 0 0 3.464 0"/><path d="M3.262 15.326A1 1 0 0 0 4 17h16a1 1 0 0 0 .74-1.673C19.41 13.956 18 12.499 18 8A6 6 0 0 0 6 8c0 4.499-1.411 5.956-2.738 7.326"/>'),
    mail: S('<rect width="20" height="16" x="2" y="4" rx="2"/><path d="m22 7-8.97 5.7a1.94 1.94 0 0 1-2.06 0L2 7"/>'),
    event: S('<path d="M8 2v4"/><path d="M16 2v4"/><rect width="18" height="18" x="3" y="4" rx="2"/><path d="M3 10h18"/>'),
  };
  const WARN = S('<path d="m21.73 18-8-14a2 2 0 0 0-3.48 0l-8 14A2 2 0 0 0 4 21h16a2 2 0 0 0 1.73-3"/><path d="M12 9v4"/><path d="M12 17h.01"/>');
  const FILTERS = [
    ["전체", null], ["음성", ["voice"]], ["통화·문자", ["call", "message"]], ["앱", ["app", "pc"]],
    ["위치", ["place"]], ["알림·메일", ["notification", "mail"]],
  ];
  const MIN = 60_000;
  let day = "", filter = 0, data = null, seq = 0, timer = null;
  const open = new Set();

  const ymd = (d) => `${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, "0")}-${String(d.getDate()).padStart(2, "0")}`;
  const today = () => ymd(new Date());
  const shift = (n) => { const d = new Date(day + "T00:00"); d.setDate(d.getDate() + n); return ymd(d); };
  const hm = (ms) => new Date(ms).toLocaleTimeString("ko-KR", { hour: "2-digit", minute: "2-digit", hour12: false });
  function span(ms) {
    const m = Math.floor(ms / MIN);
    if (m < 1) return "";
    if (m < 60) return `${m}분`;
    return m % 60 ? `${Math.floor(m / 60)}시간 ${m % 60}분` : `${m / 60}시간`;
  }

  function alertBox(title, detail, retry) {
    const a = el("div", "alert");
    a.setAttribute("role", "alert");
    a.innerHTML = WARN;   // constant markup defined above
    const t = el("div");
    t.append(el("strong", "", title), document.createTextNode(detail));
    const b = el("button", "btn", "다시 시도");
    b.type = "button";
    b.addEventListener("click", retry);
    a.append(t, b);
    return a;
  }

  // ---------- the summary: today's by itself, another day's when asked (the server may have to make it) ----------
  async function summary(ask) {
    const mine = day, box = $("sumCard");
    const fill = (...nodes) => { if (mine === day) box.replaceChildren(el("h2", "", "하루 요약"), ...nodes); };
    if (!ask && mine !== diaryDay()) {
      const b = el("button", "btn text", "요약 불러오기");
      b.type = "button";
      b.addEventListener("click", () => summary(true));
      return fill(b);
    }
    fill(el("p", "muted", "요약을 만드는 중…"));
    const r = await draftOf(mine).catch((e) => { onError(e); return { error: "서버에 연결하지 못했습니다." }; });
    if (r.error) {
      const b = el("button", "btn text", "다시 시도");
      b.type = "button";
      b.addEventListener("click", () => summary(true));
      return fill(el("p", "error", `요약을 불러오지 못했습니다. ${r.error}`), b);
    }
    const lines = r.draft.summary || [];
    if (!lines.length) return fill(el("p", "", "요약할 기록이 거의 없습니다."));
    const ul = el("ul");
    for (const s of lines) ul.append(el("li", "", s));
    if (mine !== diaryDay()) return fill(ul);
    const fix = el("button", "btn text", "틀린 내용 수정");
    fix.type = "button";
    fix.addEventListener("click", () => { location.hash = "#ask"; });
    fill(ul, fix);
  }

  // ---------- blocks ----------
  function row(b) {
    const li = el("li", `blk k-${b.kind}${b.kind === "gap" ? " gap" : ""}`);
    li.append(el("time", "", hm(b.start)), el("i"));
    const body = el("div");
    li.append(body);
    const len = span(b.end - b.start);
    if (b.kind === "gap") { body.textContent = `${b.title} · ${len}`; return li; }
    const rows = b.rows || [], key = `${b.kind}${b.start}`;
    const head = el(rows.length ? "button" : "div", "head");
    head.innerHTML = ICON[b.kind] || ICON.app;   // constant markup defined above
    const words = el("span", "tx"), line = el("span", "ln");
    line.append(el("b", "", b.title), el("span", "len", len));
    words.append(line);
    if (b.detail) words.append(el("span", "det", b.detail));
    head.append(words);
    body.append(head);
    if (!rows.length) return li;
    head.type = "button";
    const list = el("ul", "rows");
    const show = () => {
      const on = open.has(key);
      head.setAttribute("aria-expanded", String(on));
      list.hidden = !on;
      if (on && !list.childElementCount) {
        for (const r of rows) {
          const line = el("li"), text = el("span");
          if (r.label) text.append(el("b", "", r.label));
          text.append(document.createTextNode(r.text || ""));
          line.append(el("time", "", hm(r.ts)), text);
          list.append(line);
        }
        if (b.count > rows.length) list.append(el("li", "muted", `외 ${b.count - rows.length}건`));
      }
    };
    head.addEventListener("click", () => { open.has(key) ? open.delete(key) : open.add(key); show(); });
    show();
    body.append(list);
    return li;
  }

  function draw() {
    const kinds = FILTERS[filter][1];
    const shown = (data?.blocks || []).filter((b) => !kinds || kinds.includes(b.kind));
    const ul = el("ol", "blocks");
    ul.append(...shown.map(row));
    $("blocks").replaceChildren(shown.length ? ul : el("p", "notice", kinds && data?.blocks.length ? "이 종류의 기록이 없습니다." : "이 날에는 기록이 없습니다."));
  }

  async function load(quiet) {
    const n = ++seq, mine = day;
    if (!quiet) { data = null; $("blocks").replaceChildren(el("p", "notice", "불러오는 중…")); }
    let r = null;
    try { r = await api(`/timeline?day=${mine}`); }
    catch (e) { if (e instanceof Unauthorized || e instanceof NotConfigured) return onError(e); }
    if (n !== seq) return;
    if (r?.status === 200) {
      const same = quiet && data && JSON.stringify(data) === JSON.stringify(r.data);
      data = r.data;
      if (mine === today()) Nav.collected(data.sources);
      if (!same) draw();   // nothing new: leave the list, its focus and its scroll as they are
    } else if (!quiet || !data) {
      const why = !r ? "이 PC와 서버의 네트워크 연결을 확인하세요."
        : r.status === 404 ? "서버가 이 화면을 지원하지 않는 버전입니다. 서버를 업데이트하세요." : String(r.data.error || r.status);
      $("blocks").replaceChildren(alertBox("기록을 불러오지 못했습니다", why, () => load()));
    }
  }

  function go(to) {
    day = to;
    open.clear();
    $("dayTitle").textContent = new Date(day + "T00:00").toLocaleDateString("ko-KR", { month: "long", day: "numeric", weekday: "long" });
    const now = day === today();
    $("dayNext").disabled = now;
    $("dayToday").hidden = now;
    $("feed").scrollTop = 0;
    summary(false);
    load();
  }

  return {
    start() {
      if (timer) return go(today());
      $("chips").replaceChildren(...FILTERS.map(([name], i) => {
        const b = el("button", "", name);
        b.type = "button";
        b.setAttribute("aria-pressed", String(i === filter));
        b.addEventListener("click", () => {
          filter = i;
          [...$("chips").children].forEach((x, j) => x.setAttribute("aria-pressed", String(j === i)));
          if (data) draw();
        });
        return b;
      }));
      $("dayPrev").addEventListener("click", () => go(shift(-1)));
      $("dayNext").addEventListener("click", () => go(shift(1)));
      $("dayToday").addEventListener("click", () => go(today()));
      // records keep arriving: read today's again every minute while the window is seen, and follow the date at midnight
      let seen = today();
      timer = setInterval(() => {
        if (document.hidden) return;
        const now = today();
        if (now !== seen) { const was = day === seen; seen = now; if (was) return go(now); $("dayNext").disabled = false; }
        if (day === now) load(true);
      }, 60_000);
      go(today());
    },
  };
})();
