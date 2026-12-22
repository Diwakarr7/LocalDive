pub mod context;
pub mod diff;
pub mod fast_path;
pub mod image_prep;
pub mod protocol;
pub mod safety;
pub mod skill_cache;
pub mod ui_tree;

use jni::objects::{JByteArray, JClass, JString};
use jni::sys::{jboolean, jint, jstring, JNI_TRUE};
use jni::JNIEnv;
use serde::Serialize;

#[derive(Serialize)]
struct ErrorJson {
    error: String,
}

fn to_jstring(env: &mut JNIEnv, text: &str) -> jstring {
    match env.new_string(text) {
        Ok(s) => s.into_raw(),
        Err(_) => std::ptr::null_mut(),
    }
}

fn get_string(env: &mut JNIEnv, s: &JString) -> String {
    env.get_string(s)
        .map(|v| v.to_string_lossy().into_owned())
        .unwrap_or_default()
}

fn err_json(msg: impl Into<String>) -> String {
    serde_json::to_string(&ErrorJson { error: msg.into() })
        .unwrap_or_else(|_| "{\"error\":\"internal\"}".to_string())
}

// -----------------------------------------------------------------------------
// JNI exports for `com.localdive.app.core.NativeCore`
// -----------------------------------------------------------------------------

#[no_mangle]
pub extern "system" fn Java_com_localdive_app_core_NativeCore_nativeVersion(
    mut env: JNIEnv,
    _class: JClass,
) -> jstring {
    to_jstring(&mut env, concat!("localdive-core ", env!("CARGO_PKG_VERSION"), " (Rust + NEON)"))
}

#[no_mangle]
pub extern "system" fn Java_com_localdive_app_core_NativeCore_nativeSystemPrompt(
    mut env: JNIEnv,
    _class: JClass,
) -> jstring {
    to_jstring(&mut env, protocol::system_prompt())
}

#[no_mangle]
pub extern "system" fn Java_com_localdive_app_core_NativeCore_nativePruneUiTree(
    mut env: JNIEnv,
    _class: JClass,
    package_name: JString,
    raw_nodes_json: JString,
    screen_w: jint,
    screen_h: jint,
    max_elements: jint,
    max_chars: jint,
) -> jstring {
    let pkg = get_string(&mut env, &package_name);
    let raw_json = get_string(&mut env, &raw_nodes_json);
    let raw_nodes: Vec<ui_tree::RawUiNode> = match serde_json::from_str(&raw_json) {
        Ok(v) => v,
        Err(e) => return to_jstring(&mut env, &err_json(format!("raw_nodes parse: {e}"))),
    };
    let pruned = ui_tree::prune_ui_tree(
        &pkg,
        &raw_nodes,
        screen_w,
        screen_h,
        max_elements.max(10) as usize,
        max_chars.max(400) as usize,
    );
    let out = serde_json::to_string(&pruned).unwrap_or_else(|e| err_json(e.to_string()));
    to_jstring(&mut env, &out)
}

#[no_mangle]
pub extern "system" fn Java_com_localdive_app_core_NativeCore_nativeComputeScreenDiff(
    mut env: JNIEnv,
    _class: JClass,
    prev_package: JString,
    prev_elements_json: JString,
    curr_package: JString,
    curr_elements_json: JString,
    curr_compact_text: JString,
) -> jstring {
    let prev_pkg = get_string(&mut env, &prev_package);
    let prev_json = get_string(&mut env, &prev_elements_json);
    let curr_pkg = get_string(&mut env, &curr_package);
    let curr_json = get_string(&mut env, &curr_elements_json);
    let curr_text = get_string(&mut env, &curr_compact_text);

    let prev_elems: Vec<ui_tree::IndexedElement> =
        serde_json::from_str(&prev_json).unwrap_or_default();
    let curr_elems: Vec<ui_tree::IndexedElement> =
        serde_json::from_str(&curr_json).unwrap_or_default();

    let delta = diff::compute_screen_diff(&prev_pkg, &prev_elems, &curr_pkg, &curr_elems, &curr_text);
    let out = serde_json::to_string(&delta).unwrap_or_else(|e| err_json(e.to_string()));
    to_jstring(&mut env, &out)
}

#[no_mangle]
pub extern "system" fn Java_com_localdive_app_core_NativeCore_nativeBuildTurnPrompt(
    mut env: JNIEnv,
    _class: JClass,
    goal: JString,
    step: jint,
    max_steps: jint,
    compact_screen: JString,
    history_json: JString,
    max_history: jint,
    max_prompt_chars: jint,
) -> jstring {
    let goal = get_string(&mut env, &goal);
    let screen = get_string(&mut env, &compact_screen);
    let hist_raw = get_string(&mut env, &history_json);
    let history: Vec<String> = serde_json::from_str(&hist_raw).unwrap_or_default();
    let prompt = context::build_turn_prompt(
        &goal,
        step.max(1) as usize,
        max_steps.max(1) as usize,
        &screen,
        &history,
        max_history.max(0) as usize,
        max_prompt_chars.max(800) as usize,
    );
    to_jstring(&mut env, &prompt)
}

#[no_mangle]
pub extern "system" fn Java_com_localdive_app_core_NativeCore_nativeParseAction(
    mut env: JNIEnv,
    _class: JClass,
    raw_model_output: JString,
) -> jstring {
    let raw = get_string(&mut env, &raw_model_output);
    let json = match protocol::parse_action(&raw) {
        Ok(action) => serde_json::to_string(&action).unwrap_or_else(|e| err_json(e.to_string())),
        Err(e) => err_json(e),
    };
    to_jstring(&mut env, &json)
}

