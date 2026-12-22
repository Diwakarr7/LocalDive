use serde::{Deserialize, Serialize};
use std::collections::HashSet;
use std::fmt::Write;

/// Raw accessibility node emitted by the thin Kotlin AccessibilityService serializer.
#[derive(Debug, Clone, Deserialize)]
pub struct RawUiNode {
    #[serde(default)]
    pub text: String,
    #[serde(default)]
    pub desc: String,
    #[serde(default)]
    pub view_id: String,
    #[serde(default)]
    pub class_name: String,
    #[serde(default)]
    pub package_name: String,
    #[serde(default)]
    pub pane: String, // e.g., "L" / "R" in OnePlus Pad 3 Open Canvas split-screen, or "" for fullscreen
    #[serde(default)]
    pub bounds: [i32; 4], // [left, top, right, bottom]
    #[serde(default)]
    pub clickable: bool,
    #[serde(default)]
    pub scrollable: bool,
    #[serde(default)]
    pub editable: bool,
    #[serde(default)]
    pub checked: Option<bool>,
    #[serde(default)]
    pub enabled: bool,
    #[serde(default)]
    pub password: bool,
    #[serde(default)]
    pub focused: bool,
    #[serde(default)]
    pub visible: bool,
}

/// Pruned, indexed element returned to Kotlin so tap/type actions can resolve index -> center (x, y).
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct IndexedElement {
    pub id: u32,
    pub role: String,
    pub label: String,
    #[serde(default)]
    pub pane: String,
    pub cx: i32,
    pub cy: i32,
    pub bounds: [i32; 4],
    pub clickable: bool,
    pub scrollable: bool,
    pub editable: bool,
    pub password: bool,
    pub checked: Option<bool>,
}

/// Output of UI-tree pruning + token-budgeted compact serialization.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct PrunedScreen {
    pub package_name: String,
    pub compact_text: String,
    pub elements: Vec<IndexedElement>,
    pub raw_node_count: usize,
    pub kept_node_count: usize,
    pub estimated_tokens: usize,
    pub has_password_field: bool,
    pub screen_hash: String,
    pub ambiguous_visual_ui: bool,
}

/// Fast 64-bit FNV-1a hash for screen change detection without allocations.
pub fn fnv1a_64(bytes: &[u8]) -> u64 {
    let mut hash: u64 = 0xcbf29ce484222325;
    for &b in bytes {
        hash ^= b as u64;
        hash = hash.wrapping_mul(0x100000001b3);
    }
    hash
}

fn short_role(class_name: &str, clickable: bool, editable: bool, scrollable: bool) -> &'static str {
    let simple = class_name.rsplit('.').next().unwrap_or(class_name);
    if editable || simple.contains("EditText") || simple.contains("TextField") {
        "input"
    } else if simple.contains("CheckBox") {
        "check"
    } else if simple.contains("Switch") || simple.contains("Toggle") {
        "switch"
    } else if simple.contains("RadioButton") {
        "radio"
    } else if simple.contains("ImageButton") {
        "icon_btn"
    } else if simple.contains("Button") {
        "btn"
    } else if simple.contains("Tab") {
        "tab"
    } else if simple.contains("WebView") {
        "webview"
    } else if scrollable && !clickable {
        "scroll"
    } else if simple.contains("ImageView") {
        "img"
    } else if clickable {
        "btn"
    } else {
        "txt"
    }
}

fn clean_label(raw: &str, max_chars: usize) -> String {
    let mut out = String::with_capacity(raw.len().min(max_chars + 1));
    let mut prev_ws = false;
    let mut count = 0usize;
    for ch in raw.chars() {
        if ch.is_control() || ch.is_whitespace() {
            if !prev_ws && !out.is_empty() {
                if count >= max_chars {
                    break;
                }
                out.push(' ');
                count += 1;
                prev_ws = true;
            }
        } else {
            if count >= max_chars {
                out.push('…');
                break;
            }
            out.push(ch);
            count += 1;
            prev_ws = false;
        }
    }
    out.trim().to_string()
}

