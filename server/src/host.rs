//! Running the receiving server inside another program (the desktop app keeps the vault on the user's PC, see
//! docs/adr/0002). Its settings are those of `life-ingest`, in `<config>/ingest.env`; the token is made on first use.
//! The host starts it on its own tokio runtime, on the addresses it chooses (loopback for its own screen, the tailnet
//! and same-network addresses for phones and other PCs), and stops it when it exits.
use std::collections::BTreeMap;
use std::net::{IpAddr, SocketAddr};
use std::path::PathBuf;
use std::sync::{Arc, Mutex};

use crate::config::{Paths, read_env_file};
use crate::http::{App, serve};
use crate::llm::{Http, HttpEmbedder};
use crate::speech::{Chain, Kind, Provider};

/// What `life-ingest` reads from ingest.env.
#[derive(Clone)]
pub struct IngestSettings {
    pub token: String,
    /// the addresses to listen on (`INGEST_BIND`, comma-separated), each once, in the order given
    pub bind: Vec<IpAddr>,
    pub port: u16,
    pub max_bytes: usize,
    /// the class records get when the sender says nothing (`personal` or `work`)
    pub cls: String,
    pub cert: Option<String>,
    pub key: Option<String>,
}

impl std::fmt::Debug for IngestSettings {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("IngestSettings")
            .field("token", &"<hidden>")
            .field("bind", &self.bind)
            .field("port", &self.port)
            .field("max_bytes", &self.max_bytes)
            .field("cls", &self.cls)
            .finish()
    }
}

/// The shortest token the server accepts.
pub const MIN_TOKEN: usize = 16;

pub fn ingest_env(paths: &Paths) -> PathBuf {
    paths.conf.join("ingest.env")
}

impl IngestSettings {
    /// The settings from ingest.env. Err: why the server cannot start with them.
    pub fn load(paths: &Paths) -> Result<IngestSettings, String> {
        IngestSettings::from_map(&read_env_file(&ingest_env(paths)))
            .map_err(|e| format!("{}: {e}", ingest_env(paths).display()))
    }

    pub fn from_map(cfg: &BTreeMap<String, String>) -> Result<IngestSettings, String> {
        let get = |k: &str, d: &str| cfg.get(k).cloned().unwrap_or_else(|| d.to_string());
        let set = |k: &str| cfg.get(k).filter(|v| !v.is_empty()).cloned();
        let token = get("INGEST_TOKEN", "");
        if token.chars().count() < MIN_TOKEN {
            return Err(format!("needs INGEST_TOKEN (at least {MIN_TOKEN} characters)"));
        }
        let bind = parse_bind(&get("INGEST_BIND", "127.0.0.1"))?;
        let port = get("INGEST_PORT", "8765").parse::<u16>().map_err(|_| "INGEST_PORT is not a port number")?;
        let max_mb: f64 = get("INGEST_MAX_MB", "20").parse().unwrap_or(20.0);
        Ok(IngestSettings {
            token,
            bind,
            port,
            max_bytes: (max_mb * 1024.0 * 1024.0) as usize,
            cls: get("INGEST_CLASS", "personal"),
            cert: set("INGEST_CERT"),
            key: set("INGEST_KEY"),
        })
    }
}

/// `INGEST_BIND`: one IP address or several separated by commas (e.g. the tailnet address and the same-network one).
fn parse_bind(v: &str) -> Result<Vec<IpAddr>, String> {
    let mut out: Vec<IpAddr> = Vec::new();
    for part in v.split(',').map(str::trim).filter(|p| !p.is_empty()) {
        let ip = part.parse::<IpAddr>().map_err(|_| format!("INGEST_BIND is not an IP address: {part}"))?;
        if !out.contains(&ip) {
            out.push(ip);
        }
    }
    if out.is_empty() {
        return Err(format!("INGEST_BIND has no address: {v:?}"));
    }
    Ok(out)
}

