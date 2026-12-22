//! Names a recording may hold, handed to the speech providers as hints (ADR 0008, "다음을 위한 자리").
//!
//! The speech model does not know the people, companies and products of the user's life, and writes them down wrong.
//! The vault knows many of them. In order of how likely they are to be heard in this recording:
//! 1. the words the user listed (`LIFE_ASR_HINTS`): the Chain puts these first, see [`crate::speech::Chain::words`];
//! 2. the events around the recording (three hours either side): their titles and the names of the people invited;
//! 3. the people called or texted in the two days before it, the latest first;
//! 4. the words the user fixed in a summary, an answer or a to-do ("틀렸어", #10), the latest first: a word the user
//!    had to fix is often one the speech model got wrong, see [`fixed_words`];
//! 5. the companies in the address book, the most common first;
//! 6. the other names in the address book.
//!
//! Each provider keeps only as many as fit its limit (`_HINT_CHARS`), from the top. A provider outside this device
//! and the user's networks gets none unless the user turned that on for it (`_SEND_HINTS`), even when it gets the
//! audio: the hints come from the address book, not from the recording.
use std::collections::{BTreeMap, HashMap};
use std::path::PathBuf;
use std::sync::Mutex;
use std::time::SystemTime;

use chrono::{DateTime, Duration, Local, NaiveDateTime, TimeZone};
use serde_json::Value;

use crate::config::Paths;
use crate::librarian::records::{Contact, newest_contacts};

/// How far from the recording an event counts.
const EVENT_SPAN_H: i64 = 3;
/// How far back a call or a text counts.
const COMM_SPAN_H: i64 = 48;
/// The longest hint kept; a longer title is cut.
const MAX_HINT_CHARS: usize = 30;
/// A correction that changes more words than this is a sentence written again, not a word fixed: none of it is taken.
const MAX_FIXED_PER_CORRECTION: usize = 3;
/// The most words taken from the corrections.
const MAX_FIXED: usize = 40;
/// A fixed word shorter or longer than this (after its particle is taken off) is not taken.
const FIXED_CHARS: std::ops::RangeInclusive<usize> = 2..=15;
/// Particles taken off the end of a word, the longest first, so that "김민수가" and "김민수" are one word.
const PARTICLES: &[&str] = &[
    "에게서",
    "으로서",
    "으로써",
    "이랑",
    "에서",
    "으로",
    "에게",
    "께서",
    "한테",
    "하고",
    "까지",
    "부터",
    "처럼",
    "보다",
    "이나",
    "은",
    "는",
    "이",
    "가",
    "을",
    "를",
    "의",
    "에",
    "와",
    "과",
    "도",
    "만",
    "로",
    "랑",
    "나",
];

/// A hint as sent: one line, no control characters, spaces collapsed, at most [`MAX_HINT_CHARS`]. None when it is
/// empty or looks like an address or a number rather than a name.
pub fn clean(s: &str) -> Option<String> {
    let one: String = s.chars().map(|c| if c.is_control() { ' ' } else { c }).collect();
    let one = one.split_whitespace().collect::<Vec<_>>().join(" ");
    let one: String = one.chars().take(MAX_HINT_CHARS).collect::<String>().trim().to_string();
    if one.is_empty() || one.contains('@') || one.contains("://") {
        return None;
    }
    if one.chars().all(|c| c.is_ascii_digit() || " +-().".contains(c)) {
        return None;
    }
    Some(one)
}

/// The names for a recording made at `at`, most likely first, each once.
pub fn gather(paths: &Paths, at: DateTime<Local>) -> Vec<String> {
    let contacts = contacts(paths);
    let by_addr: HashMap<String, &Contact> =
        contacts.iter().flat_map(|c| c.addrs.iter().map(move |a| (a.to_lowercase(), c))).collect();
    let mut out: Vec<String> = Vec::new();
    let push = |s: &str, out: &mut Vec<String>| {
        if let Some(c) = clean(s)
            && !out.contains(&c)
        {
            out.push(c);
        }
    };
    for ev in events_near(paths, at) {
        push(&ev.title, &mut out);
        for a in &ev.people {
            if let Some(c) = by_addr.get(&a.to_lowercase()) {
                push(&c.name, &mut out);
                push(&c.org, &mut out);
            }
        }
    }
    for name in parties_before(paths, at) {
        push(&name, &mut out);
    }
    for w in fixed_words(&crate::assistant::corrections::of_words(paths)) {
        push(&w, &mut out);
    }
    let mut orgs: BTreeMap<&str, usize> = BTreeMap::new();
    for c in &contacts {
        if !c.org.is_empty() {
            *orgs.entry(c.org.as_str()).or_default() += 1;
        }
    }
    let mut orgs: Vec<(&str, usize)> = orgs.into_iter().collect();
    orgs.sort_by(|a, b| b.1.cmp(&a.1).then(a.0.cmp(b.0)));
    for (o, _) in orgs {
        push(o, &mut out);
    }
    for c in &contacts {
        push(&c.name, &mut out);
    }
    out
}

