// Which messengers may feed the day's summary (settings). None is used until the user picks one. This list lives on the
// server, so it is read and saved over its API and works for a server elsewhere too.
const $ = (id) => document.getElementById(id);
const el = (tag, cls, text) => { const e = document.createElement(tag); if (cls) e.className = cls; if (text !== undefined) e.textContent = text; return e; };
let base = "", token = "", rows = [], rawAllow = [];

async function api(path, body) {
  const res = await fetch(base + path, {
    method: body === undefined ? "GET" : "POST",
    headers: { Authorization: `Bearer ${token}`, ...(body === undefined ? {} : { "Content-Type": "application/json" }) },
    body: body === undefined ? undefined : JSON.stringify(body),
  });
  if (res.status !== 200) throw new Error(res.status === 401 ? "토큰이 맞지 않습니다" : `서버 응답 ${res.status}`);
  return res.json();
}

export async function loadSenders(cfg) {
  base = (cfg.base || "").replace(/\/+$/, "");
  token = cfg.token || "";
  const root = $("senders");
  $("saveSenders").disabled = true;
  if (!base || !token) { root.replaceChildren(el("p", "note", "서버에 연결한 뒤에 선택할 수 있습니다.")); return; }
  root.replaceChildren(el("p", "note", "불러오는 중…"));
  try {
    const [s, a] = await Promise.all([api("/diary/senders"), api("/diary/allow")]);
    rows = Array.isArray(s) ? s : [];
    rawAllow = a.allow || [];
  } catch (e) { root.replaceChildren(el("p", "note", `목록을 불러오지 못했습니다: ${e.message}`)); return; }
  $("saveSenders").disabled = false;
  root.replaceChildren();
  if (!rows.length) root.append(el("p", "note", "최근 14일 동안 알림을 보낸 상대가 없습니다."));
  const groups = new Map();
  for (const r of rows) { if (!groups.has(r.label)) groups.set(r.label, []); groups.get(r.label).push(r); }
  for (const [label, list] of groups) {
    const g = el("div", "group");
    const h = el("h4", "", label);
    const all = el("button", "link", "모두 선택");
    all.type = "button";
    all.addEventListener("click", () => {
      const boxes = g.querySelectorAll("input");
      const target = [...boxes].some((b) => !b.checked);
      boxes.forEach((b) => (b.checked = target));
      all.textContent = target ? "모두 해제" : "모두 선택";
    });
    h.append(all);
    g.append(h);
    for (const r of list) {
      const lab = el("label", "sender");
      const cb = el("input");
      cb.type = "checkbox";
      cb.checked = r.allowed;
      cb.dataset.key = `${r.label}: ${r.title}`;
      lab.append(cb, el("span", "", r.title), el("span", "n", `${r.count}건`));
      g.append(lab);
    }
    root.append(g);
  }
}

$("saveSenders").onclick = async () => {
  const shown = new Set(rows.map((r) => `${r.label}: ${r.title}`));
  // keep what the list cannot show (an "app: *" rule, or a sender that has not written in 14 days)
  const keep = rawAllow.filter((k) => !shown.has(k));
  const checked = [...document.querySelectorAll("#senders input:checked")].map((b) => b.dataset.key);
  const m = $("senderMsg");
  try {
    await api("/diary/senders", { allow: [...keep, ...checked] });
    m.textContent = "저장했습니다. 다음 요약부터 반영됩니다."; m.className = "msg ok";
  } catch (e) { m.textContent = `저장하지 못했습니다: ${e.message}`; m.className = "msg err"; }
};
