use crate::ui_tree::IndexedElement;
use serde::{Deserialize, Serialize};
use std::collections::HashMap;
use std::fmt::Write;

/// Output of comparing the current pruned UI tree against the previous step's tree.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ScreenDiff {
    pub is_delta: bool,
    pub added_count: usize,
    pub removed_count: usize,
    pub changed_count: usize,
    pub compact_text: String,
    pub estimated_tokens: usize,
}

fn element_signature(el: &IndexedElement) -> String {
    let checked = match el.checked {
        Some(true) => "ON",
        Some(false) => "OFF",
        None => "",
    };
    format!(
        "{}|{}|{}|{}|{}|{}|{}",
        el.role,
        el.label,
        el.cx / 24,
        el.cy / 24,
        checked,
        el.editable,
        el.password
    )
}

fn format_element_line(el: &IndexedElement) -> String {
    let mut line = String::with_capacity(96);
    if !el.pane.is_empty() {
        let _ = write!(line, "[{}][{}] {}", el.pane, el.id, el.role);
    } else {
        let _ = write!(line, "[{}] {}", el.id, el.role);
    }
    if !el.label.is_empty() {
        let _ = write!(line, " \"{}\"", el.label);
    }
    if let Some(checked) = el.checked {
        let _ = write!(line, " {}", if checked { "[ON]" } else { "[OFF]" });
    }
    if el.password {
        line.push_str(" [SECRET]");
    } else if el.editable {
        line.push_str(" [EDIT]");
    }
    if el.scrollable {
        line.push_str(" [SCROLL]");
    }
    line
}

