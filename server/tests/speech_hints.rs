//! The names handed to the speech providers as hints: events near the recording, then recent calls, then the
//! address book's companies and names (ADR 0008).
use chrono::{Local, TimeZone};
use life_server::config::Paths;
use life_server::speech_hints::gather;
use life_server::store::RawStore;

#[test]
fn names_near_the_recording_come_first() {
    let dir = tempfile::tempdir().unwrap();
    let paths = Paths::under(dir.path());
    // the notes carry +09:00; the test reads them the same in any local time zone
    let at = chrono::FixedOffset::east_opt(9 * 3600)
        .unwrap()
        .with_ymd_and_hms(2026, 12, 22, 10, 0, 0)
        .unwrap()
        .with_timezone(&Local);
    let snap = at.timestamp_millis();
    let book = [
        serde_json::json!({"type": "contact", "snap": snap, "ts": snap, "name": "김담당", "emails": ["kim@acme.co.kr"], "orgs": [{"company": "에이크미"}]}),
        serde_json::json!({"type": "contact", "snap": snap, "ts": snap, "name": "이대리", "phones": ["010-1111-2222"], "orgs": ["지멘스"]}),
        serde_json::json!({"type": "contact", "snap": snap, "ts": snap, "name": "박과장", "phones": ["010-3333-4444"], "orgs": ["지멘스"]}),
        serde_json::json!({"type": "contact", "snap": snap, "ts": snap, "name": "a@b.com", "emails": ["x@y.z"]}),
    ];
    let body: Vec<String> = book.iter().map(|v| v.to_string()).collect();
    RawStore::new(&paths.data).store("contacts", &body.join("\n"), "personal").unwrap();

    let events = paths.vault.join("Events");
    std::fs::create_dir_all(&events).unwrap();
    std::fs::write(
        events.join("2026-12-22 금형 견적 회의.md"),
        "---\ntype: event\ntitle: \"금형 견적 회의\"\nstart: 2026-12-22T11:00:00+09:00\nend: 2026-12-22T12:00:00+09:00\nall_day: false\nattendees:\n  - kim@acme.co.kr\n---\n",
    )
    .unwrap();
    std::fs::write(
        events.join("2026-12-22 먼 일정.md"),
        "---\ntitle: \"먼 일정\"\nstart: 2026-12-22T20:00:00+09:00\nall_day: false\n---\n",
    )
    .unwrap();
    std::fs::write(events.join("2026-12-22 종일.md"), "---\ntitle: \"종일\"\nstart: 2026-12-22\nall_day: true\n---\n")
        .unwrap();

    let raw = paths.raw().join("lorelog");
    std::fs::create_dir_all(&raw).unwrap();
    let call = (at - chrono::Duration::hours(5)).timestamp_millis();
    let old = (at - chrono::Duration::hours(60)).timestamp_millis();
    std::fs::write(
        raw.join("2026-12-22.ndjson"),
        format!("{{\"type\":\"comm\",\"ts\":{call},\"party_name\":\"박과장\"}}\n"),
    )
    .unwrap();
    std::fs::write(
        raw.join("2026-12-19.ndjson"),
        format!("{{\"type\":\"comm\",\"ts\":{old},\"party_name\":\"오래된사람\"}}\n"),
    )
    .unwrap();

    let hints = gather(&paths, at);
    assert_eq!(&hints[..4], &["금형 견적 회의", "김담당", "에이크미", "박과장"], "{hints:?}");
    assert_eq!(hints[4], "지멘스", "the most common company next");
    assert!(hints.contains(&"이대리".to_string()), "then the rest of the book: {hints:?}");
    for not in ["먼 일정", "종일", "오래된사람", "a@b.com"] {
        assert!(!hints.contains(&not.to_string()), "{not} should not be a hint: {hints:?}");
    }
    assert_eq!(hints.iter().filter(|h| *h == "박과장").count(), 1, "each name once");
}

#[test]
fn an_empty_vault_gives_no_hints() {
    let dir = tempfile::tempdir().unwrap();
    let paths = Paths::under(dir.path());
    assert!(gather(&paths, Local::now()).is_empty());
}

#[test]
fn a_word_the_user_fixed_is_a_hint_after_the_calls() {
    use life_server::assistant::corrections::{Correction, Ref, keep};
    let dir = tempfile::tempdir().unwrap();
    let paths = Paths::under(dir.path());
    let at = Local::now();
    let snap = at.timestamp_millis();
    let book = serde_json::json!({"type": "contact", "snap": snap, "ts": snap, "name": "이대리", "phones": ["010-5555-6666"], "orgs": ["에이크미"]});
    RawStore::new(&paths.data).store("contacts", &book.to_string(), "personal").unwrap();
    let raw = paths.raw().join("lorelog");
    std::fs::create_dir_all(&raw).unwrap();
    let call = (at - chrono::Duration::hours(1)).timestamp_millis();
    std::fs::write(
        raw.join(format!("{}.ndjson", at.format("%Y-%m-%d"))),
        format!("{{\"type\":\"comm\",\"ts\":{call},\"party_name\":\"박과장\"}}\n"),
    )
    .unwrap();
    let day = at.format("%Y-%m-%d").to_string();
    for (w, r, refers) in [
        ("디팜스택과 통화했다", "디팜스테크와 통화했다", Ref::Summary(day.clone())),
        ("그 요청", "답함", Ref::Summary(day.clone())),
    ] {
        keep(&paths, &Correction::new(w, r, refers).unwrap()).unwrap();
    }

    let hints = gather(&paths, at);
    assert_eq!(&hints[..3], &["박과장", "디팜스테크", "에이크미"], "{hints:?}");
    assert!(!hints.contains(&"답함".to_string()), "{hints:?}");
}
