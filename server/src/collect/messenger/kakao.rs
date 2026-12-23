//! KakaoTalk's "대화 내보내기" (export a chat). KakaoTalk has no API for personal chats, so the export is the whole
//! of a chat it lets out. Each app writes it its own way:
//! - Windows: a title line `<방> 님과 카카오톡 대화`, then days as `--------------- 2024년 3월 5일 화요일 ---------------`
//!   and messages as `[보낸 사람] [오후 3:21] 본문`;
//! - phones: messages as `2024. 3. 5. 오후 3:21, 보낸 사람 : 본문` (or `2024년 3월 5일 오후 3:21, ...`), notices as
//!   `2024. 3. 5. 오후 3:21: ...님이 들어왔습니다.`;
//! - Mac: CSV with a `Date,User,Message` header and `2024-03-05 15:21:00` times; it has no room name.
//!
//! A line that starts no message continues the one before it (a message of several lines). Notices of who came in or
//! left, and of a deleted message, are not messages. Only the Korean forms are read.
use std::sync::LazyLock;

use chrono::{DateTime, Local, NaiveDate, NaiveDateTime, NaiveTime, TimeZone};
use regex::Regex;

use super::{Adapter, Chat, Message};

pub struct Kakao;

const APP: &str = "카카오톡";

static TITLE_RE: LazyLock<Regex> = LazyLock::new(|| Regex::new(r"^(.+?)\s*(?:님과)?\s*카카오톡 대화\s*$").unwrap());
static PC_DAY_RE: LazyLock<Regex> =
    LazyLock::new(|| Regex::new(r"^-+\s*(\d{4})년\s*(\d{1,2})월\s*(\d{1,2})일\s*\S*요일\s*-+$").unwrap());
static PC_MSG_RE: LazyLock<Regex> =
    LazyLock::new(|| Regex::new(r"^\[(.+?)\] \[(오전|오후) (\d{1,2}):(\d{2})\] ?(.*)$").unwrap());
/// a phone line's time: `2024. 3. 5. 오후 3:21` or `2024년 3월 5일 오후 3:21`
const PHONE_TIME: &str =
    r"(\d{4})(?:\.\s*|년\s*)(\d{1,2})(?:\.\s*|월\s*)(\d{1,2})(?:\.|일)\s*(오전|오후)\s*(\d{1,2}):(\d{2})";
static PHONE_MSG_RE: LazyLock<Regex> =
    LazyLock::new(|| Regex::new(&format!(r"^{PHONE_TIME},\s*(.+?)\s:\s?(.*)$")).unwrap());
static PHONE_NOTICE_RE: LazyLock<Regex> = LazyLock::new(|| Regex::new(&format!(r"^{PHONE_TIME}[:,]")).unwrap());
static PHONE_DAY_RE: LazyLock<Regex> =
    LazyLock::new(|| Regex::new(r"^(\d{4})년\s*(\d{1,2})월\s*(\d{1,2})일\s*\S*요일$").unwrap());
static CSV_TIME_RE: LazyLock<Regex> =
    LazyLock::new(|| Regex::new(r"^(\d{4})-(\d{2})-(\d{2})[ T](\d{2}):(\d{2})(?::(\d{2}))?").unwrap());

/// Lines KakaoTalk writes about the chat rather than in it.
const NOTICES: &[&str] = &[
    "님이 들어왔습니다.",
    "님이 나갔습니다.",
    "님을 초대했습니다.",
    "님을 내보냈습니다.",
    "삭제된 메시지입니다.",
    "채팅방 관리자가 메시지를 가렸습니다.",
];

impl Adapter for Kakao {
    fn id(&self) -> &'static str {
        "kakao"
    }

    fn reads(&self, text: &str) -> bool {
        let head: Vec<&str> = text.lines().take(12).map(str::trim).collect();
        head.first().is_some_and(|l| TITLE_RE.is_match(l))
            || head.first().is_some_and(|l| l.starts_with("Date,User,Message"))
            || head.iter().any(|l| PC_MSG_RE.is_match(l) || PHONE_MSG_RE.is_match(l))
    }

    fn read(&self, text: &str) -> Chat {
        let first = text.lines().next().unwrap_or("").trim();
        if first.starts_with("Date,User,Message") {
            return Chat { app: APP, room: None, messages: csv_messages(text) };
        }
        let room = TITLE_RE.captures(first).map(|c| c[1].trim().to_string()).filter(|r| !r.is_empty());
        Chat { app: APP, room, messages: text_messages(text) }
    }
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

