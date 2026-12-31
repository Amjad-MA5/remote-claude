package dev.tether.app.ui

import android.text.format.DateUtils
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.tether.app.R
import dev.tether.app.data.Link
import dev.tether.app.data.SessionState
import dev.tether.app.data.SessionSummary
import dev.tether.app.data.Store
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SessionsScreen(store: Store, onOpen: (String) -> Unit, onNew: () -> Unit, onSettings: () -> Unit) {
    val sessions by store.sessions.collectAsStateWithLifecycle()
    val pairing by store.pairing.collectAsStateWithLifecycle()
    val link by store.link.collectAsStateWithLifecycle()
    var project by rememberSaveable { mutableStateOf<String?>(null) }
    var refreshing by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(pairing?.name ?: "Sessions", style = MaterialTheme.typography.titleLarge) },
                actions = { ActionIcon(R.drawable.ic_settings, "Settings", onSettings) },
            )
        },
        floatingActionButton = {
            if (link is Link.Online) {
                ExtendedFloatingActionButton(
                    onClick = onNew,
                    // This button hides its text from screen readers, so the icon has to speak for it.
                    icon = { Icon(painterResource(R.drawable.ic_add), contentDescription = "New session") },
                    text = { Text("New session") },
                    containerColor = MaterialTheme.colorScheme.primary,
                    contentColor = MaterialTheme.colorScheme.onPrimary,
                )
            }
        },
    ) { padding ->
        Column(Modifier.padding(top = padding.calculateTopPadding())) {
            LinkBanner(link, store)
            val list = sessions
            if (list == null) {
                Box(Modifier.fillMaxSize(), Alignment.Center) { if (link !is Link.Offline) CircularProgressIndicator() }
                return@Column
            }
            val projects = remember(list) { list.map { it.project }.distinct() }
            val shown = remember(list, project) { sections(list.filter { project == null || project !in projects || it.project == project }) }
            PullToRefreshBox(
                isRefreshing = refreshing,
                onRefresh = {
                    scope.launch {
                        refreshing = true
                        store.refresh().join()
                        refreshing = false
                    }
                },
                modifier = Modifier.fillMaxSize(),
            ) {
                LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = padding.calculateBottomPadding() + 96.dp)) {
                    if (projects.size > 1) {
                        item(key = "projects") {
                            LazyRow(contentPadding = PaddingValues(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                item { FilterChip(project == null, { project = null }, { Text("All") }) }
                                items(projects) { FilterChip(project == it, { project = if (project == it) null else it }, { Text(it) }) }
                            }
                        }
                    }
                    if (list.isEmpty()) {
                        item(key = "empty") {
                            Text(
                                "No sessions on this computer yet. Start one with New session.",
                                Modifier.fillMaxWidth().padding(32.dp),
                                textAlign = TextAlign.Center,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    shown.forEach { (title, rows) ->
                        item(key = "section $title") {
                            Text(
                                title,
                                Modifier.padding(start = 20.dp, top = 24.dp, bottom = 4.dp),
                                style = MaterialTheme.typography.titleSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        items(rows, key = { it.id }) { SessionRow(it) { onOpen(it.id) } }
                    }
                }
            }
        }
    }
}

private fun sections(sessions: List<SessionSummary>): List<Pair<String, List<SessionSummary>>> =
    sessions.groupBy {
        when {
            it.state == SessionState.NeedsYou -> "Needs you"
            it.state == SessionState.Running -> "Working"
            DateUtils.isToday(it.updatedAt) -> "Today"
            DateUtils.isToday(it.updatedAt + DateUtils.DAY_IN_MILLIS) -> "Yesterday"
            else -> "Earlier"
        }
    }.toList().sortedBy { (title) -> listOf("Needs you", "Working", "Today", "Yesterday", "Earlier").indexOf(title) }

@Composable
private fun SessionRow(session: SessionSummary, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).padding(start = 18.dp, end = 20.dp, top = 12.dp, bottom = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Knot(session.state, Modifier.padding(top = 3.dp))
        Column(Modifier.weight(1f)) {
            Text(session.title, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(
                listOfNotNull(session.project, "open on computer".takeIf { session.openIn != null }).joinToString(" · "),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Text(
            ago(session.updatedAt),
            Modifier.padding(top = 3.dp),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** Says why nothing is moving, and offers the way out. */
@Composable
fun LinkBanner(link: Link, store: Store) {
    if (link !is Link.Offline) return
    Surface(color = MaterialTheme.colorScheme.surfaceContainerHighest) {
        Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(link.message, Modifier.weight(1f).padding(vertical = 12.dp), style = MaterialTheme.typography.bodyMedium)
            if (link.unpaired) {
                TextButton(onClick = store::unpair) { Text("Pair again") }
            } else {
                TextButton(onClick = store::retry) { Text("Try again") }
            }
        }
    }
}