/// Where the chat and speech models are: `LIFE_LLM_URL`, `LIFE_LLM_MODEL`, `LIFE_ASR_URL`, `LIFE_ASR_MODEL`, in
/// ingest.env or the environment (the environment wins). An empty value is no setting. `LIFE_EMBED_MODEL` names the
/// embedding model on the chat model's server (ADR 0007); with none, the librarian searches by words only.
///
/// More speech providers, tried in order before `LIFE_ASR_URL` (ADR 0008): `LIFE_ASR_<n>_URL` with `_MODEL`, `_KIND`
/// (`transcriptions`, the default, or `chat`), `_KEY`, `_SEND_OUT` (`yes` lets audio go to an address outside this
/// device and the user's networks), `_NAME` and `_TIMEOUT` (seconds, default 90). `LIFE_ASR_KEY` is the key of the
/// `LIFE_ASR_URL` server, if it needs one. The keys and the extra providers are not shown on the settings screen.
///
/// Hints (names from the address book and the calendar, see [`crate::speech_hints`]): `LIFE_ASR_HINTS` lists words to
/// put first (comma-separated). `_HINT_CHARS` is how many characters of hints a provider takes (0: none), and
/// `_SEND_HINTS=yes` lets them go to a provider outside this device and the user's networks; it is separate from
/// `_SEND_OUT` and off unless written. For `LIFE_ASR_URL` the same are `LIFE_ASR_HINT_CHARS` and
/// `LIFE_ASR_SEND_HINTS`.
#[derive(Clone, Debug, Default, PartialEq, serde::Serialize, serde::Deserialize)]
#[serde(default)]
pub struct Models {
    pub chat_url: String,
    pub chat_model: String,
    pub asr_url: String,
    pub asr_model: String,
    pub embed_model: String,
    /// the key of the `LIFE_ASR_URL` server; never sent to the settings screen
    #[serde(skip)]
    pub asr_key: String,
    /// the numbered speech providers, in order; never sent to the settings screen (they hold keys)
    #[serde(skip)]
    pub asr_more: Vec<Provider>,
    /// `LIFE_ASR_HINTS`: words to put before any other hint
    #[serde(skip)]
    pub asr_words: Vec<String>,
    /// `LIFE_ASR_SEND_HINTS` and `LIFE_ASR_HINT_CHARS` of the `LIFE_ASR_URL` server
    #[serde(skip)]
    pub asr_send_hints: bool,
    #[serde(skip)]
    pub asr_hint_chars: Option<usize>,
}

/// Is a setting turned on (`yes`, `true`, `1` or `on`)?
fn on(v: &str) -> bool {
    matches!(v.trim().to_ascii_lowercase().as_str(), "yes" | "true" | "1" | "on")
}

/// How long one numbered speech provider may take when `_TIMEOUT` says nothing.
const ASR_TIMEOUT_S: u64 = 90;

/// The numbered speech providers (`LIFE_ASR_<n>_URL` ...) in order of `n`. One with no address, or with a `_KIND` that
/// is not known, is left out (and said in the log).
fn numbered_speech(names: impl Iterator<Item = String>, get: impl Fn(&str) -> String) -> Vec<Provider> {
    let mut ns: Vec<u32> =
        names.filter_map(|k| k.strip_prefix("LIFE_ASR_")?.strip_suffix("_URL")?.parse::<u32>().ok()).collect();
    ns.sort_unstable();
    ns.dedup();
    let mut out = Vec::new();
    for n in ns {
        let key = |f: &str| get(&format!("LIFE_ASR_{n}_{f}"));
        let url = key("URL");
        if url.is_empty() {
            continue;
        }
        let Some(kind) = Kind::parse(&key("KIND")) else {
            log::warn!("LIFE_ASR_{n}_KIND is not transcriptions or chat: speech provider {n} left out");
            continue;
        };
        let name = Some(key("NAME")).filter(|s| !s.is_empty()).unwrap_or_else(|| format!("ASR {n}"));
        let timeout = key("TIMEOUT").parse::<u64>().ok().filter(|s| *s > 0).unwrap_or(ASR_TIMEOUT_S);
        out.push(Provider {
            name,
            kind,
            url,
            model: key("MODEL"),
            key: Some(key("KEY")).filter(|k| !k.is_empty()),
            send_out: on(&key("SEND_OUT")),
            timeout: std::time::Duration::from_secs(timeout),
            send_hints: on(&key("SEND_HINTS")),
            hint_chars: key("HINT_CHARS").parse().unwrap_or(crate::speech::default_hint_chars(kind)),
        });
    }
    out
}

