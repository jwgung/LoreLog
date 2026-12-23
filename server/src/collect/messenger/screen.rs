//! A messenger's chat as the phone saw it on the screen (`chat_screen` records): the words it showed and where. The
//! phone only keeps what is shown; who sent each message, whether it is the user's, and when, are read here from
//! where the words sit, so a better reading applies to what was kept before.
//!
//! KakaoTalk's chat screen, as read here:
//! - the chat's name is in the bar at the top;
//! - the user's messages sit on the right, the others' on the left, under the sender's name (shown once for a run of
//!   messages from one person, in a line lower than a message);
//! - the time (`오후 3:21`) stands beside the last message of a minute; a day starts with `2024년 3월 5일 화요일`;
//! - small numbers beside a message are how many have not read it; the bottom bar is where one types.
//!
//! The same message is on many screens while the chat scrolls: it is kept once (same chat, sender and words within
//! [`SAME_WITHIN_MIN`] minutes). A message whose time is not on the screen yet takes the time the screen was seen.
use std::sync::LazyLock;

use chrono::{DateTime, Duration, Local, NaiveDate, NaiveTime, TimeZone};
use regex::Regex;
use serde_json::{Map, Value};

/// The name a message of the user's own is kept under.
pub const ME: &str = "나";
/// Two sightings of the same words from the same sender in a chat this close are one message.
pub const SAME_WITHIN_MIN: i64 = 10;

/// A message read off a chat screen.
#[derive(Clone, Debug, PartialEq)]
pub struct Seen {
    pub at: DateTime<Local>,
    pub app: String,
    pub room: String,
    pub sender: String,
    pub mine: bool,
    pub text: String,
}

static TIME_RE: LazyLock<Regex> = LazyLock::new(|| Regex::new(r"^(오전|오후)\s*(\d{1,2}):(\d{2})$").unwrap());
static DAY_RE: LazyLock<Regex> =
    LazyLock::new(|| Regex::new(r"^(\d{4})년\s*(\d{1,2})월\s*(\d{1,2})일\s*\S*요일$").unwrap());

/// One piece of text on the screen and its box.
#[derive(Clone, Debug)]
struct Piece {
    text: String,
    left: f64,
    top: f64,
    right: f64,
    bottom: f64,
}

fn pieces(nodes: &str) -> Option<(f64, f64, Vec<Piece>)> {
    let v: Value = serde_json::from_str(nodes).ok()?;
    let (w, h) = (v.get("w")?.as_f64()?, v.get("h")?.as_f64()?);
    if w <= 0.0 || h <= 0.0 {
        return None;
    }
    let out = v
        .get("n")?
        .as_array()?
        .iter()
        .filter_map(|n| {
            let a = n.as_array()?;
            let num = |i: usize| a.get(i).and_then(Value::as_f64);
            Some(Piece {
                text: a.first()?.as_str()?.trim().to_string(),
                left: num(1)?,
                top: num(2)?,
                right: num(3)?,
                bottom: num(4)?,
            })
        })
        .filter(|p| !p.text.is_empty())
        .collect();
    Some((w, h, out))
}

fn hm(half: &str, h: &str, m: &str) -> Option<NaiveTime> {
    let (h, m): (u32, u32) = (h.parse().ok()?, m.parse().ok()?);
    let h = match (half, h) {
        ("오전", 12) => 0,
        ("오후", 12) => 12,
        ("오후", h) => h + 12,
        (_, h) => h,
    };
    NaiveTime::from_hms_opt(h, m, 0)
}

