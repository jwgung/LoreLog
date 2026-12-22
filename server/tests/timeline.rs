//! The day's timeline (GET /timeline): the raw records of a day as blocks in time order, and what was not collected.
mod common;

use std::fs;

use chrono::{Local, NaiveDate, TimeZone};
use common::{Server, TOKEN};
use life_server::assistant::timeline::{self, Block, Day};
use serde_json::{Value, json};

const DAY: &str = "2026-03-27";

fn day() -> NaiveDate {
    DAY.parse().unwrap()
}

/// Epoch milliseconds of a local time of the day.
fn at(hm: &str) -> i64 {
    let t = format!("{DAY}T{hm}:00").parse::<chrono::NaiveDateTime>().unwrap();
    Local.from_local_datetime(&t).unwrap().timestamp_millis()
}

fn put(s: &Server, source: &str, file_day: &str, lines: &[Value]) {
    let dir = s.paths.raw().join(source);
    fs::create_dir_all(&dir).unwrap();
    let text: String = lines.iter().map(|l| format!("{l}\n")).collect();
    let file = dir.join(format!("{file_day}.ndjson"));
    let before = fs::read_to_string(&file).unwrap_or_default();
    fs::write(file, before + &text).unwrap();
}

fn phone(s: &Server, lines: &[Value]) {
    put(s, "lorelog", DAY, lines);
}

/// The day as known at its end.
fn whole(s: &Server) -> Day {
    timeline::of_day(&s.paths, day(), at("23:59"))
}

fn kinds(d: &Day, kind: &str) -> Vec<Block> {
    d.blocks.iter().filter(|b| b.kind == kind).cloned().collect()
}

fn titles(blocks: &[Block]) -> Vec<&str> {
    blocks.iter().map(|b| b.title.as_str()).collect()
}

fn app(hm: &str, label: &str) -> Value {
    json!({"type": "app", "ts": at(hm), "pkg": format!("x.{label}"), "label": label})
}

fn place(hm: &str, lat: f64, lon: f64) -> Value {
    json!({"type": "location", "ts": at(hm), "lat": lat, "lon": lon, "accuracy": 15.0})
}

#[test]
fn an_empty_day_has_no_blocks() {
    let s = Server::start();
    let d = whole(&s);
    assert!(d.blocks.is_empty() && d.sources.is_empty(), "{d:?}");
}

#[test]
fn voice_is_one_block_until_a_pause_and_is_named_after_its_conversation() {
    let s = Server::start();
    let v = |hm: &str, text: &str| json!({"type": "voice", "ts": at(hm), "text": text, "speaker": null});
    phone(&s, &[v("09:10", "점검은 둘째 주로 하죠"), v("09:14", "일정표는 제가 공유할게요"), v("10:30", "혼잣말")]);
    // the state sent again two days later is the one that counts
    let conv = |status: &str, who: &str| {
        json!({"type": "conversation", "id": 7, "start_ms": at("09:10"), "end_ms": at("09:14"), "participants": who,
               "source": "calendar", "status": status, "context": "주간 회의"})
    };
    put(&s, "lorelog", DAY, &[conv("pending", "")]);
    put(&s, "lorelog", "2026-03-29", &[conv("tagged", "이담당")]);
    let got = kinds(&whole(&s), "voice");
    assert_eq!(titles(&got), ["주간 회의", "음성 기록"]);
    assert_eq!(got[0].detail, "이담당 · 점검은 둘째 주로 하죠");
    assert_eq!((got[0].start, got[0].end, got[0].count), (at("09:10"), at("09:14"), 2));
    assert_eq!(got[0].rows[1].text, "일정표는 제가 공유할게요");
}

#[test]
fn an_event_the_voice_is_named_after_is_not_shown_twice() {
    let s = Server::start();
    let ev = |hm: &str, end: &str, title: &str| json!({"type": "calendar", "ts": at(hm), "end_ms": at(end), "title": title, "location": "3층", "attendees": ""});
    phone(
        &s,
        &[
            json!({"type": "voice", "ts": at("09:10"), "text": "시작하죠"}),
            json!({"type": "conversation", "id": 1, "start_ms": at("09:10"), "end_ms": at("09:10"), "participants": "",
                   "status": "auto", "context": "주간 회의"}),
            ev("09:00", "10:00", "주간 회의"),
            ev("14:00", "15:00", "견적 검토"),
            ev("00:00", "23:59", "휴가"),
        ],
    );
    let dir = s.paths.vault.join("Events");
    fs::create_dir_all(&dir).unwrap();
    let note = format!("---\ntitle: 견적 검토\nstart: {DAY}T14:00:00\nend: {DAY}T15:00:00\nall_day: false\n---\n");
    fs::write(dir.join(format!("{DAY} 견적 검토.md")), note).unwrap();
    let got = kinds(&whole(&s), "event");
    assert_eq!(titles(&got), ["견적 검토"], "once from two calendars, and neither the all-day one nor the meeting");
    assert_eq!((got[0].start, got[0].end), (at("14:00"), at("15:00")));
}

