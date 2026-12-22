//! The day's timeline: what the vault holds of one day, in time order, as the blocks a screen shows. It reads the raw
//! records of the phone (`raw/lorelog`) and of the PC collector (`raw/pc`), and the mail and event notes; nothing is
//! stored and no model is asked.
//!
//! The rules are the ones the phone applies to its own records (`DayTimeline.kt`), so both screens show the same day:
//!   - voice segments less than [`VOICE_GAP`] apart are one block, named after the conversation they belong to;
//!   - app switches less than [`APP_GAP`] apart are one block of at most [`APP_SPAN`];
//!   - messages of one person and notifications of one app less than [`SAME_GAP`] apart are one block;
//!   - location points become a block only while the user moves;
//!   - a stretch of [`GAP`] or more without any record is said, because that is how a stopped collector is noticed.
//!
//! Unlike the prompt part ([`super::context`]), this is the user's own screen: it shows records as they are, also the
//! voice of conversations not confirmed yet and the senders the diary may not read.
use std::collections::HashSet;
use std::path::Path;

use chrono::{Days, Local, NaiveDate, TimeZone};
use serde_json::{Map, Value, json};

use super::context::{conversation_key, conversations_in, read_records};
use super::senders::noise;
use super::util::{Counter, as_int, files_like, files_like_nested, front, pystr, take, truthy};
use crate::config::Paths;

const MIN: i64 = 60_000;
/// the pause that ends a conversation (as the phone groups them)
pub const VOICE_GAP: i64 = 5 * MIN;
pub const APP_GAP: i64 = 10 * MIN;
pub const APP_SPAN: i64 = 60 * MIN;
pub const SAME_GAP: i64 = 30 * MIN;
/// a pause between two location points that ends a move
pub const MOVE_GAP: i64 = 20 * MIN;
/// a shorter hop between two points is the noise of the position, not a move
pub const MOVE_METERS: f64 = 150.0;
/// time without any record that is shown as such
pub const GAP: i64 = 60 * MIN;
/// the records one block carries to be opened
const ROWS: usize = 50;
const TEXT: usize = 300;

type Record = Map<String, Value>;

/// One record of a block, as it is.
#[derive(Clone, Debug, PartialEq)]
pub struct Row {
    pub ts: i64,
    pub label: String,
    pub text: String,
}

/// One block of the day.
#[derive(Clone, Debug, PartialEq)]
pub struct Block {
    /// `voice`, `call`, `message`, `app`, `pc`, `place`, `notification`, `mail`, `event` or `gap`
    pub kind: &'static str,
    pub start: i64,
    /// the same as `start` when the record is a moment
    pub end: i64,
    pub title: String,
    pub detail: String,
    /// records in the block (more than `rows` when it is long)
    pub count: usize,
    pub rows: Vec<Row>,
}

impl Block {
    pub fn json(&self) -> Value {
        let rows: Vec<Value> =
            self.rows.iter().map(|r| json!({"ts": r.ts, "label": r.label, "text": r.text})).collect();
        json!({"kind": self.kind, "start": self.start, "end": self.end, "title": self.title, "detail": self.detail,
               "count": self.count, "rows": rows})
    }
}

/// When a kind of record last came in that day, and how many.
#[derive(Clone, Debug, PartialEq)]
pub struct Source {
    pub kind: &'static str,
    pub last: i64,
    pub count: usize,
}

/// A day of the vault.
#[derive(Debug, Default)]
pub struct Day {
    pub blocks: Vec<Block>,
    pub sources: Vec<Source>,
}

impl Day {
    pub fn json(&self) -> Value {
        json!({
            "blocks": self.blocks.iter().map(Block::json).collect::<Vec<_>>(),
            "sources": self.sources.iter().map(|s| json!({"kind": s.kind, "last": s.last, "count": s.count}))
                .collect::<Vec<_>>(),
        })
    }
}

