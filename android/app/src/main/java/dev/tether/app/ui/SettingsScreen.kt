package dev.tether.app.ui

import android.Manifest
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.tether.app.R
import dev.tether.app.data.Link
import dev.tether.app.data.Store
import dev.tether.app.notify.WatchService

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(store: Store, onBack: () -> Unit) {
    val context = LocalContext.current
    val pairing by store.pairing.collectAsStateWithLifecycle()
    val link by store.link.collectAsStateWithLifecycle()
    val notify by store.notify.collectAsStateWithLifecycle()
    var blocked by remember { mutableStateOf(false) }
    var confirming by remember { mutableStateOf(false) }

    fun turnOn() {
        blocked = !NotificationManagerCompat.from(context).areNotificationsEnabled()
        if (blocked) return
        store.setNotify(true)
        WatchService.start(context)
    }

    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { turnOn() }

    Scaffold(
        topBar = {
            TopAppBar(
                navigationIcon = { ActionIcon(R.drawable.ic_back, "Back", onBack) },
                title = { Text("Settings", style = MaterialTheme.typography.titleLarge) },
            )
        },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(horizontal = 20.dp)) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .toggleable(notify, role = Role.Switch) { on ->
                        when {
                            !on -> store.setNotify(false)
                            Build.VERSION.SDK_INT >= 33 -> permission.launch(Manifest.permission.POST_NOTIFICATIONS)
                            else -> turnOn()
                        }
                    }
                    .padding(vertical = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f).padding(end = 16.dp)) {
                    Text("Notifications", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "Tells you when a session needs an answer or finishes. Keeps a connection open in the background, which uses some battery.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(notify, null)
            }
            if (blocked) {
                Text(
                    "Notifications are turned off for Tether in Android's settings.",
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodyMedium,
                )
                TextButton({
                    context.startActivity(
                        Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName),
                    )
                }) { Text("Open Android settings") }
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

            pairing?.let {
                Column(Modifier.padding(vertical = 16.dp)) {
                    Text(it.name, style = MaterialTheme.typography.titleMedium)
                    Text(
                        when (val now = link) {
                            Link.Online -> "Connected"
                            Link.Connecting -> "Connecting"
                            is Link.Offline -> now.message
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        "Addresses: ${it.hosts.joinToString(", ")}",
                        Modifier.padding(top = 4.dp),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                TextButton({ confirming = true }, contentPadding = PaddingValues(0.dp)) { Text("Disconnect this computer", color = MaterialTheme.colorScheme.error) }
            }
        }
    }

    if (confirming) {
        AlertDialog(
            onDismissRequest = { confirming = false },
            title = { Text("Disconnect this computer?", style = MaterialTheme.typography.titleLarge) },
            text = { Text("Your sessions stay on the computer. To connect again, run npm run pair there and scan the code.") },
            confirmButton = { TextButton(store::unpair) { Text("Disconnect") } },
            dismissButton = { TextButton({ confirming = false }) { Text("Cancel") } },
        )
    }
}
