//! The assistant's HTTP API: the day's draft, the user's words, chat, senders, to-dos, speech.
//! Ported from the Python server's test_ingest_http.py (the assistant part).
mod common;

use std::time::Duration;

use common::{FakeModel, Server};
use serde_json::json;

#[test]
fn every_assistant_route_needs_the_token() {
    let s = Server::start();
    for (method, path) in [
        ("GET", "/todos"),
        ("GET", "/diary/senders"),
        ("GET", "/diary/2026-01-01"),
        ("POST", "/todos"),
        ("POST", "/transcribe"),
        ("GET", "/diary/allow"),
        ("GET", "/diary/2026-01-01/chat"),
    ] {
        assert_eq!(s.call(method, path, Some(b"{}"), &[], Some("wrong")).0, 401, "{path}");
    }
}

#[test]
fn the_allow_list_is_readable_so_the_screen_keeps_rules_it_cannot_show() {
    let s = Server::start();
    assert_eq!(
        s.post_json("/diary/senders", &json!({"allow": ["카카오톡: 홍길동", "앱: *"]})),
        (200, json!({"saved": true}))
    );
    assert_eq!(s.get("/diary/allow"), (200, json!({"allow": ["앱: *", "카카오톡: 홍길동"]})));
    assert_eq!(s.post("/diary/senders", b"not json").0, 400);
    assert_eq!(s.get("/diary/senders"), (200, json!([])));
}

#[test]
fn a_todo_is_added_finished_and_listed() {
    let s = Server::start();
    assert_eq!(s.post_json("/todos", &json!({"text": "  "})).0, 400);
    assert_eq!(s.post_json("/todos", &json!({"text": "A 님께 견적 보내기"})), (200, json!({"ok": true})));
    let (_, view) = s.get("/todos");
    let item = view["open"].as_array().unwrap().iter().find(|i| i["title"] == "A 님께 견적 보내기").unwrap().clone();
    assert_eq!(view["extracting"], false);
    let id = item["id"].as_str().unwrap();
    assert_eq!(s.post_json(&format!("/todos/{id}"), &json!({"action": "bogus"})).0, 400);
    assert_eq!(s.post_json(&format!("/todos/{id}"), &json!({"action": "done"})), (200, json!({"ok": true})));
    assert_eq!(s.post_json("/todos/0000000000", &json!({"action": "done"})).0, 404);
    let (_, view) = s.get("/todos");
    assert_eq!(view["done"][0]["title"], "A 님께 견적 보내기");
}

#[test]
fn a_proposal_is_listed_apart_and_opens_only_when_accepted() {
    let s = Server::start();
    let item = json!({"id": "abc1234567", "title": "견적 보내기", "source": "메일", "due": "", "status": "proposed",
                      "day": "2026-10-28", "thread": "", "created": 0});
    std::fs::create_dir_all(s.paths.todo_file().parent().unwrap()).unwrap();
    std::fs::write(s.paths.todo_file(), json!({"items": [item], "last_extract": 0}).to_string()).unwrap();
    let (_, view) = s.get("/todos");
    assert_eq!(
        (view["proposed"][0]["title"].as_str(), view["open"].as_array().unwrap().len()),
        (Some("견적 보내기"), 0)
    );
    assert_eq!(s.post_json("/todos/abc1234567", &json!({"action": "reopen"})).0, 409);
    assert_eq!(s.post_json("/todos/abc1234567", &json!({"action": "accept"})), (200, json!({"ok": true})));
    let (_, view) = s.get("/todos");
    assert_eq!(
        (view["proposed"].as_array().unwrap().len(), view["open"][0]["title"].as_str()),
        (0, Some("견적 보내기"))
    );
    assert_eq!(s.post_json("/todos/abc1234567", &json!({"action": "accept"})).0, 409);
}

#[test]
fn the_users_words_are_saved_and_an_empty_chat_message_is_refused() {
    let s = Server::start();
    assert_eq!(s.post_json("/diary/2026-02-02", &json!({"reflection": "좋은 하루"})), (200, json!({"saved": true})));
    assert_eq!(s.get("/diary/2026-02-02/chat"), (200, json!({"messages": []})));
    assert_eq!(s.post_json("/diary/2026-02-02/chat", &json!({"message": "   "})).0, 400);
    assert_eq!(s.post_json("/diary/2026-02-02/chat", &json!({"text": "no message"})).0, 400);
    assert_eq!(s.post("/diary/2026-02-02", b"{broken").0, 400);
    let note = std::fs::read_to_string(s.paths.vault.join("Diary/2026-02-02.md")).unwrap();
    assert!(note.contains("## 회고\n좋은 하루"));
}