/// Computes a compact delta representation between `prev` and `curr` screens.
/// Falls back to returning `curr_compact_text` when the app changed or >65% of nodes changed,
/// because sending a huge diff is longer than sending the fresh screen directly.
pub fn compute_screen_diff(
    prev_package: &str,
    prev_elements: &[IndexedElement],
    curr_package: &str,
    curr_elements: &[IndexedElement],
    curr_compact_text: &str,
) -> ScreenDiff {
    if prev_package.is_empty() || prev_package != curr_package || prev_elements.is_empty() {
        let est = (curr_compact_text.len() + 3) / 4;
        return ScreenDiff {
            is_delta: false,
            added_count: curr_elements.len(),
            removed_count: 0,
            changed_count: 0,
            compact_text: curr_compact_text.to_string(),
            estimated_tokens: est,
        };
    }

    let prev_sigs: HashMap<String, &IndexedElement> = prev_elements
        .iter()
        .map(|e| (element_signature(e), e))
        .collect();
    let curr_sigs: HashMap<String, &IndexedElement> = curr_elements
        .iter()
        .map(|e| (element_signature(e), e))
        .collect();

    // Index by spatial cell + role to distinguish "changed" (e.g. switch toggled or label updated)
    // from pure add/remove.
    let mut prev_by_pos: HashMap<(String, i32, i32), &IndexedElement> = HashMap::new();
    for e in prev_elements {
        prev_by_pos.insert((e.role.clone(), e.cx / 32, e.cy / 32), e);
    }

    let mut added = Vec::new();
    let mut changed = Vec::new();
    let mut removed = Vec::new();

    for e in curr_elements {
        let sig = element_signature(e);
        if prev_sigs.contains_key(&sig) {
            continue;
        }
        let pos_key = (e.role.clone(), e.cx / 32, e.cy / 32);
        if let Some(old) = prev_by_pos.get(&pos_key) {
            if element_signature(old) != sig {
                changed.push((old, e));
                continue;
            }
        }
        added.push(e);
    }

    for e in prev_elements {
        let sig = element_signature(e);
        if !curr_sigs.contains_key(&sig) {
            removed.push(e);
        }
    }

    // If screen barely changed, emit a super short message.
    if added.is_empty() && changed.is_empty() && removed.is_empty() {
        let text = format!("APP: {curr_package}\n(unchanged screen — {} interactive elements)\n", curr_elements.len());
        let est = (text.len() + 3) / 4;
        return ScreenDiff {
            is_delta: true,
            added_count: 0,
            removed_count: 0,
            changed_count: 0,
            compact_text: text,
            estimated_tokens: est,
        };
    }

    // If more than 65% of the screen churned, send the clean full screen instead.
    let churn = added.len() + changed.len();
    let total = curr_elements.len().max(1);
    if churn * 100 > total * 65 {
        let est = (curr_compact_text.len() + 3) / 4;
        return ScreenDiff {
            is_delta: false,
            added_count: added.len(),
            removed_count: removed.len(),
            changed_count: changed.len(),
            compact_text: curr_compact_text.to_string(),
            estimated_tokens: est,
        };
    }

    let mut out = String::with_capacity(512);
    let _ = writeln!(out, "DELTA: {curr_package}");
    for (_, new_el) in &changed {
        let _ = writeln!(out, "~ {}", format_element_line(new_el));
    }
    for el in &added {
        let _ = writeln!(out, "+ {}", format_element_line(el));
    }
    if !removed.is_empty() {
        let _ = write!(out, "- removed: ");
        for (i, el) in removed.iter().take(6).enumerate() {
            if i > 0 {
                out.push_str(", ");
            }
            if el.label.is_empty() {
                let _ = write!(out, "{}", el.role);
            } else {
                let _ = write!(out, "\"{}\"", el.label);
            }
        }
        if removed.len() > 6 {
            let _ = write!(out, " (+{} more)", removed.len() - 6);
        }
        out.push('\n');
    }

    // Only keep delta if it is actually shorter than full screen.
    if out.len() >= curr_compact_text.len() {
        let est = (curr_compact_text.len() + 3) / 4;
        return ScreenDiff {
            is_delta: false,
            added_count: added.len(),
            removed_count: removed.len(),
            changed_count: changed.len(),
            compact_text: curr_compact_text.to_string(),
            estimated_tokens: est,
        };
    }

    let est = (out.len() + 3) / 4;
    ScreenDiff {
        is_delta: true,
        added_count: added.len(),
        removed_count: removed.len(),
        changed_count: changed.len(),
        compact_text: out,
        estimated_tokens: est,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn mk(id: u32, role: &str, label: &str, cx: i32, cy: i32, checked: Option<bool>) -> IndexedElement {
        IndexedElement {
            id,
            role: role.to_string(),
            label: label.to_string(),
            pane: String::new(),
            cx,
            cy,
            bounds: [cx - 40, cy - 20, cx + 40, cy + 20],
            clickable: true,
            scrollable: false,
            editable: false,
            password: false,
            checked,
        }
    }

    #[test]
    fn emits_compact_delta_for_toggle_change() {
        let prev = vec![
            mk(1, "btn", "Network", 100, 100, None),
            mk(2, "switch", "Bluetooth", 100, 200, Some(false)),
            mk(3, "btn", "Display", 100, 300, None),
            mk(4, "btn", "Sound", 100, 400, None),
        ];
        let curr = vec![
            mk(1, "btn", "Network", 100, 100, None),
            mk(2, "switch", "Bluetooth", 100, 200, Some(true)),
            mk(3, "btn", "Display", 100, 300, None),
            mk(4, "btn", "Sound", 100, 400, None),
        ];
        let full = "APP: com.android.settings\n[1] btn \"Network\"\n[2] switch \"Bluetooth\" [OFF]\n[3] btn \"Display\"\n[4] btn \"Sound\"\n";
        let diff = compute_screen_diff("com.android.settings", &prev, "com.android.settings", &curr, full);
        assert!(diff.is_delta);
        assert_eq!(diff.changed_count, 1);
        assert!(diff.compact_text.contains("Bluetooth"));
        assert!(diff.compact_text.contains("[ON]"));
        assert!(diff.compact_text.len() < full.len());
    }

    #[test]
    fn falls_back_to_full_screen_when_app_changes() {
        let prev = vec![mk(1, "btn", "Old", 100, 100, None)];
        let curr = vec![mk(1, "btn", "New", 100, 100, None)];
        let full = "APP: com.other.app\n[1] btn \"New\"\n";
        let diff = compute_screen_diff("com.android.settings", &prev, "com.other.app", &curr, full);
        assert!(!diff.is_delta);
        assert_eq!(diff.compact_text, full);
    }
}