/// The timeline of `day`, as known at `now` (epoch milliseconds).
pub fn of_day(paths: &Paths, day: NaiveDate, now: i64) -> Day {
    let (from, to) = (midnight(day), midnight(day + Days::new(1)));
    let mut phone: Vec<(i64, Record)> = records(&paths.raw().join("lorelog"), day, from, to);
    phone.sort_by_key(|r| r.0);
    let pc: Vec<(i64, Record)> = records(&paths.raw().join("pc"), day, from, to)
        .into_iter()
        .filter(|(_, d)| kind_of(d) == "window" && truthy(d.get("app")))
        .collect();

    let mut blocks = Vec::new();
    blocks.extend(voice(&phone, &conversations(paths, day)));
    blocks.extend(comms(&phone));
    blocks.extend(notifications(&phone));
    blocks.extend(apps(&phone));
    blocks.extend(moves(&phone));
    blocks.extend(windows(&pc));
    blocks.extend(mail(paths, day, from));

    // evidence that something was collecting: not the calendar (written ahead) and not mail (read later by the server)
    let mut spans: Vec<(i64, i64)> = phone
        .iter()
        .filter(|(_, d)| matches!(kind_of(d), "voice" | "app" | "screen" | "location" | "notification" | "comm"))
        .map(|(ts, d)| (*ts, ts + call_ms(d)))
        .chain(pc.iter().map(|(ts, d)| (*ts, as_int(d.get("end")).unwrap_or(*ts).max(*ts))))
        .collect();
    spans.sort();
    blocks.extend(gaps(&spans, to.min(now)));

    // an event the voice block is already named after is not shown twice
    let held: HashSet<String> = blocks.iter().filter(|b| b.kind == "voice").map(|b| b.title.clone()).collect();
    blocks.extend(events(paths, &phone, day, from, to).into_iter().filter(|e| !held.contains(&e.title)));
    blocks.sort_by_key(|b| (b.start, b.end));
    Day { blocks, sources: sources(&phone, &pc) }
}

/// Local midnight at the start of `day` (the first moment there is, where a clock change skips midnight).
fn midnight(day: NaiveDate) -> i64 {
    let at = day.and_hms_opt(0, 0, 0).expect("midnight is a time");
    (0..=3)
        .find_map(|h| Local.from_local_datetime(&(at + chrono::Duration::hours(h))).earliest())
        .map(|t| t.timestamp_millis())
        .unwrap_or_else(|| at.and_utc().timestamp_millis())
}

/// The day file's records with their times, those of other days left out.
fn records(dir: &Path, day: NaiveDate, from: i64, to: i64) -> Vec<(i64, Record)> {
    read_records(&dir.join(format!("{}.ndjson", ymd(day))), None)
        .unwrap_or_default()
        .into_iter()
        .filter_map(|d| as_int(d.get("ts")).filter(|t| (from..to).contains(t)).map(|t| (t, d)))
        .collect()
}

fn ymd(day: NaiveDate) -> String {
    day.format("%Y-%m-%d").to_string()
}

fn kind_of(d: &Record) -> &str {
    d.get("type").and_then(Value::as_str).unwrap_or("")
}

/// A field as shown: "" when missing or null, on one line, not longer than [`TEXT`].
fn text(d: &Record, key: &str) -> String {
    match d.get(key) {
        None | Some(Value::Null) => String::new(),
        v => line(&pystr(v)),
    }
}

fn line(s: &str) -> String {
    take(&s.split_whitespace().collect::<Vec<_>>().join(" "), TEXT)
}

/// How long a call lasted (its content is the seconds), else 0.
fn call_ms(d: &Record) -> i64 {
    if kind_of(d) == "comm" && d.get("kind").and_then(Value::as_str) == Some("call") {
        as_int(d.get("content")).unwrap_or(0).clamp(0, 86_400) * 1000
    } else {
        0
    }
}

/// The phone's conversations around `day`, latest state of each. The phone sends the state of its last three days
/// again, so the day's own and the next days' files hold it.
fn conversations(paths: &Paths, day: NaiveDate) -> Vec<Record> {
    let mut by_id: indexmap::IndexMap<String, Record> = indexmap::IndexMap::new();
    for i in 0..=4 {
        let file = paths.raw().join("lorelog").join(format!("{}.ndjson", ymd(day + Days::new(i))));
        for c in conversations_in(read_records(&file, Some("conversation")).unwrap_or_default()) {
            by_id.insert(conversation_key(&c), c);
        }
    }
    by_id.into_values().collect()
}

/// Runs of `items` (in time order) that `joins` the run so far (its first and its last item).
fn runs<T: Clone>(items: &[T], joins: impl Fn(&T, &T, &T) -> bool) -> Vec<Vec<T>> {
    let mut out: Vec<Vec<T>> = Vec::new();
    for it in items {
        match out.last_mut() {
            Some(run) if joins(&run[0], &run[run.len() - 1], it) => run.push(it.clone()),
            _ => out.push(vec![it.clone()]),
        }
    }
    out
}

fn block(kind: &'static str, title: String, detail: String, end: i64, rows: Vec<Row>) -> Block {
    let count = rows.len();
    let start = rows.first().map(|r| r.ts).unwrap_or(end);
    Block { kind, start, end: end.max(start), title, detail, count, rows: rows.into_iter().take(ROWS).collect() }
}

