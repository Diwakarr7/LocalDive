use crate::protocol::AgentAction;

/// Ultra-low-latency deterministic command router (<0.1 ms, zero LLM wake-up).
/// Handles obvious single-step commands immediately before hitting Gemma 4 E2B/E4B.
pub fn try_match(goal: &str, step: usize) -> Option<AgentAction> {
    if step > 1 {
        return None;
    }
    let normalized = goal
        .trim()
        .trim_end_matches(&['.', '!', '?'][..])
        .to_ascii_lowercase();

    match normalized.as_str() {
        "go back" | "back" | "navigate back" => {
            return Some(AgentAction::Global {
                key: "back".to_string(),
                reason: "Fast path: back".to_string(),
            });
        }
        "go home" | "home" | "home screen" => {
            return Some(AgentAction::Global {
                key: "home".to_string(),
                reason: "Fast path: home".to_string(),
            });
        }
        "recents" | "recent apps" | "show recent apps" | "app switcher" => {
            return Some(AgentAction::Global {
                key: "recents".to_string(),
                reason: "Fast path: recents".to_string(),
            });
        }
        "notifications" | "open notifications" | "show notifications" => {
            return Some(AgentAction::Global {
                key: "notifications".to_string(),
                reason: "Fast path: notifications".to_string(),
            });
        }
        "quick settings" | "open quick settings" | "control center" => {
            return Some(AgentAction::Global {
                key: "quick_settings".to_string(),
                reason: "Fast path: quick settings".to_string(),
            });
        }
        "scroll down" | "swipe down" => {
            return Some(AgentAction::Scroll {
                direction: "down".to_string(),
                reason: "Fast path: scroll down".to_string(),
            });
        }
        "scroll up" | "swipe up" => {
            return Some(AgentAction::Scroll {
                direction: "up".to_string(),
                reason: "Fast path: scroll up".to_string(),
            });
        }
        "scroll left" => {
            return Some(AgentAction::Scroll {
                direction: "left".to_string(),
                reason: "Fast path: scroll left".to_string(),
            });
        }
        "scroll right" => {
            return Some(AgentAction::Scroll {
                direction: "right".to_string(),
                reason: "Fast path: scroll right".to_string(),
            });
        }
        _ => {}
    }

    // Match pure "open <App>" / "launch <App>" commands (no conjunctions like "and search").
    for prefix in ["open ", "launch ", "start "] {
        if let Some(rest) = normalized.strip_prefix(prefix) {
            let app = rest.trim();
            if !app.is_empty()
                && app.len() <= 28
                && !app.contains(" and ")
                && !app.contains(" then ")
                && !app.contains(',')
                && !app.contains(" to ")
            {
                return Some(AgentAction::OpenApp {
                    app: goal.trim()[prefix.len()..].trim().trim_end_matches('.').to_string(),
                    reason: format!("Fast path: open {app}"),
                });
            }
        }
    }

    None
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn matches_simple_commands_and_skips_multistep() {
        assert_eq!(
            try_match("Go home.", 1),
            Some(AgentAction::Global {
                key: "home".to_string(),
                reason: "Fast path: home".to_string()
            })
        );
        assert_eq!(
            try_match("Open Spotify", 1),
            Some(AgentAction::OpenApp {
                app: "Spotify".to_string(),
                reason: "Fast path: open spotify".to_string()
            })
        );
        assert_eq!(try_match("Open YouTube and search cats", 1), None);
        assert_eq!(try_match("scroll down", 2), None);
    }
}
