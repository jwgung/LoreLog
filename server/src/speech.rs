//! Speech to text through the providers the user lists, tried in order (ADR 0008).
//!
//! A provider is an address, a model, an optional key and one of two ways of asking:
//! - [`Kind::Transcriptions`]: an OpenAI-compatible `/audio/transcriptions` endpoint (a local Whisper or Qwen3-ASR
//!   server, or a hosted one). The address is the endpoint itself, as `LIFE_ASR_URL` always was.
//! - [`Kind::Chat`]: an OpenAI-compatible chat model that takes audio (`input_audio`) and is asked to write down what
//!   it hears. The address is the base, as `LIFE_LLM_URL` (the request goes to `{url}/chat/completions`).
//!
//! No company is named here: which server and model is the user's setting. A provider whose address is not on this
//! device, the tailnet or the private network gets the audio only when the user turned it on for that provider
//! ([`Provider::send_out`]). When one provider fails (limit reached, timeout, server error, refused, a broken answer)
//! the next is tried. When all fail the caller gets an error and the phone keeps the audio to send again, as before.
use std::net::IpAddr;
use std::time::{Duration, Instant};

use base64::Engine;
use serde_json::{Value, json};

use crate::host::{is_private_lan_ip, is_tailnet_ip};
use crate::llm::clean_transcript;

/// What is to be written down. `language` (e.g. `ko`), `hints` (names that may be heard) and `segments` (ask for the
/// times of each part) are passed to the provider as far as its way of asking allows.
#[derive(Clone, Copy, Debug)]
pub struct Clip<'a> {
    /// the recording, a WAV file
    pub audio: &'a [u8],
    pub language: Option<&'a str>,
    pub hints: &'a [String],
    pub segments: bool,
}

impl<'a> Clip<'a> {
    /// A Korean WAV recording with no hints and no times: what the phone sends today.
    pub fn wav(audio: &'a [u8]) -> Clip<'a> {
        Clip { audio, language: Some("ko"), hints: &[], segments: false }
    }
}

/// One timed part of a transcript, in seconds from the start of the recording.
#[derive(Clone, Debug, PartialEq, serde::Serialize)]
pub struct Segment {
    pub start: f64,
    pub end: f64,
    pub text: String,
}

/// The text and who wrote it down.
#[derive(Clone, Debug, PartialEq)]
pub struct Transcript {
    pub text: String,
    /// the provider's name in the settings
    pub provider: String,
    pub model: String,
    /// empty unless asked for and given
    pub segments: Vec<Segment>,
    /// the providers tried before this one, each as `name: why` (the why is a kind, never an address or a key)
    pub skipped: Vec<String>,
}

pub trait Speech: Send + Sync {
    /// The text of a recording.
    fn transcribe(&self, clip: &Clip) -> anyhow::Result<Transcript>;
}

/// How a provider is asked.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Kind {
    Transcriptions,
    Chat,
}

impl Kind {
    /// `transcriptions` (also the default when nothing is written) or `chat`.
    pub fn parse(s: &str) -> Option<Kind> {
        match s.trim().to_ascii_lowercase().as_str() {
            "" | "transcriptions" => Some(Kind::Transcriptions),
            "chat" => Some(Kind::Chat),
            _ => None,
        }
    }
}

/// One speech provider from the settings.
#[derive(Clone, PartialEq)]
pub struct Provider {
    pub name: String,
    pub kind: Kind,
    pub url: String,
    pub model: String,
    /// sent as `Authorization: Bearer`; never logged or shown
    pub key: Option<String>,
    /// the user turned on sending audio to this provider even though it is outside this device and their networks
    pub send_out: bool,
    /// the longest one request may take
    pub timeout: Duration,
}

impl std::fmt::Debug for Provider {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("Provider")
            .field("name", &self.name)
            .field("kind", &self.kind)
            .field("url", &self.url)
            .field("model", &self.model)
            .field("key", &self.key.as_ref().map(|_| "<hidden>"))
            .field("send_out", &self.send_out)
            .field("timeout", &self.timeout)
            .finish()
    }
}