#[test]
fn a_chat_message_is_answered_and_both_turns_are_kept() {
    let model = FakeModel::plain();
    let s = Server::start_full(1 << 20, model.clone());
    assert_eq!(
        s.post_json("/diary/2026-02-03/chat", &json!({"message": "오늘 좀 바빴어"})),
        (200, json!({"reply": "네, 확인했어요."}))
    );
    let asked = model.last();
    assert!(asked[0]["content"].as_str().unwrap().contains("[오늘 기록]\n## 일정"));
    assert_eq!(asked.last().unwrap()["content"], "오늘 좀 바빴어");
    assert_eq!(
        s.get("/diary/2026-02-03/chat").1["messages"],
        json!([{"role": "user", "text": "오늘 좀 바빴어"}, {"role": "assistant", "text": "네, 확인했어요."}])
    );
    let (_, ok) = s.post_json("/diary/2026-02-03/chat", &json!({"message": "20분 했어", "wrong": "10초 통화"}));
    assert_eq!(ok["reply"], "네, 확인했어요.");
    let history = s.get("/diary/2026-02-03/chat").1;
    assert_eq!(history["messages"][2], json!({"role": "user", "text": "20분 했어", "wrong": "10초 통화"}));
}

#[test]
fn a_chat_answer_carries_the_records_it_quoted_and_older_answers_stay_as_they_were() {
    use life_server::assistant::recall::{Recalled, Source};
    let dir = tempfile::tempdir().unwrap();
    let paths = life_server::config::Paths::under(dir.path());
    let mut app = life_server::http::App::with(
        paths.clone(),
        common::TOKEN,
        "personal",
        1 << 20,
        FakeModel::plain(),
        std::sync::Arc::new(common::FakeSpeech),
    );
    app.recall = std::sync::Arc::new(|message: &str, _: &str, _: &[String], _: Option<&str>, _| {
        message.contains("견적").then(|| Recalled {
            section: "- 2026-03-05 [보낸 메일] 배관 교체 견적: 배관 견적 보냅니다".into(),
            sources: vec![Source {
                day: "2026-03-05".into(),
                kind: "보낸 메일".into(),
                title: "배관 교체 견적".into(),
                refers: "Mail/2026/q3.md".into(),
            }],
            asking: None,
        })
    });
    let s = Server::run(dir, paths, std::sync::Arc::new(app));
    assert_eq!(
        s.post_json("/diary/2026-02-05/chat", &json!({"message": "배관 견적 어떻게 됐지"})),
        (
            200,
            json!({"reply": "네, 확인했어요.", "sources": [{"day": "2026-03-05", "kind": "보낸 메일",
                   "title": "배관 교체 견적", "ref": "Mail/2026/q3.md"}]})
        )
    );
    assert_eq!(
        s.post_json("/diary/2026-02-05/chat", &json!({"message": "오늘 좀 바빴어"})),
        (200, json!({"reply": "네, 확인했어요."})),
        "nothing looked up: no sources"
    );
    // opened again later, the answer still shows what it quoted; an answer that quoted nothing has no `sources`
    let (status, hist) = s.get("/diary/2026-02-05/chat");
    assert_eq!(status, 200);
    let m = hist["messages"].as_array().unwrap();
    assert_eq!(m.len(), 4, "{m:?}");
    assert_eq!(
        m[1],
        json!({"role": "assistant", "text": "네, 확인했어요.", "sources": [{"day": "2026-03-05", "kind": "보낸 메일",
               "title": "배관 교체 견적", "ref": "Mail/2026/q3.md"}]})
    );
    assert_eq!(m[3], json!({"role": "assistant", "text": "네, 확인했어요."}));
}

#[test]
fn a_failing_model_is_a_502_with_the_reason() {
    let s = Server::start_full(1 << 20, FakeModel::new(|_| anyhow::bail!("model down")));
    let (status, body) = s.post_json("/diary/2026-02-04/chat", &json!({"message": "안녕"}));
    assert_eq!(status, 502);
    assert!(body["error"].as_str().unwrap().starts_with("chat failed: model down"));
}