/// The messages on one KakaoTalk chat screen seen at `seen`.
pub fn kakao(app: &str, nodes: &str, seen: DateTime<Local>) -> Vec<Seen> {
    let Some((w, h, all)) = pieces(nodes) else { return Vec::new() };
    // the chat's name: the first words in the top bar that are not a number (the member count) and not at its very
    // left (the back arrow)
    let room = all
        .iter()
        .filter(|p| p.bottom <= h * 0.12 && p.left >= w * 0.08)
        .find(|p| !p.text.chars().all(|c| c.is_ascii_digit()))
        .map(|p| p.text.clone());
    let Some(room) = room else { return Vec::new() };
    let body: Vec<&Piece> = all
        .iter()
        .filter(|p| p.top > h * 0.12 && p.bottom < h * 0.9)
        .filter(|p| !(p.text.chars().count() <= 3 && p.text.chars().all(|c| c.is_ascii_digit())))
        .filter(|p| !super::kakao::is_notice(&p.text))
        .collect();

    let mut day: NaiveDate = seen.date_naive();
    let mut sender: Option<String> = None;
    // (index in out, waiting for a time)
    let mut out: Vec<(Seen, bool)> = Vec::new();
    for (i, p) in body.iter().enumerate() {
        if let Some(c) = DAY_RE.captures(&p.text) {
            if let Some(d) =
                NaiveDate::from_ymd_opt(c[1].parse().unwrap_or(0), c[2].parse().unwrap_or(0), c[3].parse().unwrap_or(0))
            {
                day = d;
            }
            sender = None;
            continue;
        }
        if let Some(c) = TIME_RE.captures(&p.text) {
            if let Some(t) =
                hm(&c[1], &c[2], &c[3]).and_then(|t| Local.from_local_datetime(&day.and_time(t)).earliest())
            {
                for (m, waiting) in out.iter_mut().filter(|(_, wt)| *wt) {
                    m.at = t;
                    *waiting = false;
                }
            }
            continue;
        }
        let mine = (p.left + p.right) / 2.0 > w * 0.55;
        if !mine {
            // a short, low line right above a taller left-hand piece at the same left edge is the sender's name (two
            // messages in a row are as tall as each other)
            let next = body.get(i + 1);
            let is_name = p.text.chars().count() <= 20
                && !p.text.contains('\n')
                && next.is_some_and(|n| {
                    (n.left + n.right) / 2.0 <= w * 0.55
                        && !TIME_RE.is_match(&n.text)
                        && (n.left - p.left).abs() <= w * 0.06
                        && n.top - p.bottom <= h * 0.02
                        && n.top >= p.bottom - 2.0
                        && (p.bottom - p.top) <= 0.7 * (n.bottom - n.top)
                });
            if is_name {
                sender = Some(p.text.clone());
                continue;
            }
        }
        let who = if mine { ME.to_string() } else { sender.clone().unwrap_or_else(|| room.clone()) };
        out.push((
            Seen { at: seen, app: app.to_string(), room: room.clone(), sender: who, mine, text: p.text.clone() },
            true,
        ));
    }
    out.into_iter()
        .map(|(mut m, _)| {
            // a time read later than the screen was seen is of the day before (a screen seen just after midnight)
            if m.at > seen + Duration::minutes(1) {
                m.at -= Duration::days(1);
            }
            m
        })
        .collect()
}

