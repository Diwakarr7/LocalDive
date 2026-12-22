use crate::protocol::AgentAction;
use crate::ui_tree::IndexedElement;
use serde::{Deserialize, Serialize};

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "snake_case")]
pub enum RiskLevel {
    Safe,
    Confirm,
    Block,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct SafetyVerdict {
    pub level: RiskLevel,
    pub reason: String,
    pub target_label: String,
}

const RISKY_KEYWORDS: &[&str] = &[
    "pay",
    "buy",
    "purchase",
    "checkout",
    "place order",
    "order now",
    "confirm payment",
    "transfer",
    "send money",
    "send",
    "delete",
    "remove",
    "erase",
    "uninstall",
    "factory reset",
    "format",
    "clear all",
    "publish",
    "post now",
    "submit",
    "unsubscribe",
    "logout",
    "log out",
    "sign out",
    "call ",
    "book now",
    "approve",
    "authorize",
    "upi",
];

const SENSITIVE_PACKAGES: &[&str] = &[
    "com.android.packageinstaller",
    "com.google.android.packageinstaller",
    "com.android.permissioncontroller",
    "com.google.android.permissioncontroller",
    "com.google.android.apps.nbu.paisa.user", // Google Pay (India)
    "com.phonepe.app",                        // PhonePe
    "net.one97.paytm",                        // Paytm
    "in.org.npci.upiapp",                     // BHIM UPI
    "com.csam.icici.bank.imobile",            // ICICI iMobile
    "com.snapwork.hdfc",                      // HDFC MobileBanking
    "com.sbi.lotusintouch",                   // YONO SBI
    "com.axis.mobile",                        // Axis Mobile
    "com.dreamplug.androidapp",               // CRED
];

/// Evaluates whether an action should execute immediately, ask user confirmation, or pause hard.
pub fn evaluate_action(
    action: &AgentAction,
    elements: &[IndexedElement],
    package_name: &str,
    has_password_field: bool,
    confirm_risky_actions: bool,
    strict_confirm_all_inputs: bool,
) -> SafetyVerdict {
    if let AgentAction::Done { .. } | AgentAction::AskUser { .. } | AgentAction::Wait { .. } = action {
        return SafetyVerdict {
            level: RiskLevel::Safe,
            reason: String::new(),
            target_label: String::new(),
        };
    }

    if let AgentAction::Global { .. } | AgentAction::Scroll { .. } = action {
        return SafetyVerdict {
            level: RiskLevel::Safe,
            reason: String::new(),
            target_label: String::new(),
        };
    }

    if let AgentAction::OpenApp { app, .. } = action {
        if strict_confirm_all_inputs {
            return SafetyVerdict {
                level: RiskLevel::Confirm,
                reason: format!("Confirm opening app \"{app}\"."),
                target_label: app.clone(),
            };
        }
        return SafetyVerdict {
            level: RiskLevel::Safe,
            reason: String::new(),
            target_label: app.clone(),
        };
    }

    if let AgentAction::Type { id, text, .. } = action {
        let target = id.and_then(|eid| elements.iter().find(|e| e.id == eid));
        if has_password_field || target.is_some_and(|e| e.password) {
            return SafetyVerdict {
                level: RiskLevel::Block,
                reason: "Paused because a password, PIN, or OTP field is visible.".to_string(),
                target_label: target.map(|t| t.label.clone()).unwrap_or_default(),
            };
        }
        if strict_confirm_all_inputs {
            return SafetyVerdict {
                level: RiskLevel::Confirm,
                reason: format!("Confirm typing \"{text}\"."),
                target_label: target.map(|t| t.label.clone()).unwrap_or_default(),
            };
        }
        if confirm_risky_actions && text.trim().len() >= 2 {
            let lower_pkg = package_name.to_ascii_lowercase();
            if SENSITIVE_PACKAGES.iter().any(|p| lower_pkg.contains(p)) {
                return SafetyVerdict {
                    level: RiskLevel::Confirm,
                    reason: format!("Typing into sensitive/payment app ({package_name})."),
                    target_label: target.map(|t| t.label.clone()).unwrap_or_default(),
                };
            }
        }
        return SafetyVerdict {
            level: RiskLevel::Safe,
            reason: String::new(),
            target_label: target.map(|t| t.label.clone()).unwrap_or_default(),
        };
    }

    if !confirm_risky_actions {
        return SafetyVerdict {
            level: RiskLevel::Safe,
            reason: String::new(),
            target_label: String::new(),
        };
    }

    if let AgentAction::Tap { id, reason } = action {
        let target = elements.iter().find(|e| e.id == *id);
        let label = target.map(|t| t.label.as_str()).unwrap_or("");
        let label_lower = label.to_ascii_lowercase();
        let reason_lower = reason.to_ascii_lowercase();

        if target.is_some_and(|e| e.password) {
            return SafetyVerdict {
                level: RiskLevel::Block,
                reason: "Paused on password field.".to_string(),
                target_label: label.to_string(),
            };
        }

        for kw in RISKY_KEYWORDS {
            let kw_trim = kw.trim();
            let hit = if kw.ends_with(' ') {
                label_lower.starts_with(kw_trim) || reason_lower.contains(kw)
            } else {
                contains_word(&label_lower, kw_trim)
            };
            if hit {
                return SafetyVerdict {
                    level: RiskLevel::Confirm,
                    reason: format!(
                        "This taps \"{}\" (sensitive action: {kw_trim}).",
                        if label.is_empty() { reason.as_str() } else { label }
                    ),
                    target_label: label.to_string(),
                };
            }
        }

        let lower_pkg = package_name.to_ascii_lowercase();
        if SENSITIVE_PACKAGES.iter().any(|p| lower_pkg.contains(p)) && !label.is_empty() {
            return SafetyVerdict {
                level: RiskLevel::Confirm,
                reason: format!("Confirm tap on \"{label}\" inside {package_name}."),
                target_label: label.to_string(),
            };
        }
    }

    SafetyVerdict {
        level: RiskLevel::Safe,
        reason: String::new(),
        target_label: String::new(),
    }
}

fn contains_word(haystack: &str, needle: &str) -> bool {
    if haystack == needle {
        return true;
    }
    let mut start = 0;
    while let Some(idx) = haystack[start..].find(needle) {
        let abs = start + idx;
        let before_ok = abs == 0
            || !haystack[..abs]
                .chars()
                .next_back()
                .is_some_and(|c| c.is_alphanumeric());
        let after_idx = abs + needle.len();
        let after_ok = after_idx >= haystack.len()
            || !haystack[after_idx..]
                .chars()
                .next()
                .is_some_and(|c| c.is_alphanumeric());
        if before_ok && after_ok {
            return true;
        }
        start = abs + needle.len();
    }
    false
}

/// Detects repeated identical (screen_hash, action) pairs so local models cannot spin forever.
pub fn is_stuck_loop(history: &[(String, String)], current_hash: &str, current_action: &str) -> bool {
    let repeats = history
        .iter()
        .rev()
        .take(4)
        .filter(|(h, a)| h == current_hash && a == current_action)
        .count();
    repeats >= 2
}

#[cfg(test)]
mod tests {
    use super::*;

