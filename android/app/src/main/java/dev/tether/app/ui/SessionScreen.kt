package dev.tether.app.ui

import android.content.ClipData
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SmallFloatingActionButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.tether.app.R
import dev.tether.app.data.BridgeException
import dev.tether.app.data.Item
import dev.tether.app.data.Link
import dev.tether.app.data.Mode
import dev.tether.app.data.OpenSession
import dev.tether.app.data.SessionState
import dev.tether.app.data.Store
import dev.tether.app.data.readable
import dev.tether.app.tether
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SessionScreen(store: Store, id: String, onBack: () -> Unit, onMoved: (String) -> Unit) {
    val notifier = LocalContext.current.tether.notifier
    DisposableEffect(id) {
        store.openSession(id)
        onDispose { store.closeSession(id) }
    }
    // Also when coming back to a session that was left on screen.
    LifecycleStartEffect(id) {
        notifier.clear(id)
        onStopOrDispose {}
    }
    val current by store.open.collectAsStateWithLifecycle()
    val open = current?.takeIf { it.id == id } ?: OpenSession(id)
    val link by store.link.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var draft by rememberSaveable(id) { mutableStateOf("") }
    var sending by remember(id) { mutableStateOf(false) }
    var problem by remember(id) { mutableStateOf<String?>(null) }
    /** Set when the computer has the session open and the user must choose how to go on. */
    var conflict by remember(id) { mutableStateOf<String?>(null) }

    fun send(strategy: String? = null) {
        val text = draft
        if (text.isBlank() || sending) return
        scope.launch {
            sending = true
            problem = null
            store.send(id, text, strategy)
                .onSuccess { target ->
                    draft = ""
                    if (target != id) onMoved(target)
                }
                .onFailure { e ->
                    if (e is BridgeException && e.code in setOf("open_elsewhere", "busy_elsewhere")) conflict = e.code else problem = e.readable()
                }
            sending = false
        }
    }

    fun act(block: suspend () -> Result<Unit>) {
        scope.launch {
            problem = null
            block().onFailure { problem = it.readable() }
        }
    }

    Scaffold(
        topBar = { SessionBar(open, onBack) },
        bottomBar = {
            Surface(color = MaterialTheme.colorScheme.surfaceContainerLow) {
                Column(Modifier.navigationBarsPadding().imePadding()) {
                    open.pending.firstOrNull()?.let { request ->
                        RequestCard(
                            request = request,
                            waiting = open.pending.size - 1,
                            onAllow = { always -> store.allow(id, request.id, always) },
                            onDeny = { note -> store.deny(id, request.id, note) },
                            onAnswer = { answers -> store.answer(id, request.id, answers) },
                        )
                    }
                    val note = elsewhereNote(open)
                    if (note != null) {
                        Text(
                            note,
                            Modifier.padding(start = 20.dp, end = 20.dp, top = 12.dp),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    problem?.let {
                        Text(
                            it,
                            Modifier.padding(start = 20.dp, end = 20.dp, top = 12.dp),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                    Composer(
                        draft = draft,
                        onDraft = { draft = it },
                        enabled = link is Link.Online && !open.loading,
                        sending = sending,
                        // A session that runs in another window can't be stopped from here.
                        canStop = open.mode != null && open.session?.state != SessionState.Idle,
                        mode = open.mode,
                        onMode = { act { store.setMode(id, it) } },
                        onSend = { send() },
                        onStop = { act { store.interrupt(id) } },
                    )
                }
            }
        },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            LinkBanner(link, store)
            Transcript(open, store)
        }
    }

    conflict?.let { code ->
        ConflictDialog(
            canTakeOver = code == "open_elsewhere",
            onChoose = { strategy ->
                conflict = null
                send(strategy)
            },
            onDismiss = { conflict = null },
        )
    }
}

private fun elsewhereNote(open: OpenSession): String? {
    val session = open.session ?: return null
    if (session.openIn == null || open.mode != null) return null
    return when (session.state) {
        SessionState.NeedsYou -> "Waiting for an answer on your computer. It can only be given there."
        SessionState.Running -> "Working in another window on your computer. You can follow along here."
        SessionState.Idle -> "Open in another window on your computer."
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SessionBar(open: OpenSession, onBack: () -> Unit) {
    var menu by remember { mutableStateOf(false) }
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    TopAppBar(
        navigationIcon = { ActionIcon(R.drawable.ic_back, "Back", onBack) },
        title = {
            val session = open.session
            Column {
                Text(
                    session?.title ?: "Session",
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (session != null) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (session.state != SessionState.Idle) Knot(session.state, Modifier.size(12.dp))
                        Text(
                            listOfNotNull(session.project, session.branch).joinToString(" · "),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        },
        actions = {
            Box {
                ActionIcon(R.drawable.ic_more, "More") { menu = true }
                DropdownMenu(menu, { menu = false }) {
                    DropdownMenuItem(
                        text = { Text("Copy command to resume on computer") },
                        onClick = {
                            menu = false
                            val command = "claude --resume ${open.id}"
                            scope.launch { clipboard.setClipEntry(ClipEntry(ClipData.newPlainText("Resume command", command))) }
                        },
                    )
                }
            }
        },
    )
}

@Composable
private fun Transcript(open: OpenSession, store: Store) {
    val list = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val away by remember { derivedStateOf { list.firstVisibleItemIndex > 3 } }
    val items = remember(open.items) { open.items.asReversed() }

    Box(Modifier.fillMaxSize()) {
        if (open.items.isEmpty()) {
            Box(Modifier.fillMaxSize().padding(32.dp), Alignment.Center) {
                when {
                    open.error != null -> Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(open.error, textAlign = TextAlign.Center)
                        TextButton(onClick = store::reload) { Text("Try again") }
                    }

                    open.loading -> CircularProgressIndicator()
                }
            }
        }
        LazyColumn(
            Modifier.fillMaxSize(),
            state = list,
            reverseLayout = true,
            contentPadding = PaddingValues(horizontal = 20.dp, vertical = 12.dp),
        ) {
            // Always present, so a list resting at the bottom stays there as messages arrive.
            item(key = "tail") {
                Column(Modifier.fillMaxWidth().padding(top = 14.dp)) {
                    if (open.partial.isNotBlank()) {
                        Markdown(open.partial)
                    } else if (open.session?.state == SessionState.Running) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Knot(SessionState.Running)
                            Text("Working", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
            itemsIndexed(items, key = { _, item -> item.id }) { index, item ->
                val above = items.getOrNull(index + 1)
                val below = items.getOrNull(index - 1)
                when (item) {
                    is Item.Tool -> ToolStep(item, first = above !is Item.Tool, last = below !is Item.Tool)
                    is Item.User -> UserMessage(item.text)
                    is Item.Assistant -> SelectionContainer(Modifier.padding(top = 14.dp)) { Markdown(item.text) }
                    is Item.Thinking -> Text(
                        item.text,
                        Modifier.padding(top = 14.dp),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )

                    is Item.Notice -> Text(
                        item.text,
                        Modifier.fillMaxWidth().padding(top = 14.dp),
                        style = MaterialTheme.typography.bodySmall,
                        color = if (item.tone == "error") MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            if (open.hasMore) {
                item(key = "earlier") {
                    TextButton(onClick = store::loadEarlier, enabled = !open.loading) {
                        Text(if (open.loading) "Loading" else "Show earlier messages")
                    }
                }
            }
        }
        if (away) {
            SmallFloatingActionButton(
                onClick = { scope.launch { list.animateScrollToItem(0) } },
                modifier = Modifier.align(Alignment.BottomEnd).padding(16.dp),
                containerColor = MaterialTheme.colorScheme.secondaryContainer,
            ) { Icon(painterResource(R.drawable.ic_expand), contentDescription = "Jump to latest") }
        }
    }
}

@Composable
private fun UserMessage(text: String) {
    Box(Modifier.fillMaxWidth().padding(top = 18.dp, start = 40.dp), Alignment.CenterEnd) {
        SelectionContainer {
            Text(
                text,
                Modifier
                    .clip(RoundedCornerShape(16.dp, 16.dp, 4.dp, 16.dp))
                    .background(MaterialTheme.colorScheme.primaryContainer)
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                color = MaterialTheme.colorScheme.onPrimaryContainer,
                style = MaterialTheme.typography.bodyLarge,
            )
        }
    }
}

/** One thing Claude did. Steps in a row hang on the same line; tap one for its input and output. */
@Composable
private fun ToolStep(tool: Item.Tool, first: Boolean, last: Boolean) {
    var expanded by rememberSaveable(tool.id) { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    val status = when (tool.status) {
        "running" -> "Running"
        "error" -> "Failed"
        else -> "Done"
    }
    Column(
        Modifier
            .fillMaxWidth()
            .padding(top = if (first) 10.dp else 0.dp)
            .drawBehind {
                val x = 7.dp.toPx()
                val y = 19.dp.toPx()
                val gap = 5.dp.toPx()
                if (!first) drawLine(colors.outlineVariant, Offset(x, 0f), Offset(x, y - gap), 1.5.dp.toPx())
                if (!last) drawLine(colors.outlineVariant, Offset(x, y + gap), Offset(x, size.height), 1.5.dp.toPx())
                when (tool.status) {
                    "running" -> drawCircle(colors.primary, 4.dp.toPx(), Offset(x, y))
                    "error" -> drawCircle(colors.error, 3.5.dp.toPx(), Offset(x, y), style = Stroke(2.dp.toPx()))
                    else -> drawCircle(colors.outline, 3.dp.toPx(), Offset(x, y), style = Stroke(1.5.dp.toPx()))
                }
            }
            .clickable(onClickLabel = if (expanded) "Hide details" else "Show details") { expanded = !expanded }
            .semantics { stateDescription = status }
            .padding(start = 26.dp)
            .animateContentSize(),
    ) {
        Text(
            tool.title,
            Modifier.padding(vertical = 9.dp),
            style = MaterialTheme.typography.bodyMedium,
            color = if (tool.status == "error") colors.error else colors.onSurfaceVariant,
            maxLines = if (expanded) Int.MAX_VALUE else 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (expanded) {
            SelectionContainer {
                Column(Modifier.padding(bottom = 10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (tool.input.isNotBlank()) CodeBox(tool.input)
                    if (tool.output.isNotBlank()) CodeBox(tool.output, color = if (tool.status == "error") colors.error else colors.onSurfaceVariant)
                }
            }
        }
    }
}

@Composable
private fun Composer(
    draft: String,
    onDraft: (String) -> Unit,
    enabled: Boolean,
    sending: Boolean,
    canStop: Boolean,
    mode: String?,
    onMode: (Mode) -> Unit,
    onSend: () -> Unit,
    onStop: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Column(Modifier.padding(12.dp)) {
        Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            BasicTextField(
                value = draft,
                onValueChange = onDraft,
                enabled = !sending,
                modifier = Modifier.weight(1f),
                textStyle = MaterialTheme.typography.bodyLarge.copy(color = colors.onSurface),
                cursorBrush = SolidColor(colors.primary),
                keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
                maxLines = 6,
                decorationBox = { field ->
                    Box(
                        Modifier
                            .clip(RoundedCornerShape(24.dp))
                            .background(colors.surfaceContainerHighest.copy(alpha = 0.7f))
                            .heightIn(min = 48.dp)
                            .padding(horizontal = 18.dp, vertical = 12.dp),
                        Alignment.CenterStart,
                    ) {
                        if (draft.isEmpty()) {
                            Text(
                                if (canStop) "Add to this turn" else "Send a prompt",
                                style = MaterialTheme.typography.bodyLarge,
                                color = colors.onSurfaceVariant,
                            )
                        }
                        field()
                    }
                },
            )
            if (canStop) {
                FilledTonalIconButton(onStop, Modifier.size(48.dp)) { Icon(painterResource(R.drawable.ic_stop), "Stop") }
            }
            if (!canStop || draft.isNotBlank()) {
                FilledIconButton(onSend, Modifier.size(48.dp), enabled = enabled && !sending && draft.isNotBlank()) {
                    if (sending) {
                        CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                    } else {
                        Icon(painterResource(R.drawable.ic_send), "Send")
                    }
                }
            }
        }
        if (mode != null) ModePicker(Mode.labelFor(mode), onMode, Modifier.padding(start = 6.dp))
    }
}

@Composable
fun ModePicker(label: String, onPick: (Mode) -> Unit, modifier: Modifier = Modifier) {
    var menu by remember { mutableStateOf(false) }
    Box(modifier) {
        TextButton(onClick = { menu = true }) {
            Text(label, style = MaterialTheme.typography.labelMedium)
            Icon(painterResource(R.drawable.ic_expand), contentDescription = null, Modifier.size(16.dp))
        }
        DropdownMenu(menu, { menu = false }) {
            Mode.entries.forEach { mode ->
                DropdownMenuItem(
                    text = {
                        Column(Modifier.padding(vertical = 6.dp).widthIn(max = 280.dp)) {
                            Text(mode.label, style = MaterialTheme.typography.titleSmall)
                            Text(mode.hint, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    },
                    onClick = {
                        menu = false
                        onPick(mode)
                    },
                )
            }
        }
    }
}

@Composable
private fun ConflictDialog(canTakeOver: Boolean, onChoose: (String) -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                if (canTakeOver) "This session is open on your computer" else "This session is busy on your computer",
                style = MaterialTheme.typography.titleLarge,
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Choice("Continue in a copy", "Starts a new session with the same history. The window on your computer is left alone.") { onChoose("copy") }
                if (canTakeOver) {
                    Choice(
                        "Continue here",
                        "Adds to this session. Reopen it on your computer before typing there again, or messages can go missing.",
                    ) { onChoose("takeover") }
                }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun Choice(title: String, detail: String, onClick: () -> Unit) {
    Surface(onClick, shape = RoundedCornerShape(12.dp), color = MaterialTheme.colorScheme.secondaryContainer) {
        Column(Modifier.fillMaxWidth().padding(14.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
