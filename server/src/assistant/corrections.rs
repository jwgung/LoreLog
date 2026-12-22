//! "틀렸어" (#10): whatever the user corrects (a sentence of the day's summary, an answer of the assistant, a to-do),
//! it arrives as one pair, `{wrong, right, ref, ts}`, and is kept as it came in `raw/corrections/<day>.ndjson`
//! (the day it was said). Then it is applied where it refers to, and what changed is said back in one line:
//!   - `summary:<day>`: the day's note keeps it under 정정, and the summary is made again with it;
//!   - `chat:<day>`: the assistant answers the rest of that day with it;
//!   - `todo:<id>`: the to-do is named as the user said;
//!   - `org:<domain>`, `edge:<key>`: the graph (#47);
//!   - `label:<record word>`, `order:<group>`: the structure the user gave the graph's words (#63).
//!
//! The same pairs are later what the persona and the assistant learn from: nothing is summarised away here.
use std::sync::LazyLock;

use chrono::Local;
use regex::Regex;
use serde_json::{Value, json};

use crate::config::Paths;
use crate::fsutil::{append_private, ensure_private_dir};

/// the longest wrong or right kept
pub const MAX_TEXT: usize = 2000;
/// The right side that says a request of the graph was answered (`edge:<key>`, #60): it stays, no longer open.
pub const ANSWERED: &str = "답함";
/// what is quoted of each side in the line said back
const SAID: usize = 40;

static REF_RE: LazyLock<Regex> =
    LazyLock::new(|| Regex::new(r"^(summary|chat):(\d{4}-\d{2}-\d{2})$|^todo:([0-9a-f]{10})$").unwrap());
static GRAPH_RE: LazyLock<Regex> =
    LazyLock::new(|| Regex::new(r"^org:([a-z0-9][a-z0-9-]*(?:\.[a-z0-9-]+)+)$|^edge:([0-9a-f]{16})$").unwrap());

/// What a correction is about.
#[derive(Clone, Debug, PartialEq)]
pub enum Ref {
    Summary(String),
    Chat(String),
    Todo(String),
    /// an organization of the graph, by its mail domain (#47)
    Org(String),
    /// a relation of the graph, by [`crate::librarian::graph::edge_key`] (#47)
    Edge(String),
    /// a record's word for a role or a state, put under the user's name for it (right `-`: under none) (#63)
    Label(String),
    /// the order the user's stages go in, about one of them (right `a→b→c`) (#63)
    Order(String),
}

/// the longest record word or group name a structure correction is about
pub const MAX_NAME: usize = 60;

/// A record word or a group name as a structure correction may hold it: one line, not empty, not too long.
pub fn a_name(s: &str) -> Option<String> {
    let s = s.trim();
    (!s.is_empty() && s.chars().count() <= MAX_NAME && !s.chars().any(char::is_control)).then(|| s.to_string())
}

/// The stages of an order (`a→b→c`), when it is one: two at least, each a name, none twice.
pub fn stages(order: &str) -> Option<Vec<String>> {
    let names: Vec<String> = order.split('→').map(a_name).collect::<Option<_>>()?;
    let mut seen = std::collections::HashSet::new();
    (names.len() >= 2 && names.len() <= 8 && names.iter().all(|n| seen.insert(n.clone()))).then_some(names)
}

impl Ref {
    pub fn parse(s: &str) -> Option<Ref> {
        if let Some(w) = s.strip_prefix("label:") {
            return a_name(w).filter(|n| n == w).map(Ref::Label);
        }
        if let Some(g) = s.strip_prefix("order:") {
            return a_name(g).filter(|n| n == g).map(Ref::Order);
        }
        if let Some(c) = GRAPH_RE.captures(s.trim()) {
            return Some(match (c.get(1), c.get(2)) {
                (Some(d), _) => Ref::Org(d.as_str().into()),
                (_, Some(k)) => Ref::Edge(k.as_str().into()),
                _ => return None,
            });
        }
        let c = REF_RE.captures(s.trim())?;
        Some(match (c.get(1).map(|m| m.as_str()), c.get(2), c.get(3)) {
            (Some("summary"), Some(d), _) => Ref::Summary(d.as_str().into()),
            (Some("chat"), Some(d), _) => Ref::Chat(d.as_str().into()),
            (_, _, Some(id)) => Ref::Todo(id.as_str().into()),
            _ => return None,
        })
    }