/// An event's title and the addresses of the people in it.
struct Near {
    title: String,
    people: Vec<String>,
}

/// When an event note's `start` is: with an offset, or as local time.
fn parse_start(s: &str) -> Option<DateTime<Local>> {
    let s = s.trim().trim_matches('"');
    if let Ok(t) = DateTime::parse_from_rfc3339(s) {
        return Some(t.with_timezone(&Local));
    }
    let n = NaiveDateTime::parse_from_str(s, "%Y-%m-%dT%H:%M:%S")
        .or_else(|_| NaiveDateTime::parse_from_str(s, "%Y-%m-%dT%H:%M"))
        .ok()?;
    Local.from_local_datetime(&n).earliest()
}

/// The events (CalDAV notes in `Events/`) starting within [`EVENT_SPAN_H`] of `at`, the nearest first. All-day events
/// are left out: they say little about who is speaking.
fn events_near(paths: &Paths, at: DateTime<Local>) -> Vec<Near> {
    let mut found: Vec<(i64, Near)> = Vec::new();
    let span = Duration::hours(EVENT_SPAN_H);
    let mut days = vec![(at - span).date_naive(), at.date_naive(), (at + span).date_naive()];
    days.dedup();
    for day in days {
        let prefix = day.format("%Y-%m-%d").to_string();
        for p in crate::assistant::util::files_like(&paths.vault.join("Events"), &prefix, ".md") {
            let head = crate::note::head(&p, 4000);
            let (front, _) = crate::note::split(&head);
            if crate::note::field(front, "all_day") == Some("true") {
                continue;
            }
            let Some(start) = crate::note::field(front, "start").and_then(parse_start) else { continue };
            let gap = (start - at).num_minutes().abs();
            if gap > span.num_minutes() {
                continue;
            }
            let title = crate::note::field(front, "title").unwrap_or("").trim_matches('"').to_string();
            let mut people: Vec<String> = Vec::new();
            let mut in_list = false;
            for line in front.lines() {
                if line.starts_with("attendees:") {
                    in_list = true;
                } else if in_list && let Some(a) = line.strip_prefix("  - ") {
                    people.push(a.trim().trim_start_matches("mailto:").to_string());
                } else {
                    in_list = false;
                }
                if let Some(o) = line.strip_prefix("organizer:") {
                    people.push(o.trim().trim_start_matches("mailto:").to_string());
                }
            }
            found.push((gap, Near { title, people }));
        }
    }
    found.sort_by_key(|(gap, _)| *gap);
    found.into_iter().map(|(_, n)| n).collect()
}

/// The names of the people called or texted in the [`COMM_SPAN_H`] hours before `at`, the latest first.
fn parties_before(paths: &Paths, at: DateTime<Local>) -> Vec<String> {
    let from = (at - Duration::hours(COMM_SPAN_H)).timestamp_millis();
    let to = at.timestamp_millis();
    let mut seen: Vec<(i64, String)> = Vec::new();
    let first = (at - Duration::hours(COMM_SPAN_H)).date_naive();
    for day in first.iter_days().take_while(|d| *d <= at.date_naive()) {
        let path = paths.raw().join("lorelog").join(format!("{}.ndjson", day.format("%Y-%m-%d")));
        let Ok(text) = std::fs::read_to_string(&path) else { continue };
        for line in text.lines() {
            let Ok(v) = serde_json::from_str::<Value>(line) else { continue };
            if v["type"] != "comm" {
                continue;
            }
            let Some(ts) = crate::assistant::util::as_int(v.get("ts")) else { continue };
            let name = v.get("party_name").and_then(Value::as_str).unwrap_or("");
            if (from..=to).contains(&ts) && !name.is_empty() {
                seen.push((ts, name.to_string()));
            }
        }
    }
    seen.sort_by_key(|s| std::cmp::Reverse(s.0));
    let mut out: Vec<String> = Vec::new();
    for (_, n) in seen {
        if !out.contains(&n) {
            out.push(n);
        }
    }
    out
}

/// A word without the punctuation around it and the particle after it.
fn stem(word: &str) -> String {
    let w = word.trim_matches(|c: char| !c.is_alphanumeric());
    for p in PARTICLES {
        if let Some(s) = w.strip_suffix(p)
            && s.chars().count() >= 2
        {
            return s.to_string();
        }
    }
    w.to_string()
}