// ---------- the phone's records ----------

fn voice(phone: &[(i64, Record)], convs: &[Record]) -> Vec<Block> {
    let rows: Vec<Row> = phone
        .iter()
        .filter(|(_, d)| kind_of(d) == "voice" && truthy(d.get("text")))
        .map(|(ts, d)| Row { ts: *ts, label: text(d, "speaker"), text: text(d, "text") })
        .collect();
    runs(&rows, |_, last, r| r.ts - last.ts <= VOICE_GAP)
        .into_iter()
        .map(|run| {
            let (start, end) = (run[0].ts, run[run.len() - 1].ts);
            let conv = convs.iter().find(|c| {
                let span = (as_int(c.get("start_ms")), as_int(c.get("end_ms")));
                matches!(span, (Some(a), Some(b)) if a <= end && b >= start)
            });
            let (title, who) = conv.map(named).unwrap_or_else(|| ("음성 기록".into(), String::new()));
            let detail = [who, take(&run[0].text, 80)].into_iter().filter(|s| !s.is_empty()).collect::<Vec<_>>();
            block("voice", title, detail.join(" · "), end, run)
        })
        .collect()
}

/// A conversation's title (the event it was in, else with whom) and the people not yet named in the title.
fn named(c: &Record) -> (String, String) {
    if c.get("status").and_then(Value::as_str) == Some("ambient") {
        return ("주변 소리".into(), String::new());
    }
    let (context, who) = (text(c, "context"), text(c, "participants"));
    match (context.is_empty(), who.is_empty()) {
        (false, _) => (context, who),
        (true, false) => (format!("{who} 대화"), String::new()),
        (true, true) => ("음성 기록".into(), String::new()),
    }
}

fn comms(phone: &[(i64, Record)]) -> Vec<Block> {
    let party = |d: &Record| {
        let name = text(d, "party_name");
        if name.is_empty() { text(d, "party") } else { name }
    };
    let way = |d: &Record| match d.get("direction").and_then(Value::as_str) {
        Some("in") => "수신",
        Some("out") => "발신",
        Some("missed") => "부재중",
        _ => "",
    };
    let (calls, messages): (Vec<_>, Vec<_>) = phone
        .iter()
        .filter(|(_, d)| kind_of(d) == "comm")
        .partition(|(_, d)| d.get("kind").and_then(Value::as_str) == Some("call"));
    let mut out: Vec<Block> = calls
        .into_iter()
        .map(|(ts, d)| Block {
            kind: "call",
            start: *ts,
            end: ts + call_ms(d),
            title: format!("{} 통화", party(d)).trim().to_string(),
            detail: way(d).into(),
            count: 1,
            rows: Vec::new(),
        })
        .collect();
    // messages of one person, whatever came from others in between
    for (who, rows) in by_label(messages.into_iter().map(|(ts, d)| {
        let label = way(d);
        (party(d), Row { ts: *ts, label: label.into(), text: text(d, "content") })
    })) {
        for run in runs(&rows, |_, last, r| r.ts - last.ts <= SAME_GAP) {
            let title = if run.len() == 1 { format!("{who} 문자") } else { format!("{who} 문자 {}건", run.len()) };
            let last = &run[run.len() - 1];
            out.push(block("message", title.trim().into(), take(&last.text, 80), last.ts, run));
        }
    }
    out
}

fn notifications(phone: &[(i64, Record)]) -> Vec<Block> {
    let rows = phone.iter().filter(|(_, d)| kind_of(d) == "notification" && !noise(d)).map(|(ts, d)| {
        let label = text(d, "title");
        (text(d, "label"), Row { ts: *ts, label, text: text(d, "text") })
    });
    let mut out = Vec::new();
    for (app, rows) in by_label(rows) {
        for run in runs(&rows, |_, last, r| r.ts - last.ts <= SAME_GAP) {
            let last = &run[run.len() - 1];
            let said: Vec<&str> =
                [last.label.as_str(), last.text.as_str()].into_iter().filter(|s| !s.is_empty()).collect();
            let title = if run.len() == 1 { format!("{app} 알림") } else { format!("{app} 알림 {}건", run.len()) };
            out.push(block("notification", title.trim().into(), take(&said.join(" · "), 80), last.ts, run));
        }
    }
    out
}

/// Rows grouped by a label, in the order the labels first came.
fn by_label(items: impl Iterator<Item = (String, Row)>) -> indexmap::IndexMap<String, Vec<Row>> {
    let mut out: indexmap::IndexMap<String, Vec<Row>> = indexmap::IndexMap::new();
    for (k, r) in items {
        out.entry(k).or_default().push(r);
    }
    out
}

