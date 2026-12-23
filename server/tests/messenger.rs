//! Chats the user exported from a messenger: read by its adapter, kept once, found by the librarian and given to the
//! day's summary, with a notification of the same message counted once.
mod common;

use std::fs;
use std::time::Duration;

use common::Server;
use life_server::assistant::context::gather_lorelog;
use life_server::collect::messenger;
use life_server::config::Paths;
use life_server::librarian::Librarian;
use life_server::store::RawStore;
use serde_json::json;

const WINDOWS: &str = "영업팀 님과 카카오톡 대화\n저장한 날짜 : 2026-10-22 09:00:00\n\n\
--------------- 2026년 10월 21일 수요일 ---------------\n\
[김과장] [오전 9:12] 디팜스테크 금형 도면 보냈어요\n\
[이대리] [오전 9:13] ㅋㅋ\n\
[이대리] [오전 9:13] ㅋㅋ\n\
[궁정원] [오후 1:00] 확인했습니다\n";

#[test]
fn an_export_is_kept_once_and_two_alike_in_a_minute_stay_two() {
    let dir = tempfile::tempdir().unwrap();
    let p = Paths::under(dir.path());
    let store = RawStore::new(&p.data);
    let first = messenger::import(&store, WINDOWS, None, None).unwrap().unwrap();
    assert_eq!((first.app, first.via, first.room.as_str()), ("카카오톡", "kakao", "영업팀"));
    assert_eq!((first.messages, first.accepted, first.duplicates), (4, 4, 0));
    let again = messenger::import(&store, WINDOWS, Some("kakao"), None).unwrap().unwrap();
    assert_eq!((again.accepted, again.duplicates), (0, 4));
    let kept = fs::read_to_string(p.raw().join("messenger/2026-10-21.ndjson")).unwrap();
    assert_eq!(kept.lines().count(), 4);
    assert!(messenger::import(&store, "그냥 글\n", None, None).unwrap().is_none());
    assert!(messenger::import(&store, WINDOWS, Some("telegram"), None).unwrap().is_none());
}

#[test]
fn an_exported_chat_reaches_the_summary_whole_and_a_notification_of_it_once() {
    let dir = tempfile::tempdir().unwrap();
    let p = Paths::under(dir.path());
    fs::create_dir_all(p.raw().join("lorelog")).unwrap();
    messenger::import(&RawStore::new(&p.data), WINDOWS, None, None).unwrap().unwrap();
    // the same message came as a notification too, and its sender is not one the user allowed
    let n = json!({"type": "notification", "pkg": "com.kakao.talk", "label": "카카오톡", "title": "김과장",
                   "text": "디팜스테크 금형 도면 보냈어요", "ts": common::ms(2026, 10, 21, 9, 12)});
    fs::write(p.raw().join("lorelog/2026-10-21.ndjson"), n.to_string()).unwrap();
    let out = gather_lorelog(&p, "2026-10-21");
    let keys: Vec<(String, usize)> = out.notif.most_common(10);
    assert_eq!(keys, [("카카오톡: 영업팀".to_string(), 4)]);
    let lines = &out.msgs["카카오톡: 영업팀"];
    assert!(lines[0].ends_with("김과장: 디팜스테크 금형 도면 보냈어요"), "{lines:?}");
    assert!(lines[3].contains("13:00 궁정원: 확인했습니다"), "{lines:?}");
}

#[test]
fn the_librarian_finds_an_exported_chat_by_its_words() {
    let dir = tempfile::tempdir().unwrap();
    let p = Paths::under(dir.path());
    for d in [p.vault.join("Mail"), p.vault.join("Events"), p.raw().join("lorelog")] {
        fs::create_dir_all(d).unwrap();
    }
    messenger::import(&RawStore::new(&p.data), WINDOWS, None, None).unwrap().unwrap();
    let mut lib = Librarian::open(&p, None, Duration::from_secs(5)).unwrap();
    lib.update(false).unwrap();
    let found = lib.search("금형 도면", 10, None).unwrap();
    let hit = found.iter().find(|h| h.to_string().contains("영업팀")).unwrap_or_else(|| panic!("{found:?}"));
    assert!(hit.to_string().contains("김과장: 디팜스테크 금형 도면 보냈어요"), "{hit}");
}

#[test]
fn the_import_endpoint_reads_the_file_and_names_a_room_the_file_does_not() {
    let s = Server::start();
    let (code, body) = s.post("/messenger/import", WINDOWS.as_bytes());
    assert_eq!(code, 200, "{body}");
    assert_eq!(body["room"], "영업팀");
    assert_eq!((body["messages"].as_u64(), body["accepted"].as_u64()), (Some(4), Some(4)));
    assert_eq!((body["first"].as_str(), body["last"].as_str()), (Some("2026-10-21"), Some("2026-10-21")));

    let mac = "Date,User,Message\n2026-10-22 10:00:00,\"박과장\",\"견적서 보내드렸습니다\"\n";
    let (code, body) = s.post("/messenger/import?from=kakao&room=%EB%B0%95%EA%B3%BC%EC%9E%A5", mac.as_bytes());
    assert_eq!(code, 200, "{body}");
    assert_eq!((body["room"].as_str(), body["accepted"].as_u64()), (Some("박과장"), Some(1)));

    assert_eq!(s.post("/messenger/import", "아무 글\n".as_bytes()).0, 400);
    assert_eq!(s.call("POST", "/messenger/import", Some(WINDOWS.as_bytes()), &[], Some("wrong")).0, 401);
}