/// The messages of a day's `chat_screen` records, each once, in time order.
pub fn messages(records: &[Map<String, Value>]) -> Vec<Seen> {
    let mut screens: Vec<(i64, &Map<String, Value>)> = records
        .iter()
        .filter(|d| d.get("type").and_then(Value::as_str) == Some("chat_screen"))
        .filter_map(|d| Some((crate::assistant::util::as_int(d.get("ts"))?, d)))
        .collect();
    screens.sort_by_key(|s| s.0);
    let mut kept: Vec<Seen> = Vec::new();
    for (ts, d) in screens {
        let Some(seen) = Local.timestamp_millis_opt(ts).single() else { continue };
        let pkg = d.get("pkg").and_then(Value::as_str).unwrap_or("");
        let app = d.get("label").and_then(Value::as_str).filter(|l| !l.is_empty()).unwrap_or(pkg);
        let nodes = d.get("nodes").and_then(Value::as_str).unwrap_or("");
        let read = match pkg {
            "com.kakao.talk" => kakao(app, nodes, seen),
            _ => Vec::new(),
        };
        for m in read {
            match kept.iter_mut().find(|k| {
                k.room == m.room
                    && k.sender == m.sender
                    && k.text == m.text
                    && (k.at - m.at).num_minutes().abs() <= SAME_WITHIN_MIN
            }) {
                // a later screen may show the time the first one did not: the earlier time is the one read off a time
                Some(k) => k.at = k.at.min(m.at),
                None => kept.push(m),
            }
        }
    }
    kept.sort_by_key(|m| m.at);
    kept
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    fn screen(nodes: &[(&str, i32, i32, i32, i32)]) -> String {
        let n: Vec<Value> = nodes.iter().map(|(t, l, tp, r, b)| json!([t, l, tp, r, b])).collect();
        json!({"w": 1080, "h": 2400, "n": n}).to_string()
    }

    fn at(m: &Seen) -> String {
        m.at.format("%Y-%m-%d %H:%M").to_string()
    }

    fn seen(h: u32, m: u32) -> DateTime<Local> {
        Local.with_ymd_and_hms(2026, 12, 23, h, m, 0).unwrap()
    }

    /// A group chat: the bar, a day, 김과장's two messages under one name, a time, an unread count, the user's reply.
    fn group() -> String {
        screen(&[
            ("<", 10, 80, 60, 160),
            ("영업팀", 120, 90, 300, 150),
            ("5", 310, 90, 340, 150),
            ("2026년 12월 23일 수요일", 300, 300, 780, 350),
            ("김과장", 160, 400, 300, 440),
            ("디팜스테크 도면 보냈어요", 160, 450, 700, 540),
            ("확인 부탁드립니다", 160, 550, 600, 640),
            ("오후 1:12", 710, 600, 840, 640),
            ("이대리님이 들어왔습니다.", 300, 680, 780, 720),
            ("1", 560, 800, 580, 840),
            ("받았습니다", 600, 760, 1040, 850),
            ("오후 1:14", 450, 810, 590, 850),
            ("메시지 입력", 150, 2250, 600, 2330),
        ])
    }

    #[test]
    fn a_group_screen_gives_senders_the_users_messages_and_times() {
        let m = kakao("카카오톡", &group(), seen(13, 20));
        let got: Vec<(String, &str, bool, &str)> =
            m.iter().map(|m| (at(m), m.sender.as_str(), m.mine, m.text.as_str())).collect();
        assert_eq!(
            got,
            [
                ("2026-12-23 13:12".to_string(), "김과장", false, "디팜스테크 도면 보냈어요"),
                ("2026-12-23 13:12".to_string(), "김과장", false, "확인 부탁드립니다"),
                ("2026-12-23 13:14".to_string(), ME, true, "받았습니다"),
            ]
        );
        assert!(m.iter().all(|m| m.room == "영업팀"));
    }

    #[test]
    fn in_a_chat_with_one_person_the_other_side_is_the_room() {
        let s = screen(&[
            ("김과장", 120, 90, 300, 150),
            ("내일 뵙죠", 160, 450, 500, 540),
            ("오전 9:00", 510, 500, 640, 540),
        ]);
        let m = kakao("카카오톡", &s, seen(9, 5));
        assert_eq!((m[0].sender.as_str(), m[0].mine, at(&m[0])), ("김과장", false, "2026-12-23 09:00".to_string()));
    }

    #[test]
    fn a_message_whose_time_is_not_shown_yet_takes_the_time_it_was_seen() {
        let s = screen(&[("영업팀", 120, 90, 300, 150), ("지금 갑니다", 600, 760, 1040, 850)]);
        let m = kakao("카카오톡", &s, seen(13, 30));
        assert_eq!((at(&m[0]), m[0].mine), ("2026-12-23 13:30".to_string(), true));
    }

    #[test]
    fn a_screen_without_a_top_bar_or_bad_json_gives_nothing() {
        assert!(kakao("카카오톡", "not json", seen(1, 0)).is_empty());
        assert!(kakao("카카오톡", &screen(&[("본문", 160, 450, 500, 540)]), seen(1, 0)).is_empty());
    }

    #[test]
    fn a_message_on_many_screens_is_kept_once_with_the_time_read_off_the_screen() {
        let first = screen(&[("영업팀", 120, 90, 300, 150), ("지금 갑니다", 600, 760, 1040, 850)]);
        let rec = |ts: DateTime<Local>, nodes: &str| -> Map<String, Value> {
            json!({"type": "chat_screen", "ts": ts.timestamp_millis(), "pkg": "com.kakao.talk", "label": "카카오톡", "nodes": nodes})
                .as_object()
                .unwrap()
                .clone()
        };
        let recs = vec![rec(seen(13, 33), &group()), rec(seen(13, 15), &first), rec(seen(13, 40), &group())];
        let m = messages(&recs);
        assert_eq!(m.len(), 4, "{m:?}");
        let went = m.iter().find(|m| m.text == "지금 갑니다").unwrap();
        assert_eq!(at(went), "2026-12-23 13:15");
        assert_eq!(m.iter().filter(|m| m.text == "받았습니다").count(), 1);
    }
}