/// App switches and what was read on the screen, together.
fn apps(phone: &[(i64, Record)]) -> Vec<Block> {
    let rows: Vec<Row> = phone
        .iter()
        .filter(|(_, d)| matches!(kind_of(d), "app" | "screen") && !noise(d))
        .map(|(ts, d)| Row {
            ts: *ts,
            label: text(d, "label"),
            text: if kind_of(d) == "screen" { text(d, "text") } else { String::new() },
        })
        .collect();
    runs(&rows, |first, last, r| r.ts - last.ts <= APP_GAP && r.ts - first.ts < APP_SPAN)
        .into_iter()
        .map(|run| {
            let switches = run.iter().filter(|r| r.text.is_empty()).count();
            let detail = if switches > 1 { format!("앱 전환 {switches}회") } else { String::new() };
            let end = run[run.len() - 1].ts;
            block("app", most_used(&run), detail, end, run)
        })
        .collect()
}

/// The two labels that came most often, and how many more.
fn most_used(run: &[Row]) -> String {
    let mut c: Counter<String> = Counter::default();
    for r in run {
        c.add(r.label.clone());
    }
    let all = c.most_common(usize::MAX);
    let top = all.iter().take(2).map(|(k, _)| k.as_str()).collect::<Vec<_>>().join(", ");
    if all.len() > 2 { format!("{top} 외 {}개", all.len() - 2) } else { top }
}

/// Moves: consecutive points further apart than the position's own error.
fn moves(phone: &[(i64, Record)]) -> Vec<Block> {
    let num = |d: &Record, k: &str| d.get(k).and_then(Value::as_f64);
    let points: Vec<(i64, f64, f64, f64)> = phone
        .iter()
        .filter(|(_, d)| kind_of(d) == "location")
        .filter_map(|(ts, d)| Some((*ts, num(d, "lat")?, num(d, "lon")?, num(d, "accuracy").unwrap_or(0.0))))
        .collect();
    // legs: from, to, meters
    let legs: Vec<(i64, i64, f64)> = points
        .windows(2)
        .filter_map(|w| {
            let m = meters((w[0].1, w[0].2), (w[1].1, w[1].2));
            (m > MOVE_METERS.max(w[0].3 + w[1].3)).then_some((w[0].0, w[1].0, m))
        })
        .collect();
    runs(&legs, |_, last, l| l.0 - last.1 <= MOVE_GAP)
        .into_iter()
        .map(|run| {
            let (start, end) = (run[0].0, run[run.len() - 1].1);
            let count = points.iter().filter(|p| (start..=end).contains(&p.0)).count();
            Block {
                kind: "place",
                start,
                end,
                title: format!("이동 {}", distance(run.iter().map(|l| l.2).sum())),
                detail: format!("위치 기록 {count}건"),
                count,
                rows: Vec::new(),
            }
        })
        .collect()
}

/// Meters between two points (haversine).
fn meters(a: (f64, f64), b: (f64, f64)) -> f64 {
    let (la, lb) = (a.0.to_radians(), b.0.to_radians());
    let (dla, dlo) = (lb - la, (b.1 - a.1).to_radians());
    let h = (dla / 2.0).sin().powi(2) + la.cos() * lb.cos() * (dlo / 2.0).sin().powi(2);
    2.0 * 6_371_000.0 * h.sqrt().min(1.0).asin()
}

fn distance(m: f64) -> String {
    if m < 1000.0 { format!("{}m", (m / 10.0).round() as i64 * 10) } else { format!("{:.1}km", m / 1000.0) }
}

// ---------- the PC, mail and events ----------

fn windows(pc: &[(i64, Record)]) -> Vec<Block> {
    let mut rows: Vec<(Row, i64)> = pc
        .iter()
        .map(|(ts, d)| {
            let end = as_int(d.get("end")).unwrap_or(*ts).max(*ts);
            (Row { ts: *ts, label: text(d, "app"), text: text(d, "title") }, end)
        })
        .collect();
    rows.sort_by_key(|r| r.0.ts);
    runs(&rows, |first, last, r| r.0.ts - last.1 <= APP_GAP && r.0.ts - first.0.ts < APP_SPAN)
        .into_iter()
        .map(|run| {
            let end = run.iter().map(|r| r.1).max().unwrap_or(0);
            let rows: Vec<Row> = run.into_iter().map(|r| r.0).collect();
            block("pc", most_used(&rows), "PC".into(), end, rows)
        })
        .collect()
}