    fn elem(id: u32, label: &str, password: bool) -> IndexedElement {
        IndexedElement {
            id,
            role: "btn".to_string(),
            label: label.to_string(),
            pane: String::new(),
            cx: 100,
            cy: 100,
            bounds: [50, 50, 150, 150],
            clickable: true,
            scrollable: false,
            editable: password,
            password,
            checked: None,
        }
    }

    #[test]
    fn confirms_risky_tap_and_upi_apps() {
        let elems = vec![elem(1, "Pay ₹1,299", false), elem(2, "Contacts", false)];
        let v1 = evaluate_action(
            &AgentAction::Tap { id: 1, reason: "confirm".to_string() },
            &elems,
            "com.example.shop",
            false,
            true,
            false,
        );
        assert_eq!(v1.level, RiskLevel::Confirm);

        let v_upi = evaluate_action(
            &AgentAction::Tap { id: 2, reason: "open".to_string() },
            &elems,
            "in.org.npci.upiapp",
            false,
            true,
            false,
        );
        assert_eq!(v_upi.level, RiskLevel::Confirm);

        let elems2 = vec![elem(2, "Sender Info", false)];
        let v2 = evaluate_action(
            &AgentAction::Tap { id: 2, reason: "open".to_string() },
            &elems2,
            "com.example.mail",
            false,
            true,
            false,
        );
        assert_eq!(v2.level, RiskLevel::Safe);
    }

    #[test]
    fn blocks_typing_on_password_screen() {
        let elems = vec![elem(1, "Password", true)];
        let v = evaluate_action(
            &AgentAction::Type {
                id: Some(1),
                text: "hunter2".to_string(),
                submit: true,
                reason: "login".to_string(),
            },
            &elems,
            "com.example.app",
            true,
            true,
            false,
        );
        assert_eq!(v.level, RiskLevel::Block);
    }

    #[test]
    fn detects_stuck_loop() {
        let hist = vec![
            ("aaaa".to_string(), "tap(3)".to_string()),
            ("aaaa".to_string(), "tap(3)".to_string()),
        ];
        assert!(is_stuck_loop(&hist, "aaaa", "tap(3)"));
        assert!(!is_stuck_loop(&hist, "bbbb", "tap(3)"));
    }
}
