//! Running the receiving server inside another program (the desktop app): its settings in ingest.env, a token made
//! on first use, which addresses count as the tailnet, and starting and stopping it in-process.
use std::collections::BTreeMap;
use std::net::IpAddr;
use std::sync::Arc;

use life_server::config::Paths;
use life_server::host::{self, IngestSettings, Models};
use life_server::speech::Kind;

fn map(pairs: &[(&str, &str)]) -> BTreeMap<String, String> {
    pairs.iter().map(|(k, v)| (k.to_string(), v.to_string())).collect()
}

#[test]
fn ingest_settings_have_the_old_defaults_and_refuse_a_short_token() {
    let s = IngestSettings::from_map(&map(&[("INGEST_TOKEN", "0123456789abcdef")])).unwrap();
    assert_eq!(s.bind, vec!["127.0.0.1".parse::<IpAddr>().unwrap()]);
    assert_eq!((s.port, s.max_bytes, s.cls.as_str()), (8765, 20 * 1024 * 1024, "personal"));
    assert_eq!((s.cert.as_deref(), s.key.as_deref()), (None, None));

    let s = IngestSettings::from_map(&map(&[
        ("INGEST_TOKEN", "0123456789abcdef"),
        ("INGEST_BIND", "100.101.1.2"),
        ("INGEST_PORT", "9000"),
        ("INGEST_MAX_MB", "1.5"),
        ("INGEST_CLASS", "work"),
        ("INGEST_CERT", "/c.pem"),
        ("INGEST_KEY", ""),
    ]))
    .unwrap();
    assert_eq!(
        (s.bind.clone(), s.port, s.max_bytes),
        (vec!["100.101.1.2".parse::<IpAddr>().unwrap()], 9000, 1_572_864)
    );
    assert_eq!((s.cls.as_str(), s.cert.as_deref(), s.key.as_deref()), ("work", Some("/c.pem"), None));

    let short = IngestSettings::from_map(&map(&[("INGEST_TOKEN", "short")])).unwrap_err();
    assert!(short.contains("INGEST_TOKEN"), "{short}");
    assert!(IngestSettings::from_map(&map(&[("INGEST_TOKEN", "0123456789abcdef"), ("INGEST_BIND", "x")])).is_err());
    assert!(IngestSettings::from_map(&map(&[("INGEST_TOKEN", "0123456789abcdef"), ("INGEST_PORT", "y")])).is_err());
}

#[test]
fn ingest_bind_may_list_several_addresses() {
    let bind = |v: &str| IngestSettings::from_map(&map(&[("INGEST_TOKEN", "0123456789abcdef"), ("INGEST_BIND", v)]));
    let ips = |l: &[&str]| l.iter().map(|a| a.parse::<IpAddr>().unwrap()).collect::<Vec<_>>();
    assert_eq!(bind("100.101.171.95,192.168.0.20").unwrap().bind, ips(&["100.101.171.95", "192.168.0.20"]));
    assert_eq!(bind(" 100.101.171.95 , 192.168.0.20 ,").unwrap().bind, ips(&["100.101.171.95", "192.168.0.20"]));
    assert_eq!(bind("127.0.0.1,127.0.0.1").unwrap().bind, ips(&["127.0.0.1"]), "an address twice is bound once");
    assert_eq!(bind("::1").unwrap().bind, ips(&["::1"]));
    for bad in ["", ",", "100.101.171.95,x", "192.168.0.20:8765"] {
        let e = bind(bad).unwrap_err();
        assert!(e.contains("INGEST_BIND"), "{bad}: {e}");
    }
}

#[test]
fn same_network_addresses_are_the_private_ipv4_ranges() {
    let ip = |s: &str| s.parse::<IpAddr>().unwrap();
    for ok in ["10.0.0.1", "10.255.255.255", "172.16.0.1", "172.31.255.255", "192.168.0.1", "192.168.100.3"] {
        assert!(host::is_private_lan_ip(ip(ok)), "{ok}");
    }
    for bad in [
        "172.15.255.255",
        "172.32.0.0",
        "192.169.0.1",
        "11.0.0.1",
        "169.254.1.1",
        "0.0.0.0",
        "127.0.0.1",
        "100.64.0.1",
        "8.8.8.8",
        "fd00::1",
        "fe80::1",
        "::ffff:192.168.0.1",
    ] {
        assert!(!host::is_private_lan_ip(ip(bad)), "{bad}");
    }
}

