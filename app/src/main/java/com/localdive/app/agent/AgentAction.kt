package com.localdive.app.agent

import org.json.JSONArray
import org.json.JSONObject

sealed interface AgentAction {
    val shortLabel: String
    val reason: String

    data class Tap(val id: Int, override val reason: String) : AgentAction {
        override val shortLabel: String get() = "tap($id)"
    }

    data class TapXy(val x: Int, val y: Int, override val reason: String) : AgentAction {
        override val shortLabel: String get() = "tap_xy($x,$y)"
    }

    data class Type(
        val id: Int?,
        val text: String,
        val submit: Boolean,
        override val reason: String,
    ) : AgentAction {
        override val shortLabel: String
            get() = "type(${id?.let { "#$it " } ?: ""}\"${text.take(24)}\"${if (submit) " +enter" else ""})"
    }

    data class Scroll(val direction: String, override val reason: String) : AgentAction {
        override val shortLabel: String get() = "scroll($direction)"
    }

    data class OpenApp(val app: String, override val reason: String) : AgentAction {
        override val shortLabel: String get() = "open_app(\"$app\")"
    }

    data class Global(val key: String, override val reason: String) : AgentAction {
        override val shortLabel: String get() = "global($key)"
    }

    data class Wait(val ms: Long, override val reason: String) : AgentAction {
        override val shortLabel: String get() = "wait(${ms}ms)"
    }

    data class AskUser(val question: String) : AgentAction {
        override val reason: String get() = question
        override val shortLabel: String get() = "ask_user(\"${question.take(24)}\")"
    }

    data class Done(val summary: String) : AgentAction {
        override val reason: String get() = summary
        override val shortLabel: String get() = "done(\"${summary.take(32)}\")"
    }

    fun toJson(): JSONObject = JSONObject().apply {
        when (this@AgentAction) {
            is Tap -> {
                put("action", "tap")
                put("id", id)
                put("reason", reason)
            }
            is TapXy -> {
                put("action", "tap_xy")
                put("x", x)
                put("y", y)
                put("reason", reason)
            }
            is Type -> {
                put("action", "type")
                if (id != null) put("id", id)
                put("text", text)
                put("submit", submit)
                put("reason", reason)
            }
            is Scroll -> {
                put("action", "scroll")
                put("direction", direction)
                put("reason", reason)
            }
            is OpenApp -> {
                put("action", "open_app")
                put("app", app)
                put("reason", reason)
            }
            is Global -> {
                put("action", "global")
                put("key", key)
                put("reason", reason)
            }
            is Wait -> {
                put("action", "wait")
                put("ms", ms)
                put("reason", reason)
            }
            is AskUser -> {
                put("action", "ask_user")
                put("question", question)
            }
            is Done -> {
                put("action", "done")
                put("summary", summary)
            }
        }
    }

    companion object {
        fun fromJsonString(raw: String): Result<AgentAction> = runCatching {
            val obj = JSONObject(raw)
            if (obj.has("error")) {
                error(obj.optString("error", "Parse error"))
            }
            fromJsonObject(obj)
        }

        fun fromJsonObject(obj: JSONObject): AgentAction {
            return when (obj.optString("action")) {
                "tap" -> Tap(obj.getInt("id"), obj.optString("reason"))
                "tap_xy" -> TapXy(obj.getInt("x"), obj.getInt("y"), obj.optString("reason"))
                "type" -> Type(
                    id = if (obj.has("id") && !obj.isNull("id")) obj.getInt("id") else null,
                    text = obj.optString("text"),
                    submit = obj.optBoolean("submit", false),
                    reason = obj.optString("reason"),
                )
                "scroll" -> Scroll(obj.optString("direction", "down"), obj.optString("reason"))
                "open_app" -> OpenApp(obj.getString("app"), obj.optString("reason"))
                "global" -> Global(obj.optString("key", "home"), obj.optString("reason"))
                "wait" -> Wait(obj.optLong("ms", 600L).coerceIn(100L, 5000L), obj.optString("reason"))
                "ask_user" -> AskUser(obj.optString("question", "Need your input."))
                "done" -> Done(obj.optString("summary", "Done."))
                else -> error("Unknown action: ${obj.optString("action")}")
            }
        }

        fun listToJsonArray(actions: List<AgentAction>): String {
            val arr = JSONArray()
            actions.forEach { arr.put(it.toJson()) }
            return arr.toString()
        }
    }
}

data class IndexedElement(
    val id: Int,
    val role: String,
    val label: String,
    val pane: String,
    val cx: Int,
    val cy: Int,
    val clickable: Boolean,
    val scrollable: Boolean,
    val editable: Boolean,
    val password: Boolean,
)

data class PrunedScreenData(
    val packageName: String,
    val compactText: String,
    val elements: List<IndexedElement>,
    val elementsJson: String,
    val rawNodeCount: Int,
    val keptNodeCount: Int,
    val estimatedTokens: Int,
    val hasPasswordField: Boolean,
    val screenHash: String,
    val ambiguousVisualUi: Boolean,
) {
    companion object {
        fun fromJson(raw: String): Result<PrunedScreenData> = runCatching {
            val obj = JSONObject(raw)
            if (obj.has("error")) error(obj.optString("error"))
            val arr = obj.optJSONArray("elements") ?: JSONArray()
            val list = ArrayList<IndexedElement>(arr.length())
            for (i in 0 until arr.length()) {
                val e = arr.getJSONObject(i)
                list.add(
                    IndexedElement(
                        id = e.getInt("id"),
                        role = e.optString("role"),
                        label = e.optString("label"),
                        pane = e.optString("pane"),
                        cx = e.getInt("cx"),
                        cy = e.getInt("cy"),
                        clickable = e.optBoolean("clickable"),
                        scrollable = e.optBoolean("scrollable"),
                        editable = e.optBoolean("editable"),
                        password = e.optBoolean("password"),
                    )
                )
            }
            PrunedScreenData(
                packageName = obj.optString("package_name"),
                compactText = obj.optString("compact_text"),
                elements = list,
                elementsJson = arr.toString(),
                rawNodeCount = obj.optInt("raw_node_count"),
                keptNodeCount = obj.optInt("kept_node_count"),
                estimatedTokens = obj.optInt("estimated_tokens"),
                hasPasswordField = obj.optBoolean("has_password_field"),
                screenHash = obj.optString("screen_hash"),
                ambiguousVisualUi = obj.optBoolean("ambiguous_visual_ui"),
            )
        }
    }
}

enum class RiskLevel { SAFE, CONFIRM, BLOCK }

data class SafetyVerdict(
    val level: RiskLevel,
    val reason: String,
    val targetLabel: String,
) {
    companion object {
        fun fromJson(raw: String): SafetyVerdict {
            val obj = runCatching { JSONObject(raw) }.getOrNull()
                ?: return SafetyVerdict(RiskLevel.CONFIRM, "Could not verify action safety.", "")
            val lvl = when (obj.optString("level")) {
                "safe" -> RiskLevel.SAFE
                "block" -> RiskLevel.BLOCK
                else -> RiskLevel.CONFIRM
            }
            return SafetyVerdict(
                level = lvl,
                reason = obj.optString("reason"),
                targetLabel = obj.optString("target_label"),
            )
        }
    }
}