#[test]
fn calls_last_as_long_as_they_did_and_messages_of_one_person_are_together() {
    let s = Server::start();
    let c = |hm: &str, kind: &str, dir: &str, name: Value, text: &str| {
        json!({"type": "comm", "ts": at(hm), "kind": kind, "direction": dir, "party": "0100", "party_name": name,
               "content": text})
    };
    phone(
        &s,
        &[
            c("11:02", "call", "in", json!("박담당"), "720"),
            c("11:30", "call", "missed", Value::Null, ""),
            c("12:00", "sms", "in", json!("이담당"), "사진 보내 주세요"),
            c("12:05", "sms", "in", json!("택배"), "문 앞에 두었습니다"),
            c("12:10", "sms", "out", json!("이담당"), "네\n보냅니다"),
        ],
    );
    let d = whole(&s);
    let calls = kinds(&d, "call");
    assert_eq!(titles(&calls), ["박담당 통화", "0100 통화"]);
    assert_eq!((calls[0].detail.as_str(), calls[0].end), ("수신", at("11:14")));
    assert_eq!((calls[1].detail.as_str(), calls[1].end), ("부재중", at("11:30")));
    let sms = kinds(&d, "message");
    assert_eq!(titles(&sms), ["이담당 문자 2건", "택배 문자"]);
    assert_eq!(sms[0].detail, "네 보냅니다");
    assert_eq!(sms[0].rows[1].label, "발신");
}

#[test]
fn app_use_is_named_after_the_apps_used_most_and_cut_after_an_hour() {
    let s = Server::start();
    let mut lines = vec![app("13:20", "도면"), app("13:25", "메일"), app("13:30", "도면"), app("13:35", "지도")];
    lines.push(json!({"type": "screen", "ts": at("13:31"), "pkg": "x", "label": "도면", "text": "A구간"}));
    lines.push(json!({"type": "app", "ts": at("13:32"), "pkg": "com.android.systemui", "label": "시스템 UI"}));
    lines.push(app("13:50", "메일")); // a longer pause: another block
    // an unbroken hour and more
    lines.extend((0..9).map(|i| app(&format!("{}:{:02}", 15 + i * 8 / 60, i * 8 % 60), "문서")));
    phone(&s, &lines);
    let got = kinds(&whole(&s), "app");
    assert_eq!(titles(&got), ["도면, 메일 외 1개", "메일", "문서", "문서"]);
    assert_eq!((got[0].detail.as_str(), got[0].count), ("앱 전환 4회", 5));
    assert_eq!(got[1].detail, "");
    assert_eq!((got[2].start, got[2].end), (at("15:00"), at("15:56")));
}

#[test]
fn notifications_of_one_app_are_together_whatever_came_in_between() {
    let s = Server::start();
    let n = |hm: &str, app: &str, title: &str, text: &str| json!({"type": "notification", "ts": at(hm), "pkg": "x", "label": app, "title": title, "text": text});
    phone(
        &s,
        &[n("16:00", "메신저", "가", "1"), n("16:04", "메일", "이담당", "변경 요청"), n("16:10", "메신저", "나", "2")],
    );
    let got = kinds(&whole(&s), "notification");
    assert_eq!(titles(&got), ["메신저 알림 2건", "메일 알림"]);
    assert_eq!((got[0].detail.as_str(), got[1].detail.as_str()), ("나 · 2", "이담당 · 변경 요청"));
}

#[test]
fn location_is_a_block_only_while_moving() {
    let s = Server::start();
    // staying (the position wanders 50 m), then about 1.1 km in ten minutes, then staying
    phone(
        &s,
        &[
            place("18:00", 37.0, 127.0),
            place("18:10", 37.0004, 127.0),
            place("18:20", 37.0054, 127.0),
            place("18:25", 37.0104, 127.0),
            place("18:40", 37.0105, 127.0),
        ],
    );
    let got = kinds(&whole(&s), "place");
    assert_eq!(titles(&got), ["이동 1.1km"]);
    assert_eq!((got[0].start, got[0].end), (at("18:10"), at("18:25")));
    assert_eq!(got[0].detail, "위치 기록 3건");
    assert!(got[0].rows.is_empty(), "coordinates are not for reading");
}