/// Does this address stay on this device or the user's own networks? `localhost`, a name with no dot (a machine on
/// the local network), `*.local`, `*.ts.net`, a loopback address, a tailnet address (100.64.0.0/10,
/// fd7a:115c:a1e0::/48) or a private IPv4 address (10/8, 172.16/12, 192.168/16). Anything else is outside, and gets
/// the audio only when the user turned that on.
pub fn is_local(u: &str) -> bool {
    let Ok(parsed) = url::Url::parse(u.trim()) else { return false };
    match parsed.host() {
        Some(url::Host::Domain(d)) => {
            let d = d.strip_suffix('.').unwrap_or(d).to_ascii_lowercase();
            d == "localhost" || !d.contains('.') || d.ends_with(".local") || d.ends_with(".ts.net")
        }
        Some(url::Host::Ipv4(ip)) => {
            let ip = IpAddr::V4(ip);
            ip.is_loopback() || is_tailnet_ip(ip) || is_private_lan_ip(ip)
        }
        Some(url::Host::Ipv6(ip)) => ip.is_loopback() || is_tailnet_ip(IpAddr::V6(ip)),
        None => false,
    }
}

/// The instruction to a chat model. Plain: the model writes the words and nothing else.
fn chat_instruction(clip: &Clip) -> String {
    let mut s = String::from(
        "Transcribe the speech in this audio exactly as spoken. Write only the words that were said, with no \
         translation, summary, labels or notes. If there is no speech, write nothing.",
    );
    if let Some(lang) = clip.language {
        s.push_str(&format!(" The speech is mostly in the language with code \"{lang}\"."));
    }
    if !clip.hints.is_empty() {
        s.push_str(&format!(" Names that may be heard: {}.", clip.hints.join(", ")));
    }
    s
}

impl Provider {
    /// May the audio go to this provider?
    pub fn allowed(&self) -> bool {
        self.send_out || is_local(&self.url)
    }

    /// The request to a chat model (also used by the tests to check its shape).
    pub fn chat_body(&self, clip: &Clip) -> Value {
        let audio = base64::engine::general_purpose::STANDARD.encode(clip.audio);
        json!({
            "model": self.model,
            "temperature": 0,
            "messages": [{
                "role": "user",
                "content": [
                    {"type": "text", "text": chat_instruction(clip)},
                    {"type": "input_audio", "input_audio": {"data": audio, "format": "wav"}},
                ],
            }],
        })
    }

    /// The form fields of a transcription request, before the file.
    pub fn transcription_fields(&self, clip: &Clip) -> Vec<(&'static str, String)> {
        let mut f = vec![("model", self.model.clone())];
        if let Some(lang) = clip.language {
            f.push(("language", lang.to_string()));
        }
        if !clip.hints.is_empty() {
            f.push(("prompt", clip.hints.join(", ")));
        }
        if clip.segments {
            f.push(("response_format", "verbose_json".into()));
            f.push(("timestamp_granularities[]", "segment".into()));
        }
        f
    }

    fn agent(&self, timeout: Duration) -> ureq::Agent {
        ureq::Agent::config_builder().timeout_global(Some(timeout)).build().into()
    }

    /// Ask this provider once, waiting at most `timeout`.
    pub fn call(&self, clip: &Clip, timeout: Duration) -> anyhow::Result<Transcript> {
        if self.url.is_empty() {
            anyhow::bail!("음성 모델 주소가 설정되지 않았습니다");
        }
        let (text, segments) = match self.kind {
            Kind::Transcriptions => self.call_transcriptions(clip, timeout)?,
            Kind::Chat => (self.call_chat(clip, timeout)?, Vec::new()),
        };
        Ok(Transcript { text, provider: self.name.clone(), model: self.model.clone(), segments, skipped: Vec::new() })
    }