impl Models {
    pub fn load(paths: &Paths) -> Models {
        let env: BTreeMap<String, String> = std::env::vars().collect();
        Models::from_maps(&read_env_file(&ingest_env(paths)), &env)
    }

    pub fn from_maps(file: &BTreeMap<String, String>, env: &BTreeMap<String, String>) -> Models {
        let set = |m: &BTreeMap<String, String>, k: &str| m.get(k).filter(|v| !v.is_empty()).cloned();
        let get = |k: &str| set(env, k).or_else(|| set(file, k)).unwrap_or_default();
        Models {
            chat_url: get("LIFE_LLM_URL"),
            chat_model: get("LIFE_LLM_MODEL"),
            asr_url: get("LIFE_ASR_URL"),
            asr_model: get("LIFE_ASR_MODEL"),
            embed_model: get("LIFE_EMBED_MODEL"),
            asr_key: get("LIFE_ASR_KEY"),
            asr_more: numbered_speech(file.keys().chain(env.keys()).cloned(), get),
            asr_words: get("LIFE_ASR_HINTS").split(',').filter_map(crate::speech_hints::clean).fold(
                Vec::new(),
                |mut v, w| {
                    if !v.contains(&w) {
                        v.push(w);
                    }
                    v
                },
            ),
            asr_send_hints: on(&get("LIFE_ASR_SEND_HINTS")),
            asr_hint_chars: get("LIFE_ASR_HINT_CHARS").parse().ok(),
        }
    }

    /// The speech providers in order: the numbered ones, then `LIFE_ASR_URL`. That one is the address the user has
    /// always set, so it is asked wherever it is, as before; it may take as long as the whole chain allows.
    pub fn speech(&self) -> Chain {
        let mut providers = self.asr_more.clone();
        if !self.asr_url.is_empty() {
            providers.push(Provider {
                name: "LIFE_ASR".into(),
                kind: Kind::Transcriptions,
                url: self.asr_url.clone(),
                model: self.asr_model.clone(),
                key: Some(self.asr_key.clone()).filter(|k| !k.is_empty()),
                send_out: true,
                timeout: crate::speech::BUDGET,
                send_hints: self.asr_send_hints,
                hint_chars: self.asr_hint_chars.unwrap_or(crate::speech::default_hint_chars(Kind::Transcriptions)),
            });
        }
        Chain { providers, words: self.asr_words.clone() }
    }

    /// The embedding model on the chat model's server, or None when either is not set (embedding is off).
    pub fn embedder(&self) -> Option<Arc<dyn crate::llm::Embedder>> {
        if self.embed_model.is_empty() || self.chat_url.is_empty() {
            return None;
        }
        Some(Arc::new(HttpEmbedder { url: self.chat_url.clone(), model: self.embed_model.clone() }))
    }

    /// The chat model at these addresses.
    pub fn chat(&self) -> Http {
        Http { url: self.chat_url.clone(), model: self.chat_model.clone() }
    }

    pub fn app(&self, paths: Paths, s: &IngestSettings) -> App {
        App::with(paths, &s.token, &s.cls, s.max_bytes, Arc::new(self.chat()), Arc::new(self.speech()))
    }
}

/// The token in ingest.env, made (random, 32 hex characters) and written when there is none or it is too short.
/// The other settings in the file are kept.
pub fn ensure_token(paths: &Paths) -> std::io::Result<String> {
    let file = ingest_env(paths);
    let cfg = read_env_file(&file);
    if let Some(t) = cfg.get("INGEST_TOKEN").filter(|t| t.chars().count() >= MIN_TOKEN) {
        return Ok(t.clone());
    }
    let token = random_token()?;
    crate::config::set_env_keys(&file, &[("INGEST_TOKEN", Some(&token))]).map_err(std::io::Error::other)?;
    Ok(token)
}