#[test]
fn model_addresses_come_from_the_file_and_the_environment_wins() {
    let file = map(&[("LIFE_LLM_URL", "http://file/v1"), ("LIFE_LLM_MODEL", "m1")]);
    let env = map(&[("LIFE_LLM_MODEL", "m2"), ("LIFE_ASR_URL", ""), ("LIFE_LLM_URL", "")]);
    let m = Models::from_maps(&file, &env);
    assert_eq!(
        (m.chat_url.as_str(), m.chat_model.as_str()),
        ("http://file/v1", "m2"),
        "an empty variable hides nothing"
    );
    assert_eq!((m.asr_url.as_str(), m.asr_model.as_str()), ("", ""), "an empty variable is not a setting");
}

#[test]
fn speech_providers_are_the_numbered_ones_in_order_then_the_old_address() {
    let file = map(&[
        ("LIFE_ASR_URL", "http://gungbuntu:8000/v1/audio/transcriptions"),
        ("LIFE_ASR_MODEL", "whisper"),
        ("LIFE_ASR_10_URL", "https://api.example.com/v1"),
        ("LIFE_ASR_10_KIND", "chat"),
        ("LIFE_ASR_10_MODEL", "audio-model"),
        ("LIFE_ASR_10_KEY", "sk-file"),
        ("LIFE_ASR_10_SEND_OUT", "yes"),
        ("LIFE_ASR_10_NAME", "밖의 모델"),
        ("LIFE_ASR_2_URL", "https://stt.example.com/v1/audio/transcriptions"),
        ("LIFE_ASR_2_TIMEOUT", "30"),
        ("LIFE_ASR_3_URL", "http://127.0.0.1:9000/x"),
        ("LIFE_ASR_3_KIND", "gemini"),
        ("LIFE_ASR_4_MODEL", "no address"),
    ]);
    let env = map(&[("LIFE_ASR_10_KEY", "sk-env")]);
    let m = Models::from_maps(&file, &env);
    let chain = m.speech();
    let names: Vec<&str> = chain.providers.iter().map(|p| p.name.as_str()).collect();
    assert_eq!(names, vec!["ASR 2", "밖의 모델", "LIFE_ASR"], "by number, an unknown kind and no address left out");
    let p2 = &chain.providers[0];
    assert_eq!((p2.kind, p2.send_out, p2.timeout.as_secs()), (Kind::Transcriptions, false, 30));
    assert!(!p2.allowed(), "outside and not turned on");
    let p10 = &chain.providers[1];
    assert_eq!(
        (p10.kind, p10.key.as_deref(), p10.send_out),
        (Kind::Chat, Some("sk-env"), true),
        "the environment wins"
    );
    assert!(p10.allowed());
    let old = &chain.providers[2];
    assert_eq!(
        (old.url.as_str(), old.model.as_str(), old.key.as_deref()),
        ("http://gungbuntu:8000/v1/audio/transcriptions", "whisper", None)
    );
    assert!(old.allowed(), "the address the user always set is asked as before");

    let only_old =
        Models::from_maps(&map(&[("LIFE_ASR_URL", "https://asr.example.com/x"), ("LIFE_ASR_KEY", "k")]), &map(&[]));
    let c = only_old.speech();
    assert_eq!(c.providers.len(), 1);
    assert!(c.providers[0].allowed(), "an old https address keeps working");
    assert_eq!(c.providers[0].key.as_deref(), Some("k"));
    assert!(Models::default().speech().providers.is_empty());
}

#[test]
fn hints_go_out_only_where_turned_on_and_listed_words_come_first() {
    let file = map(&[
        ("LIFE_ASR_HINTS", "Ultivis, MODIA ,, Ultivis"),
        ("LIFE_ASR_1_URL", "https://api.example.com/v1"),
        ("LIFE_ASR_1_KIND", "chat"),
        ("LIFE_ASR_1_SEND_OUT", "yes"),
        ("LIFE_ASR_2_URL", "https://stt.example.com/x"),
        ("LIFE_ASR_2_SEND_OUT", "yes"),
        ("LIFE_ASR_2_SEND_HINTS", "yes"),
        ("LIFE_ASR_2_HINT_CHARS", "50"),
        ("LIFE_ASR_URL", "https://asr.example.com/x"),
    ]);
    let chain = Models::from_maps(&file, &map(&[])).speech();
    assert_eq!(chain.words, vec!["Ultivis", "MODIA"], "listed words, cleaned, each once");
    let [chat, stt, old] = &chain.providers[..] else { panic!("{:?}", chain.providers) };
    assert_eq!((chat.send_hints, chat.hint_chars), (false, 600), "audio on, hints off by default");
    assert_eq!((stt.send_hints, stt.hint_chars), (true, 50));
    assert_eq!((old.send_hints, old.hint_chars), (false, 200), "the old address keeps its hints at home");
    let names = vec!["궁정원".to_string()];
    assert!(chat.hints_for(&names).is_empty() && old.hints_for(&names).is_empty());
    assert_eq!(stt.hints_for(&names), names);
}