#[no_mangle]
pub extern "system" fn Java_com_localdive_app_core_NativeCore_nativeTryFastPath(
    mut env: JNIEnv,
    _class: JClass,
    goal: JString,
    step: jint,
) -> jstring {
    let goal = get_string(&mut env, &goal);
    match fast_path::try_match(&goal, step.max(1) as usize) {
        Some(action) => {
            let json = serde_json::to_string(&action).unwrap_or_default();
            to_jstring(&mut env, &json)
        }
        None => to_jstring(&mut env, ""),
    }
}

#[no_mangle]
pub extern "system" fn Java_com_localdive_app_core_NativeCore_nativeEvaluateSafety(
    mut env: JNIEnv,
    _class: JClass,
    action_json: JString,
    elements_json: JString,
    package_name: JString,
    has_password_field: jboolean,
    confirm_risky_actions: jboolean,
    strict_confirm_all_inputs: jboolean,
) -> jstring {
    let act_str = get_string(&mut env, &action_json);
    let elems_str = get_string(&mut env, &elements_json);
    let pkg = get_string(&mut env, &package_name);

    let action: protocol::AgentAction = match serde_json::from_str(&act_str) {
        Ok(v) => v,
        Err(e) => return to_jstring(&mut env, &err_json(format!("action parse: {e}"))),
    };
    let elements: Vec<ui_tree::IndexedElement> =
        serde_json::from_str(&elems_str).unwrap_or_default();

    let verdict = safety::evaluate_action(
        &action,
        &elements,
        &pkg,
        has_password_field == JNI_TRUE,
        confirm_risky_actions == JNI_TRUE,
        strict_confirm_all_inputs == JNI_TRUE,
    );
    let out = serde_json::to_string(&verdict).unwrap_or_else(|e| err_json(e.to_string()));
    to_jstring(&mut env, &out)
}

#[no_mangle]
pub extern "system" fn Java_com_localdive_app_core_NativeCore_nativeIsStuckLoop(
    mut env: JNIEnv,
    _class: JClass,
    history_pairs_json: JString,
    current_hash: JString,
    current_action: JString,
) -> jboolean {
    let raw = get_string(&mut env, &history_pairs_json);
    let hash = get_string(&mut env, &current_hash);
    let action = get_string(&mut env, &current_action);
    let pairs: Vec<(String, String)> = serde_json::from_str(&raw).unwrap_or_default();
    if safety::is_stuck_loop(&pairs, &hash, &action) {
        1
    } else {
        0
    }
}

#[no_mangle]
pub extern "system" fn Java_com_localdive_app_core_NativeCore_nativeLookupSkill(
    mut env: JNIEnv,
    _class: JClass,
    cache_path: JString,
    start_package: JString,
    goal: JString,
) -> jstring {
    let path = get_string(&mut env, &cache_path);
    let pkg = get_string(&mut env, &start_package);
    let goal = get_string(&mut env, &goal);
    match skill_cache::lookup_skill(&path, &pkg, &goal) {
        Some(skill) => {
            let out = serde_json::to_string(&skill).unwrap_or_default();
            to_jstring(&mut env, &out)
        }
        None => to_jstring(&mut env, ""),
    }
}

#[no_mangle]
pub extern "system" fn Java_com_localdive_app_core_NativeCore_nativeSaveSkill(
    mut env: JNIEnv,
    _class: JClass,
    cache_path: JString,
    start_package: JString,
    goal: JString,
    actions_json: JString,
) -> jboolean {
    let path = get_string(&mut env, &cache_path);
    let pkg = get_string(&mut env, &start_package);
    let goal = get_string(&mut env, &goal);
    let actions_raw = get_string(&mut env, &actions_json);
    let actions: Vec<protocol::AgentAction> =
        serde_json::from_str(&actions_raw).unwrap_or_default();
    match skill_cache::save_skill(&path, &pkg, &goal, &actions) {
        Ok(true) => 1,
        _ => 0,
    }
}

#[no_mangle]
pub extern "system" fn Java_com_localdive_app_core_NativeCore_nativeCountSkills(
    mut env: JNIEnv,
    _class: JClass,
    cache_path: JString,
) -> jint {
    let path = get_string(&mut env, &cache_path);
    skill_cache::count_skills(&path) as jint
}

#[no_mangle]
pub extern "system" fn Java_com_localdive_app_core_NativeCore_nativeClearSkills(
    mut env: JNIEnv,
    _class: JClass,
    cache_path: JString,
) -> jboolean {
    let path = get_string(&mut env, &cache_path);
    if skill_cache::clear_skills(&path).is_ok() {
        1
    } else {
        0
    }
}

#[no_mangle]
pub extern "system" fn Java_com_localdive_app_core_NativeCore_nativeDownscaleRgbaToJpeg<'a>(
    env: JNIEnv<'a>,
    _class: JClass<'a>,
    rgba_bytes: JByteArray<'a>,
    width: jint,
    height: jint,
    max_edge: jint,
    quality: jint,
) -> JByteArray<'a> {
    let raw = match env.convert_byte_array(&rgba_bytes) {
        Ok(v) => v,
        Err(_) => return JByteArray::default(),
    };
    let jpeg = match image_prep::downscale_rgba_to_jpeg(
        &raw,
        width.max(1) as u32,
        height.max(1) as u32,
        max_edge.max(256) as u32,
        quality.clamp(35, 95) as u8,
    ) {
        Ok(v) => v,
        Err(_) => return JByteArray::default(),
    };
    env.byte_array_from_slice(&jpeg).unwrap_or_default()
}
