package dev.tether.app.data

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonClassDiscriminator

// Mirrors bridge/src/types.ts.

@OptIn(ExperimentalSerializationApi::class)
val BridgeJson = Json {
    ignoreUnknownKeys = true
    explicitNulls = false
    coerceInputValues = true
}

@Serializable
enum class SessionState {
    @SerialName("running") Running,
    @SerialName("needs_you") NeedsYou,
    @SerialName("idle") Idle,
}

@Serializable
data class SessionSummary(
    val id: String,
    val title: String,
    val project: String,
    val cwd: String? = null,
    val branch: String? = null,
    val updatedAt: Long,
    val state: SessionState = SessionState.Idle,
    /** "interactive" or "background" while another program on the computer has it open. */
    val openIn: String? = null,
)

@OptIn(ExperimentalSerializationApi::class)
@Serializable
@JsonClassDiscriminator("kind")
sealed interface Item {
    val id: String
    val ts: Long

    @Serializable
    @SerialName("user")
    data class User(override val id: String, override val ts: Long, val text: String) : Item

    @Serializable
    @SerialName("assistant")
    data class Assistant(override val id: String, override val ts: Long, val text: String) : Item

    @Serializable
    @SerialName("thinking")
    data class Thinking(override val id: String, override val ts: Long, val text: String) : Item

    @Serializable
    @SerialName("notice")
    data class Notice(
        override val id: String,
        override val ts: Long,
        val text: String,
        val tone: String = "info",
    ) : Item

    @Serializable
    @SerialName("tool")
    data class Tool(
        override val id: String,
        override val ts: Long,
        val name: String,
        val title: String,
        val input: String = "",
        val output: String = "",
        val status: String = "ok",
    ) : Item
}

@Serializable
data class QuestionOption(val label: String, val description: String = "")

@Serializable
data class Question(
    val question: String,
    val header: String = "",
    val multiSelect: Boolean = false,
    val options: List<QuestionOption> = emptyList(),
)

@Serializable
data class PendingRequest(
    val id: String,
    /** "permission", "question" or "plan". */
    val kind: String,
    val tool: String,
    val title: String,
    val reason: String? = null,
    val detail: String = "",
    val alwaysLabel: String? = null,
    val questions: List<Question> = emptyList(),
)

@Serializable
data class SessionDetail(
    val session: SessionSummary,
    val items: List<Item>,
    val hasMore: Boolean = false,
    val pending: List<PendingRequest> = emptyList(),
    val partial: String = "",
    val mode: String? = null,
    val model: String? = null,
)

@Serializable
data class Project(val cwd: String, val name: String)

@Serializable
data class BridgeStatus(val name: String, val hosts: List<String> = emptyList())

@Serializable
sealed interface BridgeEvent {
    @Serializable
    @SerialName("sessions_changed")
    data object SessionsChanged : BridgeEvent

    @Serializable
    @SerialName("watching")
    data class Watching(val sessionId: String? = null) : BridgeEvent

    @Serializable
    @SerialName("session")
    data class Session(
        val sessionId: String,
        val state: SessionState,
        val mode: String? = null,
        val model: String? = null,
    ) : BridgeEvent

    @Serializable
    @SerialName("items")
    data class Items(val sessionId: String, val items: List<Item>) : BridgeEvent

    @Serializable
    @SerialName("partial")
    data class Partial(val sessionId: String, val offset: Int, val text: String) : BridgeEvent

    @Serializable
    @SerialName("pending")
    data class Pending(val sessionId: String, val pending: List<PendingRequest>) : BridgeEvent

    @Serializable
    @SerialName("attention")
    data class Attention(
        val sessionId: String,
        /** "needs_you", "finished" or "failed". */
        val reason: String,
        val title: String,
        val body: String,
    ) : BridgeEvent
}

/** Permission modes, in the words the app uses for them. */
enum class Mode(val wire: String, val label: String, val hint: String) {
    Ask("default", "Ask first", "Asks before edits and commands"),
    Edits("acceptEdits", "Accept edits", "Edits files freely, asks before commands"),
    Plan("plan", "Plan only", "Reads and proposes, changes nothing"),
    Auto("auto", "Auto", "Runs on its own, with a safety check on each action"),
    ;

    companion object {
        fun labelFor(wire: String): String = entries.find { it.wire == wire }?.label ?: when (wire) {
            "bypassPermissions" -> "No checks"
            "dontAsk" -> "Never ask"
            else -> wire
        }
    }
}