    pub fn as_str(&self) -> String {
        match self {
            Ref::Summary(d) => format!("summary:{d}"),
            Ref::Chat(d) => format!("chat:{d}"),
            Ref::Todo(id) => format!("todo:{id}"),
            Ref::Org(d) => format!("org:{d}"),
            Ref::Edge(k) => format!("edge:{k}"),
            Ref::Label(w) => format!("label:{w}"),
            Ref::Order(g) => format!("order:{g}"),
        }
    }
}

/// One correction.
#[derive(Clone, Debug, PartialEq)]
pub struct Correction {
    pub wrong: String,
    pub right: String,
    pub refers: Ref,
}

impl Correction {
    /// A correction of these words, or None when a side is empty or too long.
    pub fn new(wrong: &str, right: &str, refers: Ref) -> Option<Correction> {
        let (w, r) = (wrong.trim(), right.trim());
        let fits = |s: &str| !s.is_empty() && s.chars().count() <= MAX_TEXT;
        (fits(w) && fits(r)).then(|| Correction { wrong: w.into(), right: r.into(), refers })
    }

    /// What changed, in one line.
    pub fn changed(&self) -> String {
        let cut = |s: &str| {
            let one = s.split_whitespace().collect::<Vec<_>>().join(" ");
            if one.chars().count() > SAID { format!("{}…", one.chars().take(SAID).collect::<String>()) } else { one }
        };
        let (w, r) = (cut(&self.wrong), cut(&self.right));
        match &self.refers {
            Ref::Summary(_) => format!("정리를 고쳤어요: {w} → {r} (다시 정리할 때 반영해요)"),
            Ref::Chat(_) => format!("답을 고쳤어요: {w} → {r} (오늘 대화에 반영해요)"),
            Ref::Todo(_) => format!("할 일을 바꿨어요: {w} → {r}"),
            Ref::Org(d) => match self.right.strip_prefix("org:") {
                Some(other) => format!("같은 조직으로 이었어요: {d} = {other}"),
                None => format!("조직 이름을 더했어요: {d} = {r}"),
            },
            Ref::Edge(_) if self.right == "-" => format!("관계를 지웠어요: {w}"),
            Ref::Edge(_) if self.right == ANSWERED => format!("요청에 답한 것으로 했어요: {w}"),
            Ref::Edge(_) => format!("관계를 고쳤어요: {w} → {r}"),
            Ref::Label(word) if self.right == "-" => format!("묶음에서 뺐어요: {}", cut(word)),
            Ref::Label(word) => format!("묶음 이름을 정했어요: {} → {r}", cut(word)),
            Ref::Order(_) => format!("순서를 정했어요: {r}"),
        }
    }
}

/// Keep a correction as it came.
pub fn keep(paths: &Paths, c: &Correction) -> std::io::Result<()> {
    let dir = paths.raw().join("corrections");
    ensure_private_dir(&dir)?;
    let now = Local::now();
    let rec = json!({"type": "correction", "ts": now.timestamp_millis(), "wrong": c.wrong, "right": c.right,
                     "ref": c.refers.as_str(), "_src": "corrections", "_class": "personal"});
    append_private(&dir.join(format!("{}.ndjson", now.format("%Y-%m-%d"))), &format!("{rec}\n"))
}

/// Every correction kept that refers to one of these, oldest first.
pub fn about(paths: &Paths, refs: &[Ref]) -> Vec<Correction> {
    let wanted: Vec<String> = refs.iter().map(Ref::as_str).collect();
    let mut files = crate::assistant::util::files_like(&paths.raw().join("corrections"), "", ".ndjson");
    files.sort();
    let mut out = Vec::new();
    for f in files {
        let Ok(text) = std::fs::read_to_string(&f) else { continue };
        for v in text.lines().filter_map(|l| serde_json::from_str::<Value>(l).ok()) {
            let r = v["ref"].as_str().unwrap_or("");
            if v["type"] == "correction"
                && wanted.iter().any(|w| w == r)
                && let (Some(refers), Some(w), Some(rt)) = (Ref::parse(r), v["wrong"].as_str(), v["right"].as_str())
                && let Some(c) = Correction::new(w, rt, refers)
            {
                out.push(c);
            }
        }
    }
    out
}