    fn call_transcriptions(&self, clip: &Clip, timeout: Duration) -> anyhow::Result<(String, Vec<Segment>)> {
        use sha1::Digest;
        let boundary =
            format!("----lifeasr{}", &hex::encode(sha1::Sha1::digest(&clip.audio[..clip.audio.len().min(64)]))[..16]);
        let mut body = Vec::new();
        for (name, value) in self.transcription_fields(clip) {
            body.extend(
                format!("--{boundary}\r\nContent-Disposition: form-data; name=\"{name}\"\r\n\r\n{value}\r\n")
                    .as_bytes(),
            );
        }
        body.extend(
            format!(
                "--{boundary}\r\nContent-Disposition: form-data; name=\"file\"; filename=\"a.wav\"\r\nContent-Type: \
                 audio/wav\r\n\r\n"
            )
            .as_bytes(),
        );
        body.extend_from_slice(clip.audio);
        body.extend(format!("\r\n--{boundary}--\r\n").as_bytes());
        let mut req = self
            .agent(timeout)
            .post(&self.url)
            .header("Content-Type", format!("multipart/form-data; boundary={boundary}"));
        if let Some(k) = &self.key {
            req = req.header("Authorization", format!("Bearer {k}"));
        }
        let v: Value = req.send(&body[..])?.body_mut().read_json()?;
        Ok(read_transcription(&v))
    }

    fn call_chat(&self, clip: &Clip, timeout: Duration) -> anyhow::Result<String> {
        let url = format!("{}/chat/completions", self.url.trim_end_matches('/'));
        let mut req = self.agent(timeout).post(&url);
        if let Some(k) = &self.key {
            req = req.header("Authorization", format!("Bearer {k}"));
        }
        let v: Value = req.send_json(self.chat_body(clip))?.body_mut().read_json()?;
        read_chat(&v)
    }
}

/// The text (and parts, when given) of an `/audio/transcriptions` answer.
pub fn read_transcription(v: &Value) -> (String, Vec<Segment>) {
    let text = clean_transcript(v.get("text").and_then(Value::as_str).unwrap_or(""));
    let segments = v
        .get("segments")
        .and_then(Value::as_array)
        .map(|a| {
            a.iter()
                .filter_map(|s| {
                    let text = clean_transcript(s.get("text")?.as_str()?);
                    Some(Segment { start: s.get("start")?.as_f64()?, end: s.get("end")?.as_f64()?, text })
                })
                .filter(|s| !s.text.is_empty())
                .collect()
        })
        .unwrap_or_default();
    (text, segments)
}

/// The text of a chat answer. A missing answer is an error (the next provider is tried); an empty one is silence.
pub fn read_chat(v: &Value) -> anyhow::Result<String> {
    let message = &v["choices"][0]["message"];
    if !message.is_object() {
        anyhow::bail!("no message in the answer");
    }
    let text = match &message["content"] {
        Value::String(s) => s.clone(),
        // some servers answer with parts: the text parts, in order
        Value::Array(parts) => parts.iter().filter_map(|p| p.get("text").and_then(Value::as_str)).collect(),
        Value::Null => String::new(),
        _ => anyhow::bail!("no content in the answer"),
    };
    Ok(clean_transcript(&text))
}

/// Every provider failed (or none was allowed). Its kind is all a caller shows; the list says why for each.
#[derive(Debug)]
pub struct AllFailed(pub Vec<String>);

impl std::fmt::Display for AllFailed {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(f, "모든 음성 모델이 실패했습니다: {}", self.0.join(", "))
    }
}

impl std::error::Error for AllFailed {}

/// How long the whole chain may take. The phone gives up after 300 seconds, so the server answers before that.
pub const BUDGET: Duration = Duration::from_secs(280);

/// A provider is not started with less time than this left: it could not finish.
const LEAST: Duration = Duration::from_secs(5);

/// The providers in the user's order.
#[derive(Clone, Debug, Default, PartialEq)]
pub struct Chain {
    pub providers: Vec<Provider>,
}

