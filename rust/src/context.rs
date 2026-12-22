use std::fmt::Write;

/// Builds a compact, token-budgeted prompt keeping ONLY the current screen tree
/// plus 1-line summaries of the last `max_history` steps.
///
/// Designed for Snapdragon 8 Elite / Adreno GPUs where keeping total prompt tokens
/// safely under ~2,048 tokens maximizes prefill speed AND avoids FP16 digit scrambling.
pub fn build_turn_prompt(
    goal: &str,
    step: usize,
    max_steps: usize,
    compact_screen: &str,
    recent_steps: &[String],
    max_history: usize,
    max_prompt_chars: usize,
) -> String {
    let max_prompt_chars = max_prompt_chars.clamp(800, 7200);
    let mut prompt = String::with_capacity(max_prompt_chars.min(2560));

    let _ = writeln!(prompt, "GOAL: {goal}");
    let _ = writeln!(prompt, "STEP: {step}/{max_steps}");

    if !recent_steps.is_empty() && max_history > 0 {
        prompt.push_str("HISTORY:\n");
        let start = recent_steps.len().saturating_sub(max_history);
        for (idx, line) in recent_steps[start..].iter().enumerate() {
            let step_num = start + idx + 1;
            let _ = writeln!(prompt, "{step_num}. {line}");
        }
    }

    prompt.push_str("SCREEN:\n");
    let remaining = max_prompt_chars.saturating_sub(prompt.len() + 32);
    if compact_screen.len() <= remaining {
        prompt.push_str(compact_screen);
    } else {
        // UTF-8 safe truncation on a newline boundary when possible.
        let mut end = remaining;
        while end > 0 && !compact_screen.is_char_boundary(end) {
            end -= 1;
        }
        let slice = &compact_screen[..end];
        if let Some(nl) = slice.rfind('\n') {
            prompt.push_str(&slice[..nl]);
        } else {
            prompt.push_str(slice);
        }
        prompt.push_str("\n...(truncated)\n");
    }

    prompt.push_str("Next JSON action:");
    prompt
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn enforces_prompt_char_budget_and_keeps_recent_history() {
        let history = vec![
            "open_app(\"Settings\") -> ok".to_string(),
            "tap(1) -> ok".to_string(),
            "scroll(down) -> ok".to_string(),
        ];
        let screen = "[1] btn \"Wi-Fi\"\n[2] switch \"Bluetooth\" [ON]\n";
        let prompt = build_turn_prompt("Enable Wi-Fi", 4, 15, screen, &history, 2, 1200);
        assert!(prompt.contains("GOAL: Enable Wi-Fi"));
        assert!(!prompt.contains("open_app"));
        assert!(prompt.contains("2. tap(1) -> ok"));
        assert!(prompt.contains("3. scroll(down) -> ok"));
        assert!(prompt.contains("[1] btn \"Wi-Fi\""));
        assert!(prompt.ends_with("Next JSON action:"));
    }
}