#[test]
fn an_hour_without_records_is_said_up_to_now_and_a_day_ahead_is_not() {
    let s = Server::start();
    let ahead = json!({"type": "calendar", "ts": at("16:00"), "end_ms": at("17:00"), "title": "회의", "location": ""});
    phone(&s, &[app("08:00", "메일"), app("08:59", "메일"), app("14:25", "메일"), ahead]);
    let gaps = |now: &str| -> Vec<(i64, i64)> {
        let d = timeline::of_day(&s.paths, day(), at(now));
        kinds(&d, "gap").iter().map(|b| (b.start, b.end)).collect()
    };
    assert_eq!(gaps("15:00"), [(at("08:59"), at("14:25"))], "59 minutes are not a gap");
    // an event written ahead is not a sign of collecting
    assert_eq!(gaps("18:00"), [(at("08:59"), at("14:25")), (at("14:25"), at("18:00"))]);
}

#[test]
fn mail_and_pc_windows_are_in_the_day() {
    let s = Server::start();
    let dir = s.paths.vault.join("Mail").join("2026");
    fs::create_dir_all(&dir).unwrap();
    let mail = |name: &str, source: &str, subject: &str| {
        let head = format!("time: 16:04\nfrom: \"이담당 <lee@x.kr>\"\nto: [\"박담당 <p@x.kr>\"]\nsubject: {subject}");
        fs::write(dir.join(name), format!("---\n{head}\nmail_source: {source}\n---\n본문")).unwrap();
    };
    mail(&format!("{DAY}-1604-a.md"), "INBOX", "방문 변경");
    mail(&format!("{DAY}-1605-b.md"), "Sent", "RE: 방문 변경");
    put(
        &s,
        "pc",
        DAY,
        &[
            json!({"type": "window", "ts": at("10:00"), "end": at("10:20"), "dur_s": 1200, "app": "excel", "title": "견적"}),
            json!({"type": "window", "ts": at("10:20"), "end": at("10:40"), "dur_s": 1200, "app": "excel", "title": "견적"}),
            json!({"type": "idle", "ts": at("10:50")}),
        ],
    );
    let d = whole(&s);
    let got = kinds(&d, "mail");
    assert_eq!(titles(&got), ["방문 변경", "RE: 방문 변경"]);
    assert_eq!((got[0].detail.as_str(), got[1].detail.as_str()), ("받음 이담당", "보냄 박담당"));
    let pc = kinds(&d, "pc");
    assert_eq!((titles(&pc), pc[0].end), (vec!["excel"], at("10:40")));
    assert_eq!(d.sources.iter().map(|s| (s.kind, s.count, s.last)).collect::<Vec<_>>(), [("pc", 2, at("10:40"))]);
}

#[test]
fn blocks_are_in_time_order_and_a_block_carries_at_most_fifty_records() {
    let s = Server::start();
    let mut lines: Vec<Value> = (0..59).map(|i| app(&format!("20:{i:02}"), "문서")).collect();
    lines.push(place("07:00", 37.0, 127.0));
    lines.push(json!({"type": "voice", "ts": at("08:00"), "text": "아침"}));
    lines.push(json!({"type": "voice", "ts": "not a time", "text": "버림"}));
    phone(&s, &lines);
    let d = whole(&s);
    assert!(d.blocks.windows(2).all(|w| w[0].start <= w[1].start), "{:?}", titles(&d.blocks));
    let apps = kinds(&d, "app");
    assert_eq!((apps[0].count, apps[0].rows.len()), (59, 50));
}

#[test]
fn the_route_hands_the_day_asked_or_today_and_needs_the_token() {
    let s = Server::start();
    phone(&s, &[app("13:20", "도면")]);
    let (code, got) = s.get(&format!("/timeline?day={DAY}"));
    assert_eq!((code, got["day"].as_str()), (200, Some(DAY)), "{got}");
    assert_eq!(got["blocks"][0]["title"], "도면");
    assert_eq!(got["sources"][0], json!({"kind": "app", "last": at("13:20"), "count": 1}));
    let (code, got) = s.get("/timeline");
    assert_eq!((code, got["day"].as_str()), (200, Some(Local::now().format("%Y-%m-%d").to_string().as_str())));
    assert_eq!(s.get("/timeline?day=2026-02-30").0, 400);
    assert_eq!(s.call("GET", "/timeline", None, &[], Some("wrong")).0, 401);
    assert_eq!(s.call("GET", "/timeline", None, &[], Some(TOKEN)).0, 200);
}