/// Prunes an accessibility node list for minimum prefill tokens on OnePlus Pad 3 (3.4K display).
/// Supports multi-window Open Canvas split-screen via optional `node.pane` tags ("L"/"R").
pub fn prune_ui_tree(
    package_name: &str,
    raw_nodes: &[RawUiNode],
    screen_w: i32,
    screen_h: i32,
    max_elements: usize,
    max_chars: usize,
) -> PrunedScreen {
    let raw_node_count = raw_nodes.len();
    let max_elements = max_elements.clamp(10, 120);
    let max_chars = max_chars.clamp(400, 10_000);

    let mut has_password_field = false;
    let mut seen_signatures: HashSet<(String, i32, i32)> = HashSet::with_capacity(raw_node_count);
    let mut candidates: Vec<(RawUiNode, String, &'static str)> = Vec::with_capacity(raw_node_count);
    let mut unlabeled_clickable = 0usize;
    let mut has_webview = false;

    for node in raw_nodes {
        if node.password && node.visible {
            has_password_field = true;
        }
        if !node.visible {
            continue;
        }
        let [l, t, r, b] = node.bounds;
        let w = r - l;
        let h = b - t;
        if w < 8 || h < 8 {
            continue;
        }
        if screen_w > 0 && screen_h > 0 && (r <= 0 || b <= 0 || l >= screen_w || t >= screen_h) {
            continue;
        }

        let role = short_role(&node.class_name, node.clickable, node.editable, node.scrollable);
        if role == "webview" {
            has_webview = true;
        }

        let primary = if !node.text.trim().is_empty() {
            node.text.as_str()
        } else if !node.desc.trim().is_empty() {
            node.desc.as_str()
        } else {
            ""
        };

        let mut label = clean_label(primary, 64);
        if label.is_empty() && !node.view_id.is_empty() {
            if let Some(tail) = node.view_id.rsplit('/').next() {
                if !tail.is_empty() && tail.len() <= 28 && !tail.starts_with("view_") {
                    label = format!("#{}", clean_label(tail, 24));
                }
            }
        }

        let interactive = node.clickable || node.scrollable || node.editable || node.password;
        if !interactive && label.is_empty() {
            continue;
        }
        if !node.enabled && !interactive && label.len() < 2 {
            continue;
        }
        if interactive && (label.is_empty() || label.starts_with('#')) {
            unlabeled_clickable += 1;
        }

        let cx = (l + r) / 2;
        let cy = (t + b) / 2;
        if !label.is_empty() {
            let sig = (label.to_ascii_lowercase(), cx / 24, cy / 24);
            if !interactive && seen_signatures.contains(&sig) {
                continue;
            }
            seen_signatures.insert(sig);
        }

        candidates.push((node.clone(), label, role));
    }

    candidates.sort_by(|a, b| priority_score(&b.0, &b.1).cmp(&priority_score(&a.0, &a.1)));
    candidates.truncate(max_elements);

    // Group by pane (when split-screen is active), then row-band quantized by 40 px.
    candidates.sort_by_key(|(n, _, _)| {
        let cy = (n.bounds[1] + n.bounds[3]) / 2;
        let cx = (n.bounds[0] + n.bounds[2]) / 2;
        (n.pane.clone(), cy / 40, cx)
    });

    let mut elements = Vec::with_capacity(candidates.len());
    let mut compact_text = String::with_capacity(max_chars.min(2048));
    let _ = writeln!(
        compact_text,
        "APP: {}",
        if package_name.is_empty() { "unknown" } else { package_name }
    );
    if has_password_field {
        let _ = writeln!(compact_text, "WARN: PASSWORD_FIELD_VISIBLE");
    }

    for (idx, (node, label, role)) in candidates.into_iter().enumerate() {
        let id = (idx + 1) as u32;
        let [l, t, r, b] = node.bounds;
        let cx = (l + r) / 2;
        let cy = (t + b) / 2;

        let mut line = String::with_capacity(96);
        if !node.pane.is_empty() {
            let _ = write!(line, "[{}][{id}] {role}", node.pane);
        } else {
            let _ = write!(line, "[{id}] {role}");
        }
        if !label.is_empty() {
            let _ = write!(line, " \"{label}\"");
        }
        if let Some(checked) = node.checked {
            let _ = write!(line, " {}", if checked { "[ON]" } else { "[OFF]" });
        }
        if node.password {
            line.push_str(" [SECRET]");
        } else if node.editable {
            line.push_str(" [EDIT]");
        }
        if node.scrollable {
            line.push_str(" [SCROLL]");
        }
        if node.focused {
            line.push_str(" [FOCUSED]");
        }

        if compact_text.len() + line.len() + 1 > max_chars {
            break;
        }
        compact_text.push_str(&line);
        compact_text.push('\n');

        elements.push(IndexedElement {
            id,
            role: role.to_string(),
            label,
            pane: node.pane,
            cx,
            cy,
            bounds: node.bounds,
            clickable: node.clickable,
            scrollable: node.scrollable,
            editable: node.editable,
            password: node.password,
            checked: node.checked,
        });
    }

    let kept_node_count = elements.len();
    let hash_val = fnv1a_64(compact_text.as_bytes());
    let screen_hash = format!("{hash_val:016x}");
    let estimated_tokens = (compact_text.len() + 3) / 4;
    let ambiguous_visual_ui = has_webview
        || kept_node_count <= 2
        || (unlabeled_clickable >= 3 && unlabeled_clickable * 2 >= kept_node_count.max(1));

    PrunedScreen {
        package_name: package_name.to_string(),
        compact_text,
        elements,
        raw_node_count,
        kept_node_count,
        estimated_tokens,
        has_password_field,
        screen_hash,
        ambiguous_visual_ui,
    }
}

fn priority_score(node: &RawUiNode, label: &str) -> u8 {
    let mut score = 0u8;
    if node.password {
        score += 10;
    }
    if node.editable {
        score += 8;
    }
    if node.clickable {
        score += 6;
    }
    if node.scrollable {
        score += 4;
    }
    if !label.is_empty() && !label.starts_with('#') {
        score += 5;
    }
    if node.focused {
        score += 3;
    }
    score
}

#[cfg(test)]
mod tests {
    use super::*;

    fn mk_node(text: &str, class: &str, bounds: [i32; 4], clickable: bool, visible: bool) -> RawUiNode {
        RawUiNode {
            text: text.to_string(),
            desc: String::new(),
            view_id: String::new(),
            class_name: class.to_string(),
            package_name: "com.android.settings".to_string(),
            pane: String::new(),
            bounds,
            clickable,
            scrollable: false,
            editable: false,
            checked: None,
            enabled: true,
            password: false,
            focused: false,
            visible,
        }
    }

    #[test]
    fn prunes_invisible_and_zero_area_and_sorts_spatially() {
        let nodes = vec![
            mk_node("Hidden", "android.widget.Button", [0, 0, 100, 50], true, false),
            mk_node("Tiny", "android.widget.Button", [10, 10, 12, 12], true, true),
            mk_node("Bottom", "android.widget.Button", [20, 800, 200, 860], true, true),
            mk_node("TopRight", "android.widget.Button", [500, 20, 650, 70], true, true),
            mk_node("TopLeft", "android.widget.Button", [20, 20, 180, 70], true, true),
        ];

        let pruned = prune_ui_tree("com.android.settings", &nodes, 2400, 3392, 50, 2000);
        assert_eq!(pruned.kept_node_count, 3);
        assert_eq!(pruned.elements[0].label, "TopLeft");
        assert_eq!(pruned.elements[1].label, "TopRight");
        assert_eq!(pruned.elements[2].label, "Bottom");
        assert!(pruned.compact_text.contains("[1] btn \"TopLeft\""));
    }

    #[test]
    fn supports_split_screen_pane_tags() {
        let mut left = mk_node("Inbox", "android.widget.Button", [20, 20, 300, 80], true, true);
        left.pane = "L".to_string();
        let mut right = mk_node("Notes", "android.widget.Button", [1300, 20, 1600, 80], true, true);
        right.pane = "R".to_string();
        let pruned = prune_ui_tree("split", &[right, left], 2400, 1600, 50, 2000);
        assert!(pruned.compact_text.contains("[L][1] btn \"Inbox\""));
        assert!(pruned.compact_text.contains("[R][2] btn \"Notes\""));
    }

    #[test]
    fn detects_password_and_visual_ambiguity() {
        let mut pw = mk_node("", "android.widget.EditText", [10, 10, 400, 80], true, true);
        pw.editable = true;
        pw.password = true;
        let pruned = prune_ui_tree("com.example.bank", &[pw], 2400, 3392, 50, 2000);
        assert!(pruned.has_password_field);
        assert!(pruned.ambiguous_visual_ui);
        assert!(pruned.compact_text.contains("PASSWORD_FIELD_VISIBLE"));
    }
}
