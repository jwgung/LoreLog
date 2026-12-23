//! Messengers, one adapter each: what a messenger lets out (an export file, an API) is read into one shape of message
//! and kept in `raw/messenger/<day>.ndjson`.
//!
//! A messenger's notifications on the phone hold only part of a chat: not what the user sent, not what came while the
//! chat was open, not a muted chat. What the messenger itself lets out is whole, so each messenger gets an adapter for
//! that. An adapter only reads; keeping, the days and duplicates are done here, the same for all.
//!
//! The chat to import is one the user chose and exported themselves, so it is kept and indexed whole: the allowed
//! senders (which notifications may be read) do not apply to it.
pub mod kakao;
pub mod screen;

use chrono::{DateTime, Local};
use serde_json::{Value, json};

use crate::store::RawStore;

/// The raw source the messages are kept under.
pub const SOURCE: &str = "messenger";

/// One message as every adapter gives it.
#[derive(Clone, Debug, PartialEq)]
pub struct Message {
    pub at: DateTime<Local>,
    /// the name the chat shows for who sent it (the user's own name for their messages)
    pub sender: String,
    pub text: String,
}

/// A chat read out of what a messenger let out.
#[derive(Clone, Debug, PartialEq)]
pub struct Chat {
    /// the messenger, as people call it ("카카오톡")
    pub app: &'static str,
    /// the chat's name, when the file gives one
    pub room: Option<String>,
    pub messages: Vec<Message>,
}

/// What one messenger lets out, read.
pub trait Adapter: Sync {
    /// how it is named in a request (`?from=kakao`) and in the records (`via`)
    fn id(&self) -> &'static str;
    /// whether this text looks like what this adapter reads
    fn reads(&self, text: &str) -> bool;
    fn read(&self, text: &str) -> Chat;
}

/// Every adapter, the first one that reads a text is used.
pub fn adapters() -> Vec<&'static dyn Adapter> {
    vec![&kakao::Kakao]
}

/// What an import did.
#[derive(Debug, Default, PartialEq)]
pub struct Imported {
    pub app: &'static str,
    pub via: &'static str,
    pub room: String,
    pub messages: usize,
    pub accepted: usize,
    pub duplicates: usize,
    pub first: Option<DateTime<Local>>,
    pub last: Option<DateTime<Local>>,
}

/// The longest room name kept.
const MAX_ROOM: usize = 100;

/// Read `text` with the adapter named `via` (or the first that reads it) and keep its messages. `room` names the chat
/// when the file does not (or names it otherwise). None when no adapter reads it.
pub fn import(
    store: &RawStore,
    text: &str,
    via: Option<&str>,
    room: Option<&str>,
) -> std::io::Result<Option<Imported>> {
    let text = text.strip_prefix('\u{feff}').unwrap_or(text);
    let Some(adapter) = adapters().into_iter().find(|a| via.is_none_or(|v| v == a.id()) && a.reads(text)) else {
        return Ok(None);
    };
    let chat = adapter.read(text);
    let room: String = room
        .map(str::trim)
        .filter(|r| !r.is_empty())
        .map(str::to_string)
        .or(chat.room.clone())
        .unwrap_or_else(|| "(이름 없는 대화방)".into())
        .chars()
        .filter(|c| !c.is_control())
        .take(MAX_ROOM)
        .collect();
    let lines = records(&chat, &room, adapter.id());
    let counts =
        if lines.is_empty() { Default::default() } else { store.store(SOURCE, &lines.join("\n"), "personal")? };
    Ok(Some(Imported {
        app: chat.app,
        via: adapter.id(),
        room,
        messages: chat.messages.len(),
        accepted: counts.accepted,
        duplicates: counts.duplicates,
        first: chat.messages.iter().map(|m| m.at).min(),
        last: chat.messages.iter().map(|m| m.at).max(),
    }))
}

/// The records of a chat. Two messages alike in the same minute (an export keeps minutes only) stay two: each carries
/// how many alike came before it (`n`), so the same export kept again is all duplicates, and a longer one adds only
/// what is new.
pub fn records(chat: &Chat, room: &str, via: &str) -> Vec<String> {
    let mut seen: std::collections::HashMap<(i64, &str, &str), u32> = std::collections::HashMap::new();
    chat.messages
        .iter()
        .map(|m| {
            let n = seen.entry((m.at.timestamp() / 60, m.sender.as_str(), m.text.as_str())).or_default();
            let rec = json!({"type": "message", "ts": m.at.timestamp_millis(), "app": chat.app, "room": room,
                             "sender": m.sender, "text": m.text, "via": via, "n": *n});
            *n += 1;
            rec.to_string()
        })
        .collect()
}

/// A kept message, read back: (time in ms, app, room, sender, text).
pub fn read_back(d: &serde_json::Map<String, Value>) -> Option<(i64, String, String, String, String)> {
    if d.get("type").and_then(Value::as_str) != Some("message") {
        return None;
    }
    let s = |k: &str| d.get(k).and_then(Value::as_str).unwrap_or("").to_string();
    let ts = d.get("ts").and_then(Value::as_i64)?;
    let text = s("text");
    (!text.trim().is_empty()).then(|| (ts, s("app"), s("room"), s("sender"), text))
}
