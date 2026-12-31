package dev.tether.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import dev.tether.app.data.BridgeException
import dev.tether.app.data.PendingRequest
import dev.tether.app.data.Question
import dev.tether.app.data.SessionState
import dev.tether.app.data.readable
import kotlinx.coroutines.launch

/** What Claude is waiting for: leave to act, a verdict on a plan, or answers. */
@Composable
fun RequestCard(
    request: PendingRequest,
    waiting: Int,
    onAllow: suspend (always: Boolean) -> Result<Unit>,
    onDeny: suspend (note: String) -> Result<Unit>,
    onAnswer: suspend (Map<String, String>) -> Result<Unit>,
) {
    val scope = rememberCoroutineScope()
    var busy by remember(request.id) { mutableStateOf(false) }
    var problem by remember(request.id) { mutableStateOf<String?>(null) }
    var noting by remember(request.id) { mutableStateOf(false) }
    var note by remember(request.id) { mutableStateOf("") }
    val answers = remember(request.id) { mutableStateMapOf<String, String>() }

    fun act(block: suspend () -> Result<Unit>) {
        if (busy) return
        scope.launch {
            busy = true
            problem = null
            block().onFailure {
                // Someone answered it already; the card goes away by itself.
                if ((it as? BridgeException)?.code != "already_answered") problem = it.readable()
                busy = false
            }
        }
    }

    val screenHeight = with(LocalDensity.current) { LocalWindowInfo.current.containerSize.height.toDp() }
    Surface(
        Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, top = 12.dp),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.tertiaryContainer,
        contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
    ) {
        Column(Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Knot(SessionState.NeedsYou)
                Text(
                    when (request.kind) {
                        "question" -> "Claude has a question"
                        "plan" -> "Claude has a plan"
                        else -> "Allow ${request.tool}?"
                    },
                    Modifier.weight(1f),
                    style = MaterialTheme.typography.titleMedium,
                )
                if (waiting > 0) Text("$waiting more", style = MaterialTheme.typography.bodySmall)
            }
            Column(
                Modifier.padding(top = 10.dp).heightIn(max = screenHeight * 0.38f).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                when (request.kind) {
                    "question" -> request.questions.forEach { q -> QuestionFields(q) { answers[q.question] = it } }
                    "plan" -> Markdown(request.detail)
                    else -> {
                        if (request.title != request.tool) Text(request.title, style = MaterialTheme.typography.bodyMedium)
                        if (request.detail.isNotBlank()) CodeBox(request.detail)
                        request.reason?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                    }
                }
                if (noting) {
                    OutlinedTextField(note, { note = it }, Modifier.fillMaxWidth(), label = { Text("What should Claude do instead?") }, maxLines = 4)
                }
            }
            problem?.let { Text(it, Modifier.padding(top = 8.dp), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium) }

            Row(Modifier.padding(top = 14.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                val half = Modifier.weight(1f).height(48.dp)
                if (request.kind == "question") {
                    val complete = request.questions.all { !answers[it.question].isNullOrBlank() }
                    OutlinedButton({ act { onDeny("I'd rather not answer that. Use your judgment.") } }, half, enabled = !busy) { Text("Skip") }
                    Button({ act { onAnswer(answers.toMap()) } }, half, enabled = !busy && complete) { Text("Send") }
                } else {
                    OutlinedButton({ act { onDeny(note) } }, half, enabled = !busy) {
                        Text(if (request.kind == "plan") "Keep planning" else "Deny")
                    }
                    Button({ act { onAllow(false) } }, half, enabled = !busy) {
                        Text(if (request.kind == "plan") "Approve" else "Allow once")
                    }
                }
            }
            if (request.kind != "question") {
                if (!noting) TextButton({ noting = true }, enabled = !busy) { Text("Add a note to the refusal") }
                request.alwaysLabel?.let { grants ->
                    TextButton({ act { onAllow(true) } }, Modifier.fillMaxWidth(), enabled = !busy, shape = RoundedCornerShape(12.dp)) {
                        Column(Modifier.fillMaxWidth()) {
                            Text("Always allow")
                            grants.lines().forEach {
                                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onTertiaryContainer)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun QuestionFields(question: Question, onAnswer: (String) -> Unit) {
    var picked by remember(question) { mutableStateOf(emptySet<String>()) }
    var other by remember(question) { mutableStateOf("") }

    fun report() = onAnswer((question.options.map { it.label }.filter { it in picked } + listOf(other.trim()).filter { it.isNotEmpty() }).joinToString(", "))

    Column {
        Text(question.question, style = MaterialTheme.typography.bodyLarge)
        question.options.forEach { option ->
            val on = option.label in picked
            Row(
                Modifier
                    .fillMaxWidth()
                    .toggleable(on, role = if (question.multiSelect) Role.Checkbox else Role.RadioButton) {
                        picked = when {
                            question.multiSelect && on -> picked - option.label
                            question.multiSelect -> picked + option.label
                            else -> setOf(option.label)
                        }
                        if (!question.multiSelect) other = ""
                        report()
                    }
                    .padding(vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (question.multiSelect) Checkbox(on, null, Modifier.size(24.dp)) else RadioButton(on, null, Modifier.size(24.dp))
                Column {
                    Text(option.label, style = MaterialTheme.typography.titleSmall)
                    if (option.description.isNotBlank() && option.description != option.label) Text(option.description, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
        OutlinedTextField(
            value = other,
            onValueChange = {
                other = it
                if (!question.multiSelect && it.isNotBlank()) picked = emptySet()
                report()
            },
            label = { Text("Something else") },
            modifier = Modifier.fillMaxWidth(),
            maxLines = 3,
        )
    }
}
