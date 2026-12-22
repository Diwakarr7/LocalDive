use serde::{Deserialize, Serialize};

/// Canonical action emitted by either the Rust fast-path router, LiteRT-LM, or LAN server.
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
#[serde(tag = "action", rename_all = "snake_case")]
pub enum AgentAction {
    Tap {
        id: u32,
        #[serde(default)]
        reason: String,
    },
    TapXy {
        x: i32,
        y: i32,
        #[serde(default)]
        reason: String,
    },
    Type {
        id: Option<u32>,
        text: String,
        #[serde(default)]
        submit: bool,
        #[serde(default)]
        reason: String,
    },
    Scroll {
        direction: String, // "up" | "down" | "left" | "right"
        #[serde(default)]
        reason: String,
    },
    OpenApp {
        app: String,
        #[serde(default)]
        reason: String,
    },
    Global {
        key: String, // "back" | "home" | "recents" | "notifications" | "quick_settings"
        #[serde(default)]
        reason: String,
    },
    Wait {
        #[serde(default = "default_wait_ms")]
        ms: u64,
        #[serde(default)]
        reason: String,
    },
    AskUser {
        question: String,
    },
    Done {
        summary: String,
    },
}

fn default_wait_ms() -> u64 {
    600
}

impl AgentAction {
    pub fn short_label(&self) -> String {
        match self {
            AgentAction::Tap { id, .. } => format!("tap({id})"),
            AgentAction::TapXy { x, y, .. } => format!("tap_xy({x},{y})"),
            AgentAction::Type { id, text, submit, .. } => {
                let target = id.map(|v| format!("#{v} ")).unwrap_or_default();
                let tail = if *submit { " +enter" } else { "" };
                format!("type({target}\"{}\"{tail})", truncate_preview(text, 24))
            }
            AgentAction::Scroll { direction, .. } => format!("scroll({direction})"),
            AgentAction::OpenApp { app, .. } => format!("open_app(\"{app}\")"),
            AgentAction::Global { key, .. } => format!("global({key})"),
            AgentAction::Wait { ms, .. } => format!("wait({ms}ms)"),
            AgentAction::AskUser { question } => format!("ask_user(\"{}\")", truncate_preview(question, 24)),
            AgentAction::Done { summary } => format!("done(\"{}\")", truncate_preview(summary, 32)),
        }
    }

    pub fn reason(&self) -> &str {
        match self {
            AgentAction::Tap { reason, .. }
            | AgentAction::TapXy { reason, .. }
            | AgentAction::Type { reason, .. }
            | AgentAction::Scroll { reason, .. }
            | AgentAction::OpenApp { reason, .. }
            | AgentAction::Global { reason, .. }
            | AgentAction::Wait { reason, .. } => reason.as_str(),
            AgentAction::AskUser { question } => question.as_str(),
            AgentAction::Done { summary } => summary.as_str(),
        }
    }
}

fn truncate_preview(s: &str, max_chars: usize) -> String {
    let mut out = String::new();
    for (i, ch) in s.chars().enumerate() {
        if i >= max_chars {
            out.push('…');
            break;
        }
        out.push(ch);
    }
    out
}

/// Tight, low-token system prompt tuned for Gemma 4 E2B / E4B and small local models.
pub fn system_prompt() -> &'static str {
    "You are LocalDive, a fast Android tablet operator. Reply with EXACTLY ONE JSON object and NO markdown or extra text.\n\
Allowed actions:\n\
{\"action\":\"tap\",\"id\":N,\"reason\":\"short\"}\n\
{\"action\":\"type\",\"id\":N,\"text\":\"...\",\"submit\":true,\"reason\":\"short\"}\n\
{\"action\":\"scroll\",\"direction\":\"down|up|left|right\",\"reason\":\"short\"}\n\
{\"action\":\"open_app\",\"app\":\"AppName\",\"reason\":\"short\"}\n\
{\"action\":\"global\",\"key\":\"back|home|recents|notifications|quick_settings\",\"reason\":\"short\"}\n\
{\"action\":\"wait\",\"ms\":600,\"reason\":\"short\"}\n\
{\"action\":\"ask_user\",\"question\":\"...\"}\n\
{\"action\":\"done\",\"summary\":\"...\"}\n\
Rules: Prefer element IDs from the screen list. Never guess passwords/OTPs; use ask_user. Be concise and stop with done once the goal is achieved."
}

