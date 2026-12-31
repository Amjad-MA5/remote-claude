package dev.tether.app.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.tether.app.R
import dev.tether.app.data.Mode
import dev.tether.app.data.Project
import dev.tether.app.data.Store
import dev.tether.app.data.readable
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NewSessionScreen(store: Store, onBack: () -> Unit, onCreated: (String) -> Unit) {
    val scope = rememberCoroutineScope()
    var projects by remember { mutableStateOf<List<Project>?>(null) }
    var attempt by remember { mutableIntStateOf(0) }
    var folder by rememberSaveable { mutableStateOf("") }
    var typing by rememberSaveable { mutableStateOf(false) }
    var showAll by rememberSaveable { mutableStateOf(false) }
    var prompt by rememberSaveable { mutableStateOf("") }
    var mode by rememberSaveable { mutableStateOf<Mode?>(null) }
    var busy by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(attempt) {
        problem = null
        store.projects()
            .onSuccess {
                projects = it
                if (folder.isEmpty()) folder = it.firstOrNull()?.cwd.orEmpty()
                if (it.isEmpty()) typing = true
            }
            .onFailure { problem = it.readable() }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                navigationIcon = { ActionIcon(R.drawable.ic_back, "Back", onBack) },
                title = { Text("New session", style = MaterialTheme.typography.titleLarge) },
            )
        },
    ) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).imePadding().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp),
        ) {
            OutlinedTextField(
                value = prompt,
                onValueChange = { prompt = it },
                label = { Text("What should Claude do?") },
                minLines = 4,
                keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
                modifier = Modifier.fillMaxWidth(),
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Permissions", style = MaterialTheme.typography.bodyMedium)
                ModePicker(mode?.label ?: "Your usual setting", { mode = it })
            }

            Text("Folder", Modifier.padding(top = 8.dp, bottom = 4.dp), style = MaterialTheme.typography.titleSmall)
            val list = projects
            if (list == null && problem == null) LinearProgressIndicator(Modifier.fillMaxWidth().padding(vertical = 16.dp))
            (if (showAll) list.orEmpty() else list.orEmpty().take(5)).forEach { project ->
                Row(
                    Modifier
                        .fillMaxWidth()
                        .selectable(!typing && folder == project.cwd, role = Role.RadioButton) {
                            typing = false
                            folder = project.cwd
                        }
                        .padding(vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RadioButton(!typing && folder == project.cwd, null)
                    Column(Modifier.padding(start = 12.dp)) {
                        Text(project.name, style = MaterialTheme.typography.titleMedium)
                        Text(
                            project.cwd,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.StartEllipsis,
                        )
                    }
                }
            }
            if (!showAll && list.orEmpty().size > 5) TextButton({ showAll = true }) { Text("Show all ${list.orEmpty().size} folders") }
            if (typing) {
                OutlinedTextField(
                    value = folder,
                    onValueChange = { folder = it },
                    label = { Text("Full path on your computer") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            } else if (list != null) {
                TextButton({
                    typing = true
                    folder = ""
                }) { Text("Use another folder") }
            }

            problem?.let {
                Text(it, Modifier.padding(top = 12.dp), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
                if (list == null) TextButton({ attempt++ }) { Text("Try again") }
            }
            Button(
                onClick = {
                    scope.launch {
                        busy = true
                        problem = null
                        store.create(folder.trim(), prompt, mode).onSuccess(onCreated).onFailure { problem = it.readable() }
                        busy = false
                    }
                },
                enabled = !busy && prompt.isNotBlank() && folder.isNotBlank(),
                modifier = Modifier.padding(vertical = 20.dp).fillMaxWidth().height(52.dp),
            ) {
                if (busy) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp) else Text("Start session")
            }
        }
    }
}