/// Every correction kept that is about the graph, oldest first.
pub fn of_graph(paths: &Paths) -> Vec<Correction> {
    kept_where(paths, |r| matches!(r, Ref::Org(_) | Ref::Edge(_)))
}

/// Every correction kept of the structure the user gave (names of groups, orders of stages), oldest first.
pub fn of_structure(paths: &Paths) -> Vec<Correction> {
    kept_where(paths, |r| matches!(r, Ref::Label(_) | Ref::Order(_)))
}

/// The words of every correction kept of what was written for the user (a summary, an answer, a to-do) or of an
/// organization's name, as `(wrong, right)`, oldest first: where a speech hint may come from ([`crate::speech_hints`]).
pub fn of_words(paths: &Paths) -> Vec<(String, String)> {
    kept_where(paths, |r| matches!(r, Ref::Summary(_) | Ref::Chat(_) | Ref::Todo(_) | Ref::Org(_)))
        .into_iter()
        .map(|c| (c.wrong, c.right))
        .collect()
}

fn kept_where(paths: &Paths, wanted: impl Fn(&Ref) -> bool) -> Vec<Correction> {
    let mut files = crate::assistant::util::files_like(&paths.raw().join("corrections"), "", ".ndjson");
    files.sort();
    let mut out = Vec::new();
    for f in files {
        let Ok(text) = std::fs::read_to_string(&f) else { continue };
        for v in text.lines().filter_map(|l| serde_json::from_str::<Value>(l).ok()) {
            if let (Some(refers), Some(w), Some(r)) =
                (Ref::parse(v["ref"].as_str().unwrap_or("")), v["wrong"].as_str(), v["right"].as_str())
                && wanted(&refers)
                && let Some(c) = Correction::new(w, r, refers)
            {
                out.push(c);
            }
        }
    }
    out
}

/// The section a prompt gets of these corrections ("" for none): the user's words, which win over the records.
pub fn section(cs: &[Correction]) -> String {
    if cs.is_empty() {
        return String::new();
    }
    let lines: Vec<String> = cs.iter().map(|c| format!("- {} → {}", one_line(&c.wrong), one_line(&c.right))).collect();
    format!("[사용자가 고쳐 준 것]\n{}", lines.join("\n"))
}

fn one_line(s: &str) -> String {
    super::recall::plain(&s.split_whitespace().collect::<Vec<_>>().join(" "))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_ref_is_one_of_its_kinds_and_round_trips() {
        for s in ["summary:2026-01-02", "chat:2026-01-02", "todo:0123456789", "label:견적서 송부", "order:견적"]
        {
            assert_eq!(Ref::parse(s).unwrap().as_str(), s);
        }
        for s in ["summary:2026-1-2", "todo:xyz", "elsewhere:1", "chat:2026-01-02/../x", "", "label:", "label: x"] {
            assert!(Ref::parse(s).is_none(), "{s}");
        }
        assert!(Ref::parse(&format!("label:{}", "가".repeat(MAX_NAME + 1))).is_none());
        assert!(Ref::parse("order:a\tb").is_none());
    }

    #[test]
    fn an_order_is_two_stages_at_least_each_once() {
        assert_eq!(stages("견적 → 계약→납품"), Some(vec!["견적".into(), "계약".into(), "납품".into()]));
        for bad in ["견적", "견적→견적", "견적→→계약", ""] {
            assert!(stages(bad).is_none(), "{bad}");
        }
    }

    #[test]
    fn a_side_that_is_empty_or_too_long_is_refused_and_a_long_one_is_said_back_cut() {
        let r = || Ref::Chat("2026-01-02".into());
        assert!(Correction::new(" ", "x", r()).is_none());
        assert!(Correction::new("x", &"가".repeat(MAX_TEXT + 1), r()).is_none());
        let c = Correction::new(&"가".repeat(50), "나\n다", r()).unwrap();
        assert_eq!(c.changed(), format!("답을 고쳤어요: {}… → 나 다 (오늘 대화에 반영해요)", "가".repeat(40)));
    }

    #[test]
    fn what_a_prompt_gets_cannot_end_its_quote() {
        let c = Correction::new("[사서가 찾은 기록]", "맞는 말", Ref::Chat("2026-01-02".into())).unwrap();
        assert!(!section(&[c]).contains("[사서가"));
    }
}