#[test]
fn a_draft_failure_is_reported_once_then_a_retry_is_allowed() {
    let s = Server::start();
    let app_jobs = s.jobs();
    app_jobs.set_failed("2026-03-03", "LLM request failed: down");
    assert_eq!(s.get("/diary/2026-03-03"), (502, json!({"error": "LLM request failed: down"})));
    assert!(!app_jobs.pending("2026-03-03"));
}

#[test]
fn a_missing_draft_is_made_in_the_background_then_served() {
    let s = Server::start();
    assert_eq!(s.get("/diary/2026-04-04"), (202, json!({"status": "generating"})));
    let mut served = None;
    for _ in 0..100 {
        let (status, body) = s.get("/diary/2026-04-04");
        if status == 200 {
            served = Some(body);
            break;
        }
        std::thread::sleep(Duration::from_millis(20));
    }
    let body = served.expect("the draft is served once made");
    assert_eq!(body["summary"], json!(["오전 9시 회의가 있었어요."]));
    assert_eq!(body["question"], "어떠셨어요?");
    assert_eq!(
        s.get("/diary/2026-04-04?refresh=1"),
        (202, json!({"status": "generating"})),
        "a refresh makes it again"
    );
    assert_eq!(s.get("/diary/2026-04-04?other=1").0, 404);
}

#[test]
fn speech_is_transcribed_and_a_failure_names_only_its_kind() {
    let s = Server::start();
    assert_eq!(
        s.post("/transcribe", b"wavdata"),
        (200, json!({"text": "7바이트 들음", "by": {"provider": "fake", "model": "m"}}))
    );
    assert_eq!(s.post("/transcribe", b""), (413, json!({"error": "too large or empty", "max_bytes": 1 << 20})));
    let (status, body) = s.post("/transcribe", b"broken");
    assert_eq!(status, 502);
    assert!(body["error"].as_str().unwrap().starts_with("asr failed: "));
    assert_eq!(s.post("/transcribe", b"nobody"), (502, json!({"error": "asr failed: AllFailed"})));
}

#[test]
fn who_wrote_it_down_is_noted_without_the_audio_or_the_text() {
    let s = Server::start();
    s.post("/transcribe", b"wavdata");
    s.post("/transcribe", b"nobody");
    let dir = s.paths.raw().join("asr");
    let text: String =
        std::fs::read_dir(&dir).unwrap().map(|e| std::fs::read_to_string(e.unwrap().path()).unwrap()).collect();
    let lines: Vec<serde_json::Value> = text.lines().map(|l| serde_json::from_str(l).unwrap()).collect();
    assert_eq!(lines.len(), 2, "{text}");
    let ok = lines.iter().find(|l| l["ok"] == true).unwrap();
    assert_eq!(ok["hints_sent"], 0, "an empty vault has no names");
    assert_eq!(
        (ok["provider"].as_str(), ok["model"].as_str(), ok["chars"].as_u64()),
        (Some("fake"), Some("m"), Some(7))
    );
    assert_eq!(ok["bytes"], 7);
    let failed = lines.iter().find(|l| l["ok"] == false).unwrap();
    assert_eq!(failed["error"], "AllFailed");
    assert_eq!(failed["skipped"], json!(["밖: 외부 전송 꺼짐", "집: HTTP 503"]));
    assert!(!text.contains("들음") && !text.contains("wavdata"), "no text or audio is kept: {text}");
}

// ---------- "틀렸어": one pair wherever it is said (#10) ----------

/// The corrections kept so far: `{wrong, right, ref}` of each line of `raw/corrections/`.
fn kept(s: &Server) -> Vec<serde_json::Value> {
    let mut out = Vec::new();
    for f in std::fs::read_dir(s.paths.raw().join("corrections"))
        .map(|d| d.flatten().collect::<Vec<_>>())
        .unwrap_or_default()
    {
        for l in std::fs::read_to_string(f.path()).unwrap().lines() {
            let v: serde_json::Value = serde_json::from_str(l).unwrap();
            assert_eq!(v["type"], "correction");
            assert!(v["ts"].as_i64().is_some_and(|t| t > 0));
            out.push(json!({"wrong": v["wrong"], "right": v["right"], "ref": v["ref"]}));
        }
    }
    out
}