#[test]
fn keys_and_extra_providers_never_reach_the_settings_screen() {
    let m = Models::from_maps(
        &map(&[("LIFE_ASR_KEY", "sk-old"), ("LIFE_ASR_1_URL", "http://x/a"), ("LIFE_ASR_1_KEY", "sk-new")]),
        &map(&[]),
    );
    let shown = serde_json::to_string(&m).unwrap();
    assert!(!shown.contains("sk-"), "{shown}");
    let back: Models = serde_json::from_str(&shown).unwrap();
    assert!(back.asr_more.is_empty() && back.asr_key.is_empty());
}

#[test]
fn saving_the_screen_keeps_the_extra_speech_providers() {
    let dir = tempfile::tempdir().unwrap();
    let paths = Paths::under(dir.path());
    let file = host::ingest_env(&paths);
    std::fs::create_dir_all(file.parent().unwrap()).unwrap();
    std::fs::write(&file, "LIFE_ASR_1_URL=http://127.0.0.1:9/x\nLIFE_ASR_1_KEY=sk-keep\nLIFE_ASR_KEY=sk-old\n")
        .unwrap();
    let mut m = host::saved_models(&paths);
    m.asr_url = "http://127.0.0.1:8/y".into();
    host::save_models(&paths, &m).unwrap();
    let text = std::fs::read_to_string(&file).unwrap();
    assert!(text.contains("LIFE_ASR_1_KEY=sk-keep") && text.contains("LIFE_ASR_KEY=sk-old"), "{text}");
    assert_eq!(host::saved_models(&paths).speech().providers.len(), 2);
}

#[test]
fn a_token_is_made_once_and_other_settings_are_kept() {
    let dir = tempfile::tempdir().unwrap();
    let paths = Paths::under(dir.path());
    let first = host::ensure_token(&paths).unwrap();
    assert!(first.len() >= 32 && first.chars().all(|c| c.is_ascii_hexdigit()), "{first}");
    assert_eq!(host::ensure_token(&paths).unwrap(), first, "kept, not made again");
    let file = host::ingest_env(&paths);
    std::fs::write(&file, "INGEST_PORT=9001\nINGEST_TOKEN=short\n").unwrap();
    let made = host::ensure_token(&paths).unwrap();
    assert_ne!(made, "short", "a token too short to use is replaced");
    let text = std::fs::read_to_string(&file).unwrap();
    assert!(text.contains("INGEST_PORT=9001") && text.contains(&format!("INGEST_TOKEN={made}")), "{text}");
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        assert_eq!(std::fs::metadata(&file).unwrap().permissions().mode() & 0o777, 0o600);
    }
}

#[test]
fn a_replaced_token_is_new_kept_private_and_the_old_file_is_backed_up() {
    let dir = tempfile::tempdir().unwrap();
    let paths = Paths::under(dir.path());
    let old = host::ensure_token(&paths).unwrap();
    let file = host::ingest_env(&paths);
    let text = std::fs::read_to_string(&file).unwrap();
    std::fs::write(&file, format!("# mine\nINGEST_PORT=9001\n{text}")).unwrap();

    let new = host::replace_token(&paths).unwrap();
    assert_ne!(new, old);
    assert!(new.len() == old.len() && new.chars().all(|c| c.is_ascii_hexdigit()), "same strength: {new}");
    assert_eq!(host::ensure_token(&paths).unwrap(), new, "the file holds the new one");
    let text = std::fs::read_to_string(&file).unwrap();
    assert!(text.contains("# mine\nINGEST_PORT=9001\n") && !text.contains(&old), "{text}");
    let bak = host::token_backup(&paths);
    assert_eq!(bak, paths.conf.join("ingest.env.bak-token"));
    assert!(std::fs::read_to_string(&bak).unwrap().contains(&format!("INGEST_TOKEN={old}")));
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        for f in [&file, &bak] {
            assert_eq!(std::fs::metadata(f).unwrap().permissions().mode() & 0o777, 0o600, "{}", f.display());
        }
    }
    assert!(host::replace_token(&Paths::under(&dir.path().join("none"))).is_err(), "no ingest.env: nothing made");
}