fn ymd(y: &str, m: &str, d: &str) -> Option<NaiveDate> {
    NaiveDate::from_ymd_opt(y.parse().ok()?, m.parse().ok()?, d.parse().ok()?)
}

fn local(t: NaiveDateTime) -> Option<DateTime<Local>> {
    Local.from_local_datetime(&t).earliest()
}

/// Whether a line is one KakaoTalk writes about the chat (someone came in, left, a message was deleted).
pub fn is_notice(text: &str) -> bool {
    notice(text)
}

fn notice(text: &str) -> bool {
    NOTICES.iter().any(|n| text.trim_end().ends_with(n))
}

/// Keep a message that has a sender and words, and is not a notice.
fn push(out: &mut Vec<Message>, m: Option<Message>) {
    if let Some(mut m) = m {
        m.text = m.text.trim_end().to_string();
        if !m.text.trim().is_empty() && !notice(&m.text) && !m.sender.is_empty() {
            out.push(m);
        }
    }
}

fn text_messages(text: &str) -> Vec<Message> {
    let mut out = Vec::new();
    let mut day: Option<NaiveDate> = None;
    let mut cur: Option<Message> = None;
    for (i, raw) in text.lines().enumerate() {
        let line = raw.trim_end_matches('\r');
        let t = line.trim();
        if i < 2 && (TITLE_RE.is_match(t) || t.starts_with("저장한 날짜")) {
            continue;
        }
        if let Some(c) = PC_DAY_RE.captures(t).or_else(|| PHONE_DAY_RE.captures(t)) {
            push(&mut out, cur.take());
            day = ymd(&c[1], &c[2], &c[3]);
            continue;
        }
        if let Some(c) = PC_MSG_RE.captures(t)
            && let Some(at) = day.zip(hm(&c[2], &c[3], &c[4])).and_then(|(d, h)| local(d.and_time(h)))
        {
            push(&mut out, cur.take());
            cur = Some(Message { at, sender: c[1].trim().to_string(), text: c[5].to_string() });
            continue;
        }
        if let Some(c) = PHONE_MSG_RE.captures(t)
            && let Some(at) =
                ymd(&c[1], &c[2], &c[3]).zip(hm(&c[4], &c[5], &c[6])).and_then(|(d, h)| local(d.and_time(h)))
        {
            push(&mut out, cur.take());
            cur = Some(Message { at, sender: c[7].trim().to_string(), text: c[8].to_string() });
            continue;
        }
        if PHONE_NOTICE_RE.is_match(t) || notice(t) {
            push(&mut out, cur.take());
            continue;
        }
        if t.is_empty() && cur.is_none() {
            continue;
        }
        // before the first message, a line is the export's own header
        if let Some(m) = cur.as_mut() {
            m.text.push('\n');
            m.text.push_str(line);
        }
    }
    push(&mut out, cur);
    out
}

/// The fields of a CSV text, quotes and lines inside quotes as CSV has them.
fn csv_rows(text: &str) -> Vec<Vec<String>> {
    let (mut rows, mut row, mut field) = (Vec::new(), Vec::new(), String::new());
    let mut quoted = false;
    let mut chars = text.chars().peekable();
    while let Some(c) = chars.next() {
        match (c, quoted) {
            ('"', true) if chars.peek() == Some(&'"') => {
                field.push('"');
                chars.next();
            }
            ('"', true) => quoted = false,
            ('"', false) if field.is_empty() => quoted = true,
            (',', false) => row.push(std::mem::take(&mut field)),
            ('\r', false) => {}
            ('\n', false) => {
                row.push(std::mem::take(&mut field));
                rows.push(std::mem::take(&mut row));
            }
            (c, _) => field.push(c),
        }
    }
    if !field.is_empty() || !row.is_empty() {
        row.push(field);
        rows.push(row);
    }
    rows
}

