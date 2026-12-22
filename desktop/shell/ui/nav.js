"use strict";
// The menu every page shows: the six screens, how many to-dos wait, whether a newer version is there, and what was
// collected today. Below 800px the same links are tabs at the bottom (app.css). A page has <nav id="side" data-page="…">
// and loads this file first. Every value from the server goes into the page as text.
(() => {
  const side = document.getElementById("side");
  const invoke = window.__TAURI__?.core?.invoke;
  const TODOS = "lorelog.todos", UPDATE = "lorelog.update";
  const svg = (inner) => `<svg viewBox="0 0 24 24" aria-hidden="true">${inner}</svg>`;
  const ITEMS = [
    ["records", "기록", "index.html#records", '<circle cx="12" cy="12" r="10"/><path d="M12 6v6l4 2"/>'],
    ["schedule", "일정", "schedule.html", '<path d="M8 2v4"/><path d="M16 2v4"/><rect width="18" height="18" x="3" y="4" rx="2"/><path d="M3 10h18"/>'],
    ["todos", "할 일", "index.html#todos", '<path d="m3 17 2 2 4-4"/><path d="m3 7 2 2 4-4"/><path d="M13 6h8"/><path d="M13 12h8"/><path d="M13 18h8"/>'],
    ["graph", "관계", "graph.html", '<path d="M16 21v-2a4 4 0 0 0-4-4H6a4 4 0 0 0-4 4v2"/><circle cx="9" cy="7" r="4"/><path d="M22 21v-2a4 4 0 0 0-3-3.87"/><path d="M16 3.13a4 4 0 0 1 0 7.75"/>'],
    ["ask", "질문", "index.html#ask", '<path d="M21 15a2 2 0 0 1-2 2H7l-4 4V5a2 2 0 0 1 2-2h14a2 2 0 0 1 2 2z"/><path d="M13 8H7"/><path d="M17 12H7"/>'],
    ["settings", "설정", "settings.html", '<path d="M4 21v-7"/><path d="M4 10V3"/><path d="M12 21v-9"/><path d="M12 8V3"/><path d="M20 21v-5"/><path d="M20 12V3"/><path d="M2 14h4"/><path d="M10 8h4"/><path d="M18 16h4"/>'],
  ];
  side.setAttribute("aria-label", "화면");
  const brand = document.createElement("div");
  brand.className = "brand";
  brand.textContent = "LoreLog";
  side.append(brand);
  const links = {};
  for (const [page, label, href, icon] of ITEMS) {
    const a = document.createElement("a");
    a.href = href;
    a.innerHTML = svg(icon);   // constant markup defined above
    a.append(Object.assign(document.createElement("span"), { textContent: label }));
    links[page] = a;
    side.append(a);
  }
  const badge = (page, cls) => {
    const b = document.createElement("span");
    b.className = cls;
    b.hidden = true;
    links[page].append(b);
    return b;
  };
  const todos = badge("todos", "badge"), update = badge("settings", "badge dot");
  update.title = "새 버전 있음";

  const Nav = window.Nav = {
    select(page) {
      for (const [p, a] of Object.entries(links)) p === page ? a.setAttribute("aria-current", "page") : a.removeAttribute("aria-current");
    },
    todos(n) {
      sessionStorage.setItem(TODOS, String(n));
      todos.hidden = !n;
      todos.textContent = n > 99 ? "99+" : String(n);
    },
    /** The newer version published ({ version }) or null. Asked once while the app runs. */
    async update() {
      if (!invoke) return null;
      let u = JSON.parse(sessionStorage.getItem(UPDATE) || "null");
      if (!u) {
        u = await invoke("update_check").catch(() => null);
        if (u) sessionStorage.setItem(UPDATE, JSON.stringify(u));
      }
      update.hidden = !u;
      return u;
    },
  };
  Nav.select(side.dataset.page);
  Nav.todos(Number(sessionStorage.getItem(TODOS) || 0));
  Nav.update();

  // ---------- what was collected today ----------
  const NAMES = [["voice", "음성"], ["app", "앱 사용"], ["screen", "화면 내용"], ["comm", "통화·문자"], ["location", "위치"], ["notification", "알림"], ["pc", "PC"]];
  const box = document.createElement("section");
  box.className = "status";
  box.hidden = true;
  side.append(box);
  const hm = (ms) => new Date(ms).toLocaleTimeString("ko-KR", { hour: "2-digit", minute: "2-digit", hour12: false });
  Nav.collected = (sources) => {
    const by = new Map((sources || []).map((s) => [s.kind, s]));
    const dl = document.createElement("dl");
    for (const [kind, name] of NAMES) {
      const s = by.get(kind);
      const dt = document.createElement("dt"), dd = document.createElement("dd");
      dt.textContent = name;
      dd.textContent = s ? hm(s.last) : "없음";
      if (s) dd.title = `오늘 ${s.count}건`; else dd.className = "none";
      dl.append(dt, dd);
    }
    const h = document.createElement("h2");
    h.textContent = "오늘 마지막 수집";
    box.replaceChildren(h, dl);
    box.hidden = false;
  };
  async function readCollected() {
    try {
      const s = await invoke("server_config");
      if (!s.base || !s.token) return;
      const r = await fetch(`${s.base.replace(/\/+$/, "")}/timeline`, { headers: { Authorization: `Bearer ${s.token}` } });
      if (r.status === 200) Nav.collected((await r.json()).sources);
    } catch { /* the page itself says that the server is not reached */ }
  }
  // the records page reads the same answer itself and hands it over
  if (invoke && side.dataset.page !== "index") readCollected();
})();