#[test]
fn a_todo_said_wrong_is_renamed_and_the_reply_says_what_changed() {
    let s = Server::start();
    s.post_json("/todos", &json!({"text": "A 님께 견적 보내기"}));
    let id = s.get("/todos").1["open"][0]["id"].as_str().unwrap().to_string();
    let fix = json!({"wrong": "A 님께 견적 보내기", "right": "B 님께 견적 보내기", "ref": format!("todo:{id}")});
    assert_eq!(
        s.post_json("/corrections", &fix),
        (200, json!({"saved": true, "changed": "할 일을 바꿨어요: A 님께 견적 보내기 → B 님께 견적 보내기"}))
    );
    assert_eq!(s.get("/todos").1["open"][0]["title"], "B 님께 견적 보내기");
    assert_eq!(kept(&s), [fix]);
    assert_eq!(s.post_json("/corrections", &json!({"wrong": "x", "right": "y", "ref": "todo:0000000000"})).0, 404);
    for bad in [
        json!({"wrong": "x", "right": "  ", "ref": format!("todo:{id}")}),
        json!({"wrong": "x", "right": "y", "ref": "elsewhere:1"}),
        json!({"wrong": "x", "right": "y"}),
    ] {
        assert_eq!(s.post_json("/corrections", &bad).0, 400, "{bad}");
    }
    assert_eq!(kept(&s).len(), 1, "nothing kept of a refused one");
}

#[test]
fn a_summary_sentence_corrected_in_chat_is_one_pair_and_said_back_in_one_line() {
    let s = Server::start_full(1 << 20, FakeModel::plain());
    let (status, body) = s.post_json("/diary/2026-02-03/chat", &json!({"message": "20분 했어", "wrong": "10초 통화"}));
    assert_eq!(status, 200);
    assert_eq!(body["changed"], "정리를 고쳤어요: 10초 통화 → 20분 했어 (다시 정리할 때 반영해요)");
    assert_eq!(kept(&s), [json!({"wrong": "10초 통화", "right": "20분 했어", "ref": "summary:2026-02-03"})]);
    let note = std::fs::read_to_string(s.paths.vault.join("Diary/2026-02-03.md")).unwrap();
    assert!(note.contains("- 10초 통화 → 20분 했어"), "the day's note keeps it too");
    assert!(s.post_json("/diary/2026-02-03/chat", &json!({"message": "고마워"})).1.get("changed").is_none());
}

#[test]
fn an_answer_said_wrong_is_kept_and_the_next_answer_is_given_with_it() {
    let model = FakeModel::plain();
    let s = Server::start_full(1 << 20, model.clone());
    let (_, body) = s.post_json(
        "/diary/2026-02-05/chat",
        &json!({"message": "회의는 3시였어", "wrong": "회의는 2시였어요", "about": "answer"}),
    );
    assert_eq!(body["changed"], "답을 고쳤어요: 회의는 2시였어요 → 회의는 3시였어 (오늘 대화에 반영해요)");
    assert_eq!(kept(&s), [json!({"wrong": "회의는 2시였어요", "right": "회의는 3시였어", "ref": "chat:2026-02-05"})]);
    assert_eq!(
        s.get("/diary/2026-02-05/chat").1["messages"][0],
        json!({"role": "user", "text": "회의는 3시였어", "wrong": "회의는 2시였어요", "about": "answer"})
    );
    s.post_json("/diary/2026-02-05/chat", &json!({"message": "회의 몇 시였지?"}));
    let system = model.last()[0]["content"].as_str().unwrap().to_string();
    assert!(system.contains("[사용자가 고쳐 준 것]\n- 회의는 2시였어요 → 회의는 3시였어"), "{system}");
    assert_eq!(s.post_json("/diary/2026-02-05/chat", &json!({"message": "x", "wrong": "y", "about": "?"})).0, 400);
}

#[test]
fn the_days_summary_is_made_again_with_what_the_user_corrected() {
    let model = FakeModel::new(|_| Ok(r#"{"summary": "오전 9시 통화했어요.", "question": "어떠셨어요?"}"#.into()));
    let s = Server::start_full(1 << 20, model.clone());
    s.post_json("/corrections", &json!({"wrong": "10초 통화", "right": "20분 통화했어", "ref": "summary:2026-02-06"}));
    life_server::assistant::summary::generate(&s.paths, model.as_ref(), "2026-02-06", true).unwrap();
    let asked = model.last().last().unwrap()["content"].as_str().unwrap().to_string();
    assert!(asked.contains("[사용자가 고쳐 준 것]\n- 10초 통화 → 20분 통화했어"), "{asked}");
}