/// Mail received and sent, by the time in its note.
fn mail(paths: &Paths, day: NaiveDate, from: i64) -> Vec<Block> {
    files_like_nested(&paths.vault.join("Mail"), &format!("{}-", ymd(day)), ".md")
        .iter()
        .filter_map(|p| {
            let f = front(p, &["time", "from", "to", "subject", "mail_source"]);
            let start = from + minutes(&f[0])? * MIN;
            let sent = f[4].contains("Sent");
            let who = if sent { &f[2] } else { &f[1] };
            let who = who.trim_matches(['[', ']']).split('<').next().unwrap_or("").trim().trim_matches('"');
            let detail = format!("{} {}", if sent { "보냄" } else { "받음" }, line(who));
            let title = if f[3].is_empty() { "(제목 없음)".into() } else { line(&f[3]) };
            Some(Block {
                kind: "mail",
                start,
                end: start,
                title,
                detail: detail.trim().into(),
                count: 1,
                rows: Vec::new(),
            })
        })
        .collect()
}

/// Minutes since midnight of an `HH:MM…` text.
fn minutes(hm: &str) -> Option<i64> {
    let mut p = hm.split(':').map(|x| x.trim().parse::<i64>().ok());
    let (h, m) = (p.next()??, p.next()??);
    ((0..24).contains(&h) && (0..60).contains(&m)).then_some(h * 60 + m)
}

/// The day's events with a time, from the CalDAV notes and the phone's calendar, each once.
fn events(paths: &Paths, phone: &[(i64, Record)], day: NaiveDate, from: i64, to: i64) -> Vec<Block> {
    let event = |start: i64, end: i64, title: String, place: String| Block {
        kind: "event",
        start,
        end: end.clamp(start, to),
        title: if title.is_empty() { "(제목 없음)".into() } else { title },
        detail: place,
        count: 1,
        rows: Vec::new(),
    };
    let notes = files_like(&paths.vault.join("Events"), &ymd(day), ".md").into_iter().filter_map(|p| {
        let f = front(&p, &["title", "start", "end", "all_day", "location"]);
        let at = |s: &str| s.split_once('T').and_then(|(_, t)| minutes(t)).map(|m| from + m * MIN);
        let start = at(&f[1]).filter(|_| f[3] != "true")?;
        Some(event(start, at(&f[2]).unwrap_or(start), line(&f[0]), line(&f[4])))
    });
    let phone = phone
        .iter()
        .filter(|(_, d)| kind_of(d) == "calendar")
        .map(|(ts, d)| event(*ts, as_int(d.get("end_ms")).unwrap_or(*ts), text(d, "title"), text(d, "location")));
    let mut seen = HashSet::new();
    // an event as long as the day is a day off or a deadline, not something at a time
    notes.chain(phone).filter(|b| b.end - b.start < 20 * 60 * MIN && seen.insert((b.start, b.title.clone()))).collect()
}

// ---------- what was not collected ----------

/// Stretches of [`GAP`] or more with no record, from the day's first record to `until`.
fn gaps(spans: &[(i64, i64)], until: i64) -> Vec<Block> {
    let mut out = Vec::new();
    let Some(first) = spans.first() else { return out };
    let mut reached = first.1;
    for (start, end) in spans.iter().copied().skip(1).chain([(until, until)]) {
        if start - reached >= GAP {
            out.push(Block {
                kind: "gap",
                start: reached,
                end: start,
                title: "기록 없음".into(),
                detail: String::new(),
                count: 0,
                rows: Vec::new(),
            });
        }
        reached = reached.max(end);
    }
    out
}

fn sources(phone: &[(i64, Record)], pc: &[(i64, Record)]) -> Vec<Source> {
    let mut out: Vec<Source> = Vec::new();
    let mut add = |kind: &'static str, ts: i64| match out.iter_mut().find(|s| s.kind == kind) {
        Some(s) => (s.last, s.count) = (s.last.max(ts), s.count + 1),
        None => out.push(Source { kind, last: ts, count: 1 }),
    };
    for (ts, d) in phone {
        match kind_of(d) {
            "voice" => add("voice", *ts),
            "app" => add("app", *ts),
            "screen" => add("screen", *ts),
            "location" => add("location", *ts),
            "notification" => add("notification", *ts),
            "comm" => add("comm", *ts),
            _ => {}
        }
    }
    for (ts, d) in pc {
        add("pc", as_int(d.get("end")).unwrap_or(*ts).max(*ts));
    }
    out
}