#[test]
fn a_running_server_takes_a_new_token_and_refuses_the_old_one_at_once() {
    let dir = tempfile::tempdir().unwrap();
    let rt = tokio::runtime::Runtime::new().unwrap();
    let settings =
        IngestSettings::from_map(&map(&[("INGEST_TOKEN", "0123456789abcdef"), ("INGEST_PORT", "0")])).unwrap();
    let app = Arc::new(Models::default().app(Paths::under(dir.path()), &settings));
    let running = host::start(rt.handle(), app.clone(), settings.port, &["127.0.0.1".parse().unwrap()]);
    let todos = format!("http://{}/todos", running.listening()[0]);
    let call = |t: &str| ureq::get(&todos).header("Authorization", format!("Bearer {t}")).call().map(|r| r.status());
    assert_eq!(call("0123456789abcdef").unwrap(), 200);
    app.set_token("fedcba9876543210fedcba");
    assert_eq!(call("0123456789abcdef").unwrap_err().to_string(), "http status: 401", "the old token stops working");
    assert_eq!(call("fedcba9876543210fedcba").unwrap(), 200);
    running.stop();
}

#[test]
fn tailnet_addresses_are_the_cgnat_range_and_the_tailscale_ula() {
    let ip = |s: &str| s.parse::<IpAddr>().unwrap();
    assert!(host::is_tailnet_ip(ip("100.101.171.95")));
    assert!(host::is_tailnet_ip(ip("100.64.0.1")));
    assert!(host::is_tailnet_ip(ip("100.127.255.254")));
    assert!(!host::is_tailnet_ip(ip("100.128.0.1")));
    assert!(!host::is_tailnet_ip(ip("192.168.0.2")));
    assert!(host::is_tailnet_ip(ip("fd7a:115c:a1e0::1")));
    assert!(!host::is_tailnet_ip(ip("fd00::1")));
    assert!(!host::is_tailnet_ip(ip("127.0.0.1")));
}

#[test]
fn the_server_starts_on_the_given_addresses_and_stops() {
    let dir = tempfile::tempdir().unwrap();
    let paths = Paths::under(dir.path());
    let rt = tokio::runtime::Runtime::new().unwrap();
    let settings =
        IngestSettings::from_map(&map(&[("INGEST_TOKEN", "0123456789abcdef"), ("INGEST_PORT", "0")])).unwrap();
    let app = Arc::new(Models::default().app(paths, &settings));
    let running = host::start(rt.handle(), app, settings.port, &["127.0.0.1".parse().unwrap()]);
    let addr = running.listening()[0];
    let url = format!("http://{addr}/healthz");
    let body: String = ureq::get(&url).call().unwrap().body_mut().read_to_string().unwrap();
    assert_eq!(body, r#"{"ok":true}"#);
    let todos = format!("http://{addr}/todos");
    assert_eq!(ureq::get(&todos).call().unwrap_err().to_string(), "http status: 401");
    let ok = ureq::get(&todos).header("Authorization", "Bearer 0123456789abcdef").call().unwrap();
    assert_eq!(ok.status(), 200);
    running.stop();
    std::thread::sleep(std::time::Duration::from_millis(300));
    assert!(ureq::get(&url).call().is_err(), "nothing listens after stop");
}

#[test]
fn an_address_that_cannot_be_bound_is_reported_and_the_others_still_serve() {
    let dir = tempfile::tempdir().unwrap();
    let rt = tokio::runtime::Runtime::new().unwrap();
    let settings =
        IngestSettings::from_map(&map(&[("INGEST_TOKEN", "0123456789abcdef"), ("INGEST_PORT", "0")])).unwrap();
    let addrs: [IpAddr; 2] = ["127.0.0.1".parse().unwrap(), "192.0.2.1".parse().unwrap()]; // TEST-NET: not ours
    let app = Arc::new(Models::default().app(Paths::under(dir.path()), &settings));
    let running = host::start(rt.handle(), app, settings.port, &addrs);
    assert_eq!(running.listening().len(), 1);
    let failed = running.failed();
    assert_eq!(failed.len(), 1);
    assert_eq!(failed[0].0, "192.0.2.1".parse::<IpAddr>().unwrap());
    running.stop();
}