impl Chain {
    /// Try each provider with `call` (the tests pass a fake one).
    pub fn run(
        &self,
        clip: &Clip,
        budget: Duration,
        mut call: impl FnMut(&Provider, &Clip, Duration) -> anyhow::Result<Transcript>,
    ) -> anyhow::Result<Transcript> {
        if self.providers.is_empty() {
            anyhow::bail!("음성 모델 주소가 설정되지 않았습니다");
        }
        let started = Instant::now();
        let mut skipped: Vec<String> = Vec::new();
        for p in &self.providers {
            if !p.allowed() {
                skipped.push(format!("{}: 외부 전송 꺼짐", p.name));
                continue;
            }
            let left = budget.saturating_sub(started.elapsed());
            if left < LEAST {
                skipped.push(format!("{}: 시간 부족", p.name));
                break;
            }
            match call(p, clip, p.timeout.min(left)) {
                Ok(mut t) => {
                    t.skipped = skipped;
                    return Ok(t);
                }
                Err(e) => {
                    let why = failure_kind(&e);
                    log::warn!("speech provider {} failed: {why}", p.name);
                    skipped.push(format!("{}: {why}", p.name));
                }
            }
        }
        Err(AllFailed(skipped).into())
    }
}

/// Why a call failed, without its address or key: the HTTP status when there is one, else the error's kind.
pub fn failure_kind(e: &anyhow::Error) -> String {
    if let Some(ureq::Error::StatusCode(code)) = e.downcast_ref::<ureq::Error>() {
        return format!("HTTP {code}");
    }
    match e.downcast_ref::<ureq::Error>() {
        Some(u) => crate::errors::kind(u),
        None => crate::errors::kind(e),
    }
}