fn csv_messages(text: &str) -> Vec<Message> {
    let mut out = Vec::new();
    for row in csv_rows(text).into_iter().skip(1) {
        let [date, user, msg, ..] = row.as_slice() else { continue };
        let Some(c) = CSV_TIME_RE.captures(date.trim()) else { continue };
        let at = ymd(&c[1], &c[2], &c[3])
            .zip(NaiveTime::from_hms_opt(
                c[4].parse().unwrap_or(99),
                c[5].parse().unwrap_or(99),
                c.get(6).and_then(|s| s.as_str().parse().ok()).unwrap_or(0),
            ))
            .and_then(|(d, h)| local(d.and_time(h)));
        let Some(at) = at else { continue };
        push(&mut out, Some(Message { at, sender: user.trim().to_string(), text: msg.clone() }));
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;
    use chrono::Timelike;

    fn at(m: &Message) -> String {
        m.at.format("%Y-%m-%d %H:%M").to_string()
    }

    #[test]
    fn a_windows_export_gives_its_room_and_messages_of_several_lines() {
        let text = "영업팀 님과 카카오톡 대화\n저장한 날짜 : 2024-03-06 15:21:00\n\n\
            --------------- 2024년 3월 5일 화요일 ---------------\n\
            [김과장] [오전 9:12] 도면 보냈어요\n확인 부탁드립니다\n\
            이대리님이 들어왔습니다.\n\
            [이대리] [오후 12:05] 네\n\
            --------------- 2024년 3월 6일 수요일 ---------------\n\
            [궁정원] [오전 12:30] 내일 뵙겠습니다\n";
        assert!(Kakao.reads(text));
        let chat = Kakao.read(text);
        assert_eq!(chat.room.as_deref(), Some("영업팀"));
        let m = &chat.messages;
        assert_eq!(m.len(), 3, "{m:?}");
        assert_eq!(
            (at(&m[0]), m[0].sender.as_str(), m[0].text.as_str()),
            ("2024-03-05 09:12".into(), "김과장", "도면 보냈어요\n확인 부탁드립니다")
        );
        assert_eq!(at(&m[1]), "2024-03-05 12:05");
        assert_eq!((at(&m[2]), m[2].sender.as_str()), ("2024-03-06 00:30".into(), "궁정원"));
    }

    #[test]
    fn a_phone_export_reads_both_date_forms_and_skips_notices() {
        let text = "김과장 님과 카카오톡 대화\n저장한 날짜 : 2024. 3. 6. 오후 3:21\n\n\
            2024년 3월 5일 화요일\n\
            2024. 3. 5. 오후 11:46: 이대리님이 들어왔습니다.\n\
            2024. 3. 5. 오후 11:47, 김과장 : 도면 : 2차 수정본\n\
            2024년 3월 5일 오후 11:50, 궁정원 : 받았습니다\n";
        let chat = Kakao.read(text);
        assert_eq!(chat.room.as_deref(), Some("김과장"));
        let m = &chat.messages;
        assert_eq!(m.len(), 2, "{m:?}");
        assert_eq!((m[0].sender.as_str(), m[0].text.as_str()), ("김과장", "도면 : 2차 수정본"));
        assert_eq!(m[0].at.hour(), 23);
        assert_eq!((at(&m[1]), m[1].sender.as_str()), ("2024-03-05 23:50".into(), "궁정원"));
    }

    #[test]
    fn a_mac_export_is_csv_with_quotes_and_lines_inside() {
        let text = "Date,User,Message\n2024-03-05 09:12:00,\"김과장\",\"도면, 2차\n수정본\"\n2024-03-05 09:13:30,이대리,\"\"\"네\"\"\"\n";
        assert!(Kakao.reads(text));
        let chat = Kakao.read(text);
        assert_eq!(chat.room, None);
        assert_eq!(chat.messages.len(), 2);
        assert_eq!(chat.messages[0].text, "도면, 2차\n수정본");
        assert_eq!(chat.messages[1].text, "\"네\"");
        assert_eq!(at(&chat.messages[1]), "2024-03-05 09:13");
    }

    #[test]
    fn a_text_that_is_no_export_is_not_read() {
        assert!(!Kakao.reads("hello\nworld\n"));
        assert!(!Kakao.reads(""));
    }

    #[test]
    fn noon_and_midnight_are_read_as_kakaotalk_means_them() {
        assert_eq!(hm("오전", "12", "05"), NaiveTime::from_hms_opt(0, 5, 0));
        assert_eq!(hm("오후", "12", "05"), NaiveTime::from_hms_opt(12, 5, 0));
        assert_eq!(hm("오후", "1", "05"), NaiveTime::from_hms_opt(13, 5, 0));
        assert_eq!(hm("오후", "13", "05"), None);
    }
}
