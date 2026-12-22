use crate::protocol::AgentAction;
use serde::{Deserialize, Serialize};
use std::collections::HashMap;
use std::fs;
use std::path::Path;

const MAX_SKILLS: usize = 128;

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct CachedSkill {
    pub key: String,
    pub goal: String,
    pub start_package: String,
    pub actions: Vec<AgentAction>,
    pub hits: u32,
}

#[derive(Debug, Default, Serialize, Deserialize)]
struct SkillStore {
    skills: HashMap<String, CachedSkill>,
}

fn normalize_goal(goal: &str) -> String {
    let mut out = String::with_capacity(goal.len());
    let mut prev_ws = false;
    for ch in goal.trim().chars() {
        if ch.is_alphanumeric() {
            for lc in ch.to_lowercase() {
                out.push(lc);
            }
            prev_ws = false;
        } else if (ch.is_whitespace() || ch == '-' || ch == '_' || ch == '/') && !prev_ws && !out.is_empty() {
            out.push(' ');
            prev_ws = true;
        }
    }
    out.trim().to_string()
}

fn make_key(start_package: &str, goal: &str) -> String {
    format!("{}::{}", start_package.trim().to_ascii_lowercase(), normalize_goal(goal))
}

fn load_store(path: &Path) -> SkillStore {
    let Ok(bytes) = fs::read_to_string(path) else {
        return SkillStore::default();
    };
    serde_json::from_str(&bytes).unwrap_or_default()
}

fn save_store(path: &Path, store: &SkillStore) -> Result<(), String> {
    if let Some(parent) = path.parent() {
        fs::create_dir_all(parent).map_err(|e| format!("mkdir failed: {e}"))?;
    }
    let tmp = path.with_extension("json.tmp");
    let data = serde_json::to_string(store).map_err(|e| format!("serialize failed: {e}"))?;
    fs::write(&tmp, data).map_err(|e| format!("write failed: {e}"))?;
    fs::rename(&tmp, path).map_err(|e| format!("rename failed: {e}"))?;
    Ok(())
}

/// Looks up a previously successful macro for `(start_package, goal)` so repeat tasks
/// replay instantaneously with zero LLM wake-up.
pub fn lookup_skill(cache_path: &str, start_package: &str, goal: &str) -> Option<CachedSkill> {
    if cache_path.is_empty() || goal.trim().is_empty() {
        return None;
    }
    let path = Path::new(cache_path);
    let mut store = load_store(path);
    let key = make_key(start_package, goal);
    let skill = store.skills.get_mut(&key)?;
    skill.hits = skill.hits.saturating_add(1);
    let snapshot = skill.clone();
    let _ = save_store(path, &store);
    Some(snapshot)
}

/// Saves a validated action sequence (1..=6 steps) after a run completes cleanly.
/// Never caches sequences containing `Type` actions to avoid storing typed secrets or stale text.
pub fn save_skill(
    cache_path: &str,
    start_package: &str,
    goal: &str,
    actions: &[AgentAction],
) -> Result<bool, String> {
    if cache_path.is_empty() || goal.trim().len() < 3 || actions.is_empty() || actions.len() > 6 {
        return Ok(false);
    }
    let has_unsafe_or_ephemeral = actions.iter().any(|a| {
        matches!(
            a,
            AgentAction::Type { .. } | AgentAction::AskUser { .. } | AgentAction::TapXy { .. }
        )
    });
    if has_unsafe_or_ephemeral {
        return Ok(false);
    }

    let path = Path::new(cache_path);
    let mut store = load_store(path);
    if store.skills.len() >= MAX_SKILLS {
        if let Some(evict_key) = store
            .skills
            .iter()
            .min_by_key(|(_, v)| v.hits)
            .map(|(k, _)| k.clone())
        {
            store.skills.remove(&evict_key);
        }
    }

    let key = make_key(start_package, goal);
    let trimmed_actions: Vec<AgentAction> = actions
        .iter()
        .filter(|a| !matches!(a, AgentAction::Done { .. } | AgentAction::Wait { .. }))
        .cloned()
        .collect();
    if trimmed_actions.is_empty() {
        return Ok(false);
    }

    store.skills.insert(
        key.clone(),
        CachedSkill {
            key,
            goal: goal.trim().to_string(),
            start_package: start_package.to_string(),
            actions: trimmed_actions,
            hits: 1,
        },
    );
    save_store(path, &store)?;
    Ok(true)
}

pub fn count_skills(cache_path: &str) -> usize {
    if cache_path.is_empty() {
        return 0;
    }
    load_store(Path::new(cache_path)).skills.len()
}

pub fn clear_skills(cache_path: &str) -> Result<(), String> {
    if cache_path.is_empty() {
        return Ok(());
    }
    let path = Path::new(cache_path);
    if path.exists() {
        fs::remove_file(path).map_err(|e| format!("remove failed: {e}"))?;
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn saves_and_replays_safe_skill_and_skips_typed_actions() {
        let tmp = std::env::temp_dir().join(format!("localdive_skills_{}.json", std::process::id()));
        let path = tmp.to_string_lossy().to_string();
        let _ = clear_skills(&path);

        let safe_seq = vec![
            AgentAction::OpenApp {
                app: "Settings".to_string(),
                reason: "open".to_string(),
            },
            AgentAction::Tap {
                id: 3,
                reason: "wifi".to_string(),
            },
            AgentAction::Done {
                summary: "opened wifi".to_string(),
            },
        ];
        assert!(save_skill(&path, "com.android.launcher", "Open Wi-Fi!", &safe_seq).unwrap());
        let found = lookup_skill(&path, "com.android.launcher", "open wi fi").unwrap();
        assert_eq!(found.actions.len(), 2);
        assert_eq!(found.hits, 2);

        let typed_seq = vec![AgentAction::Type {
            id: Some(1),
            text: "secret".to_string(),
            submit: true,
            reason: "login".to_string(),
        }];
        assert!(!save_skill(&path, "com.example", "Login", &typed_seq).unwrap());
        assert_eq!(count_skills(&path), 1);
        let _ = clear_skills(&path);
    }
}