/// Robustly extracts and parses the first valid JSON `AgentAction` from raw model text.
/// Handles `<think>...</think>` blocks, ```json code fences, and stray leading/trailing prose.
pub fn parse_action(raw: &str) -> Result<AgentAction, String> {
    let cleaned = strip_think_blocks(raw);
    let candidate = extract_first_json_object(&cleaned)
        .ok_or_else(|| format!("No JSON object found in model output: {}", truncate_preview(&cleaned, 120)))?;

    // Try canonical serde parse first.
    if let Ok(action) = serde_json::from_str::<AgentAction>(candidate) {
        return Ok(action);
    }

    // Fallback: tolerate slight key variance from smaller models (e.g., `element_id` or `summary` missing).
    let value: serde_json::Value =
        serde_json::from_str(candidate).map_err(|e| format!("Invalid JSON: {e}"))?;
    let obj = value.as_object().ok_or_else(|| "JSON action must be an object".to_string())?;
    let name = obj
        .get("action")
        .or_else(|| obj.get("tool"))
        .or_else(|| obj.get("type"))
        .and_then(|v| v.as_str())
        .ok_or_else(|| "Missing 'action' field".to_string())?
        .to_ascii_lowercase();
    let reason = obj
        .get("reason")
        .or_else(|| obj.get("thought"))
        .and_then(|v| v.as_str())
        .unwrap_or("")
        .to_string();

    match name.as_str() {
        "tap" | "click" => {
            if let Some(id) = obj.get("id").or_else(|| obj.get("element_id")).and_then(|v| v.as_u64()) {
                Ok(AgentAction::Tap { id: id as u32, reason })
            } else if let (Some(x), Some(y)) = (
                obj.get("x").and_then(|v| v.as_i64()),
                obj.get("y").and_then(|v| v.as_i64()),
            ) {
                Ok(AgentAction::TapXy { x: x as i32, y: y as i32, reason })
            } else {
                Err("tap requires 'id' or ('x','y')".to_string())
            }
        }
        "tap_xy" => {
            let x = obj.get("x").and_then(|v| v.as_i64()).ok_or("tap_xy missing x")? as i32;
            let y = obj.get("y").and_then(|v| v.as_i64()).ok_or("tap_xy missing y")? as i32;
            Ok(AgentAction::TapXy { x, y, reason })
        }
        "type" | "input" | "enter_text" => {
            let id = obj.get("id").or_else(|| obj.get("element_id")).and_then(|v| v.as_u64()).map(|v| v as u32);
            let text = obj.get("text").or_else(|| obj.get("value")).and_then(|v| v.as_str()).unwrap_or("").to_string();
            let submit = obj.get("submit").and_then(|v| v.as_bool()).unwrap_or(false);
            Ok(AgentAction::Type { id, text, submit, reason })
        }
        "scroll" | "swipe" => {
            let dir = obj
                .get("direction")
                .or_else(|| obj.get("dir"))
                .and_then(|v| v.as_str())
                .unwrap_or("down")
                .to_ascii_lowercase();
            Ok(AgentAction::Scroll { direction: dir, reason })
        }
        "open_app" | "launch" | "open" => {
            let app = obj
                .get("app")
                .or_else(|| obj.get("name"))
                .and_then(|v| v.as_str())
                .ok_or("open_app missing app")?
                .to_string();
            Ok(AgentAction::OpenApp { app, reason })
        }
        "global" | "system" => {
            let key = obj
                .get("key")
                .or_else(|| obj.get("name"))
                .and_then(|v| v.as_str())
                .unwrap_or("home")
                .to_ascii_lowercase();
            Ok(AgentAction::Global { key, reason })
        }
        "wait" => {
            let ms = obj.get("ms").and_then(|v| v.as_u64()).unwrap_or(600).clamp(100, 5000);
            Ok(AgentAction::Wait { ms, reason })
        }
        "ask_user" | "ask" => {
            let question = obj
                .get("question")
                .or_else(|| obj.get("message"))
                .and_then(|v| v.as_str())
                .unwrap_or("I need your input to continue.")
                .to_string();
            Ok(AgentAction::AskUser { question })
        }
        "done" | "finish" | "complete" => {
            let summary = obj
                .get("summary")
                .or_else(|| obj.get("message"))
                .and_then(|v| v.as_str())
                .unwrap_or("Task completed.")
                .to_string();
            Ok(AgentAction::Done { summary })
        }
        other => Err(format!("Unknown action '{other}'")),
    }
}

fn strip_think_blocks(input: &str) -> String {
    let mut s = input;
    let mut out = String::with_capacity(s.len());
    while let Some(start) = s.find("<think>") {
        out.push_str(&s[..start]);
        let after = &s[start + 7..];
        if let Some(end) = after.find("</think>") {
            s = &after[end + 8..];
        } else {
            return out;
        }
    }
    out.push_str(s);
    out
}

fn extract_first_json_object(input: &str) -> Option<&str> {
    let start = input.find('{')?;
    let bytes = input.as_bytes();
    let mut depth = 0i32;
    let mut in_str = false;
    let mut escape = false;

    for (i, &b) in bytes.iter().enumerate().skip(start) {
        if escape {
            escape = false;
            continue;
        }
        if in_str {
            if b == b'\\' {
                escape = true;
            } else if b == b'"' {
                in_str = false;
            }
            continue;
        }
        match b {
            b'"' => in_str = true,
            b'{' => depth += 1,
            b'}' => {
                depth -= 1;
                if depth == 0 {
                    return Some(&input[start..=i]);
                }
            }
            _ => {}
        }
    }
    None
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_fenced_and_thought_wrapped_json() {
        let raw = "<think>user wants wifi</think>\n```json\n{\"action\":\"tap\",\"id\":4,\"reason\":\"Open Wi-Fi\"}\n```";
        let action = parse_action(raw).unwrap();
        assert_eq!(
            action,
            AgentAction::Tap {
                id: 4,
                reason: "Open Wi-Fi".to_string()
            }
        );
    }

    #[test]
    fn tolerates_alias_keys_from_small_models() {
        let raw = "Sure! {\"tool\":\"click\",\"element_id\":2,\"thought\":\"Press search\"}";
        let action = parse_action(raw).unwrap();
        assert_eq!(
            action,
            AgentAction::Tap {
                id: 2,
                reason: "Press search".to_string()
            }
        );
    }
}