/// The words the user put in when fixing a sentence, from the latest correction back, each once.
///
/// Only a small fix counts: when the two sides have as many words, the words that changed in place; otherwise the
/// words of the right side the wrong side lacks. A fix of more than [`MAX_FIXED_PER_CORRECTION`] words is a sentence
/// written again and gives none. A word must hold a letter and be [`FIXED_CHARS`] long once its particle is off.
pub fn fixed_words(corrections: &[(String, String)]) -> Vec<String> {
    let mut out: Vec<String> = Vec::new();
    for (wrong, right) in corrections.iter().rev() {
        if right.trim() == "-" || right.trim() == crate::assistant::corrections::ANSWERED {
            continue;
        }
        let w: Vec<String> = wrong.split_whitespace().map(stem).collect();
        let r: Vec<String> = right.split_whitespace().map(stem).collect();
        let changed: Vec<String> = if w.len() == r.len() {
            w.iter().zip(&r).filter(|(a, b)| a != b).map(|(_, b)| b.clone()).collect()
        } else {
            r.iter().filter(|b| !w.contains(b)).cloned().collect()
        };
        if changed.is_empty() || changed.len() > MAX_FIXED_PER_CORRECTION {
            continue;
        }
        for c in changed {
            let n = c.chars().count();
            if FIXED_CHARS.contains(&n) && c.chars().filter(|c| c.is_alphabetic()).count() >= 2 && !out.contains(&c) {
                out.push(c);
            }
        }
        if out.len() >= MAX_FIXED {
            out.truncate(MAX_FIXED);
            break;
        }
    }
    out
}

type Cached = (Vec<(PathBuf, Option<SystemTime>)>, Vec<Contact>);

/// The address book (the newest list of each source), read again only when its files changed.
fn contacts(paths: &Paths) -> Vec<Contact> {
    static CACHE: Mutex<Option<Cached>> = Mutex::new(None);
    let dir = paths.raw().join("contacts");
    let files = crate::assistant::util::files_like(&dir, "", ".ndjson");
    let stamps: Vec<(PathBuf, Option<SystemTime>)> =
        files.iter().map(|f| (f.clone(), std::fs::metadata(f).and_then(|m| m.modified()).ok())).collect();
    let mut cache = CACHE.lock().unwrap_or_else(|e| e.into_inner());
    if let Some((s, c)) = cache.as_ref()
        && *s == stamps
    {
        return c.clone();
    }
    let list = newest_contacts(&files);
    *cache = Some((stamps, list.clone()));
    list
}

/// The time a recording was made, from the phone's `X-Recorded-At` (milliseconds), when it is within a week of now;
/// else now.
pub fn recorded_at(header: &str) -> DateTime<Local> {
    let now = Local::now();
    header
        .trim()
        .parse::<i64>()
        .ok()
        .and_then(|ms| Local.timestamp_millis_opt(ms).single())
        .filter(|t| (*t - now).num_days().abs() <= 7)
        .unwrap_or(now)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn hints_are_one_short_line_and_never_an_address_or_a_number() {
        assert_eq!(clean("  궁정원\n선임 "), Some("궁정원 선임".into()));
        assert_eq!(clean("a@b.com"), None);
        assert_eq!(clean("010-1234-5678"), None);
        assert_eq!(clean("https://x"), None);
        assert_eq!(clean("  "), None);
        assert_eq!(clean(&"가".repeat(50)).unwrap().chars().count(), MAX_HINT_CHARS);
    }

    fn pairs(v: &[(&str, &str)]) -> Vec<(String, String)> {
        v.iter().map(|(a, b)| (a.to_string(), b.to_string())).collect()
    }

    #[test]
    fn a_fixed_word_is_taken_without_its_particle_and_the_latest_first() {
        let cs = pairs(&[
            ("오후에 김민슈가 도면을 보냈다", "오후에 김민수가 도면을 보냈다"),
            ("시맨스 미팅", "지멘스 미팅"),
        ]);
        assert_eq!(fixed_words(&cs), vec!["지멘스".to_string(), "김민수".to_string()]);
    }

    #[test]
    fn a_sentence_written_again_or_a_mark_gives_no_word() {
        let cs = pairs(&[
            ("오늘은 회의가 많았다", "오전에는 디팜스테크와 통화하고 오후에는 견적서를 보냈다"),
            ("견적 요청", "답함"),
            ("그 건", "-"),
            ("3시 회의", "4시 회의"),
        ]);
        assert!(fixed_words(&cs).is_empty());
    }

    #[test]
    fn a_start_is_read_with_or_without_an_offset() {
        assert!(parse_start("2026-12-22T10:00:00+09:00").is_some());
        assert!(parse_start("\"2026-12-22T10:00:00\"").is_some());
        assert!(parse_start("2026-12-22").is_none());
    }

    #[test]
    fn a_recording_time_far_from_now_is_not_trusted() {
        let now = Local::now();
        let ms = (now - Duration::minutes(5)).timestamp_millis();
        assert_eq!(recorded_at(&ms.to_string()).timestamp_millis(), ms);
        let old = (now - Duration::days(30)).timestamp_millis();
        assert!((recorded_at(&old.to_string()) - now).num_seconds().abs() < 5);
        assert!((recorded_at("x") - now).num_seconds().abs() < 5);
    }
}