/// A new token: 16 random bytes from the OS, as 32 hex characters.
fn random_token() -> std::io::Result<String> {
    let mut bytes = [0u8; 16];
    getrandom::fill(&mut bytes).map_err(|e| std::io::Error::other(format!("no randomness: {e}")))?;
    Ok(hex::encode(bytes))
}

/// Where [`replace_token`] keeps ingest.env as it was: `<config>/ingest.env.bak-token`.
pub fn token_backup(paths: &Paths) -> PathBuf {
    paths.conf.join("ingest.env.bak-token")
}

/// Replace the token in ingest.env with a new one (made like [`ensure_token`]'s), keeping the other settings and the
/// file as it was in [`token_backup`] (both mode 0600). Every device with the old token must get the new one. A
/// server already running keeps the old token until it is told ([`App::set_token`]) or restarted. Err: there is no
/// ingest.env (nothing is made), or it could not be written.
pub fn replace_token(paths: &Paths) -> Result<String, String> {
    let file = ingest_env(paths);
    let old = std::fs::read(&file).map_err(|e| format!("{}을(를) 읽지 못했습니다: {:?}", file.display(), e.kind()))?;
    crate::fsutil::write_private_atomic(&token_backup(paths), &old)
        .map_err(|e| format!("{}에 백업하지 못해 바꾸지 않았습니다: {:?}", token_backup(paths).display(), e.kind()))?;
    let token = random_token().map_err(|e| e.to_string())?;
    crate::config::set_env_keys(&file, &[("INGEST_TOKEN", Some(&token))])?;
    Ok(token)
}

/// Is this a tailnet address? Tailscale gives IPv4 addresses in 100.64.0.0/10 and IPv6 in fd7a:115c:a1e0::/48.
pub fn is_tailnet_ip(ip: IpAddr) -> bool {
    match ip {
        IpAddr::V4(v) => {
            let o = v.octets();
            o[0] == 100 && (64..128).contains(&o[1])
        }
        IpAddr::V6(v) => {
            let s = v.segments();
            s[0] == 0xfd7a && s[1] == 0x115c && s[2] == 0xa1e0
        }
    }
}

/// Is this an address in the same private network (the user's home or office Wi-Fi)? The private IPv4 ranges
/// 10.0.0.0/8, 172.16.0.0/12 and 192.168.0.0/16 only: not link-local, not 0.0.0.0, not IPv6. Plain http to it is not
/// encrypted, so the user chooses it only for a network they trust.
pub fn is_private_lan_ip(ip: IpAddr) -> bool {
    matches!(ip, IpAddr::V4(v) if v.is_private())
}

/// The server running in this process.
pub struct Running {
    stop: tokio::sync::watch::Sender<bool>,
    listening: Vec<SocketAddr>,
    failed: Vec<(IpAddr, String)>,
    /// set when a listener stopped with an error after it started
    broken: Arc<Mutex<Vec<String>>>,
}

impl Running {
    /// The addresses it listens on (with the port the OS gave when the port was 0).
    pub fn listening(&self) -> &[SocketAddr] {
        &self.listening
    }

    /// The addresses it could not listen on, and why.
    pub fn failed(&self) -> &[(IpAddr, String)] {
        &self.failed
    }

    /// Listeners that stopped with an error after they started.
    pub fn broken(&self) -> Vec<String> {
        self.broken.lock().unwrap_or_else(|e| e.into_inner()).clone()
    }

    /// Stop every listener (requests in flight finish).
    pub fn stop(&self) {
        let _ = self.stop.send(true);
    }
}