impl Speech for Chain {
    fn transcribe(&self, clip: &Clip) -> anyhow::Result<Transcript> {
        self.run(clip, BUDGET, |p, c, t| p.call(c, t))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn p(name: &str, url: &str, send_out: bool) -> Provider {
        Provider {
            name: name.into(),
            kind: Kind::Transcriptions,
            url: url.into(),
            model: "m".into(),
            key: None,
            send_out,
            timeout: Duration::from_secs(90),
        }
    }

    fn ok(p: &Provider) -> anyhow::Result<Transcript> {
        Ok(Transcript {
            text: "안녕".into(),
            provider: p.name.clone(),
            model: p.model.clone(),
            segments: vec![],
            skipped: vec![],
        })
    }

    #[test]
    fn addresses_on_this_device_and_the_users_networks_are_local() {
        for u in [
            "http://127.0.0.1:8000/v1/audio/transcriptions",
            "http://localhost:9000/x",
            "http://gungbuntu:8000/x",
            "http://box.local/x",
            "http://pc.tail1234.ts.net/x",
            "http://100.101.2.3/x",
            "http://192.168.0.20:8000/x",
            "http://10.1.2.3/x",
            "http://[::1]:8000/x",
        ] {
            assert!(is_local(u), "{u}");
        }
        for u in ["https://api.example.com/v1/audio/transcriptions", "http://8.8.8.8/x", "not a url"] {
            assert!(!is_local(u), "{u}");
        }
    }

    #[test]
    fn the_next_provider_is_tried_and_who_failed_is_kept() {
        let chain = Chain { providers: vec![p("a", "http://127.0.0.1/a", false), p("b", "http://127.0.0.1/b", false)] };
        let t = chain
            .run(&Clip::wav(b"x"), BUDGET, |p, _, _| if p.name == "a" { Err(anyhow::anyhow!("down")) } else { ok(p) })
            .unwrap();
        assert_eq!((t.provider.as_str(), t.text.as_str()), ("b", "안녕"));
        assert_eq!(t.skipped.len(), 1);
        assert!(t.skipped[0].starts_with("a: "));
    }

    #[test]
    fn an_outside_provider_is_not_asked_unless_turned_on() {
        let chain = Chain {
            providers: vec![p("밖", "https://api.example.com/v1/x", false), p("집", "http://127.0.0.1/x", false)],
        };
        let mut asked = Vec::new();
        let t = chain
            .run(&Clip::wav(b"x"), BUDGET, |p, _, _| {
                asked.push(p.name.clone());
                ok(p)
            })
            .unwrap();
        assert_eq!(asked, vec!["집"]);
        assert_eq!(t.skipped, vec!["밖: 외부 전송 꺼짐"]);

        let on = Chain { providers: vec![p("밖", "https://api.example.com/v1/x", true)] };
        assert_eq!(on.run(&Clip::wav(b"x"), BUDGET, |p, _, _| ok(p)).unwrap().provider, "밖");
    }

    #[test]
    fn when_all_fail_the_error_is_all_failed_and_names_no_address() {
        let chain = Chain {
            providers: vec![p("a", "http://127.0.0.1/a", false), p("밖", "https://secret.example.com/x", false)],
        };
        let e = chain.run(&Clip::wav(b"x"), BUDGET, |_, _, _| Err(anyhow::anyhow!("down"))).unwrap_err();
        assert!(e.downcast_ref::<AllFailed>().is_some());
        assert_eq!(crate::errors::kind(&e.downcast_ref::<AllFailed>().unwrap()), "AllFailed");
        assert!(!e.to_string().contains("secret"), "{e}");
        assert!(Chain::default().run(&Clip::wav(b"x"), BUDGET, |p, _, _| ok(p)).is_err());
    }

    #[test]
    fn each_call_gets_at_most_what_is_left_of_the_budget() {
        let chain = Chain { providers: vec![p("a", "http://127.0.0.1/a", false)] };
        let mut given = Duration::ZERO;
        chain
            .run(&Clip::wav(b"x"), Duration::from_secs(30), |p, _, t| {
                given = t;
                ok(p)
            })
            .unwrap();
        assert!(given <= Duration::from_secs(30) && given > Duration::from_secs(25), "{given:?}");
        let none_left = chain.run(&Clip::wav(b"x"), Duration::from_secs(1), |p, _, _| ok(p)).unwrap_err();
        assert!(none_left.to_string().contains("시간 부족"));
    }

    #[test]
    fn language_hints_and_times_reach_both_ways_of_asking() {
        let hints = vec!["궁정원".to_string(), "Ultivis".to_string()];
        let clip = Clip { audio: b"RIFF", language: Some("ko"), hints: &hints, segments: true };
        let tr = p("a", "http://127.0.0.1/a", false);
        let f = tr.transcription_fields(&clip);
        assert!(f.contains(&("language", "ko".into())));
        assert!(f.contains(&("prompt", "궁정원, Ultivis".into())));
        assert!(f.contains(&("response_format", "verbose_json".into())));
        assert_eq!(tr.transcription_fields(&Clip::wav(b"x")), vec![("model", "m".into()), ("language", "ko".into())]);

        let chat = Provider { kind: Kind::Chat, ..tr };
        let b = chat.chat_body(&clip);
        let parts = b["messages"][0]["content"].as_array().unwrap();
        assert!(parts[0]["text"].as_str().unwrap().contains("궁정원, Ultivis"));
        assert!(parts[0]["text"].as_str().unwrap().contains("\"ko\""));
        assert_eq!(parts[1]["input_audio"]["format"], "wav");
        assert_eq!(parts[1]["input_audio"]["data"], "UklGRg==");
    }

    #[test]
    fn answers_are_read_and_cleaned() {
        let v = json!({"text": "[Music] 회의 시작", "segments": [
            {"start": 0.0, "end": 1.5, "text": " 회의"}, {"start": 1.5, "end": 3.0, "text": "[Music]"}]});
        let (text, segs) = read_transcription(&v);
        assert_eq!(text, "회의 시작");
        assert_eq!(segs, vec![Segment { start: 0.0, end: 1.5, text: "회의".into() }]);
        assert_eq!(read_chat(&json!({"choices": [{"message": {"content": "안녕 하세요"}}]})).unwrap(), "안녕 하세요");
        assert_eq!(
            read_chat(&json!({"choices": [{"message": {"content": [{"type": "text", "text": "안녕"}]}}]})).unwrap(),
            "안녕"
        );
        assert_eq!(read_chat(&json!({"choices": [{"message": {"content": null}}]})).unwrap(), "");
        assert!(read_chat(&json!({"error": "x"})).is_err());
    }

    #[test]
    fn a_key_is_never_printed() {
        let mut x = p("a", "http://127.0.0.1/a", false);
        x.key = Some("sk-secret".into());
        assert!(!format!("{x:?}").contains("sk-secret"));
    }

    #[test]
    fn kinds_are_read_from_the_settings() {
        assert_eq!(Kind::parse(""), Some(Kind::Transcriptions));
        assert_eq!(Kind::parse("Chat"), Some(Kind::Chat));
        assert_eq!(Kind::parse("gemini"), None);
    }
}