/// Start serving `app` on each of `addrs` at `port` on the given runtime (call it from outside the runtime: it waits
/// for the binds). An address that cannot be bound is reported in [`Running::failed`]; the others serve. Started again
/// later with the same `app` (an address that appeared since), both serve the same state. Plain HTTP: inside the
/// tailnet the traffic is already encrypted, in the same network it is not (the user's choice for a trusted Wi-Fi),
/// and HTTPS is for the user to add (`tailscale serve`).
pub fn start(rt: &tokio::runtime::Handle, app: Arc<App>, port: u16, addrs: &[IpAddr]) -> Running {
    let (stop, watch) = tokio::sync::watch::channel(false);
    let broken = Arc::new(Mutex::new(Vec::new()));
    let (mut listening, mut failed) = (Vec::new(), Vec::new());
    for &ip in addrs {
        let bound = rt.block_on(tokio::net::TcpListener::bind(SocketAddr::new(ip, port)));
        let listener = match bound.and_then(|l| l.local_addr().map(|a| (l, a))) {
            Ok((l, a)) => {
                listening.push(a);
                l
            }
            Err(e) => {
                failed.push((ip, format!("{:?}", e.kind())));
                continue;
            }
        };
        let (app, mut watch, broken) = (app.clone(), watch.clone(), broken.clone());
        rt.spawn(async move {
            let stopped = async move {
                let _ = watch.wait_for(|s| *s).await;
            };
            if let Err(e) = serve(app, listener, stopped).await {
                broken.lock().unwrap_or_else(|e| e.into_inner()).push(format!("{ip}: {:?}", e.kind()));
            }
        });
    }
    Running { stop, listening, failed, broken }
}

/// What the settings screen edits. `LIFE_EMBED_MODEL` is not among them: the screen does not show it, and saving the
/// screen must not take it away.
const MODEL_KEYS: [&str; 4] = ["LIFE_LLM_URL", "LIFE_LLM_MODEL", "LIFE_ASR_URL", "LIFE_ASR_MODEL"];

/// The model addresses written in ingest.env (the environment not counted: this is what the settings screen edits).
pub fn saved_models(paths: &Paths) -> Models {
    Models::from_maps(&read_env_file(&ingest_env(paths)), &BTreeMap::new())
}

/// Write the model addresses into ingest.env, keeping its other settings. An empty value removes the setting. Err: an
/// address that is not http(s).
pub fn save_models(paths: &Paths, m: &Models) -> Result<(), String> {
    for (what, u) in [("대화 모델", &m.chat_url), ("음성 모델", &m.asr_url)] {
        let u = u.trim();
        if !u.is_empty()
            && !matches!(url::Url::parse(u).map(|p| p.scheme().to_string()).as_deref(), Ok("http" | "https"))
        {
            return Err(format!("{what} 주소는 http:// 또는 https:// 로 시작해야 합니다"));
        }
    }
    let values = [&m.chat_url, &m.chat_model, &m.asr_url, &m.asr_model];
    let keys: Vec<(&str, Option<&str>)> =
        MODEL_KEYS.iter().zip(values).map(|(k, v)| (*k, Some(v.trim()).filter(|v| !v.is_empty()))).collect();
    crate::config::set_env_keys(&ingest_env(paths), &keys)
}

/// The chat and speech models of a running server, changeable without restarting it (the settings screen saves new
/// addresses and they apply to the next request). An empty address answers with an error saying it is not set.
pub struct LiveModels(std::sync::RwLock<Models>);

impl LiveModels {
    pub fn new(m: Models) -> Arc<LiveModels> {
        Arc::new(LiveModels(std::sync::RwLock::new(m)))
    }

    pub fn set(&self, m: Models) {
        *self.0.write().unwrap_or_else(|e| e.into_inner()) = m;
    }

    fn get(&self) -> Models {
        self.0.read().unwrap_or_else(|e| e.into_inner()).clone()
    }

    /// The server's app with these models.
    pub fn app(self: &Arc<Self>, paths: Paths, s: &IngestSettings) -> App {
        App::with(paths, &s.token, &s.cls, s.max_bytes, self.clone(), self.clone())
    }
}

impl crate::llm::Model for LiveModels {
    fn complete(&self, messages: &[serde_json::Value], ask: crate::llm::Ask) -> anyhow::Result<String> {
        self.get().chat().complete(messages, ask)
    }
}

impl crate::llm::Speech for LiveModels {
    fn transcribe(&self, clip: &crate::speech::Clip) -> anyhow::Result<crate::speech::Transcript> {
        self.get().speech().transcribe(clip)
    }
}
