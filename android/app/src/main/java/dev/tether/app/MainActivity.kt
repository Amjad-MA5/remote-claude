package dev.tether.app

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.tether.app.data.Store
import dev.tether.app.notify.WatchService
import dev.tether.app.ui.NewSessionScreen
import dev.tether.app.ui.PairScreen
import dev.tether.app.ui.SessionScreen
import dev.tether.app.ui.SessionsScreen
import dev.tether.app.ui.SettingsScreen
import dev.tether.app.ui.TetherTheme

class MainActivity : ComponentActivity() {
    /** A session to show, from a tapped notification. */
    private var requested by mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (savedInstanceState == null) requested = intent.getStringExtra(EXTRA_SESSION)
        setContent {
            TetherTheme {
                Surface(Modifier.fillMaxSize()) { Root(tether.store, requested) { requested = null } }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        intent.getStringExtra(EXTRA_SESSION)?.let { requested = it }
    }

    override fun onStart() {
        super.onStart()
        val store = tether.store
        store.acquire(Store.UI)
        if (store.notify.value && store.pairing.value != null) WatchService.start(this)
    }

    override fun onStop() {
        super.onStop()
        tether.store.release(Store.UI)
    }

    companion object {
        const val EXTRA_SESSION = "session"
    }
}

private const val SESSIONS = "sessions"
private const val NEW = "new"
private const val SETTINGS = "settings"

/** Screens are at most two deep, so the "back stack" is just the one on top of the list. Session ids stand for themselves. */
@Composable
private fun Root(store: Store, requested: String?, onHandled: () -> Unit) {
    val pairing by store.pairing.collectAsStateWithLifecycle()
    var screen by rememberSaveable { mutableStateOf(SESSIONS) }
    val states = rememberSaveableStateHolder()

    LaunchedEffect(requested) {
        if (requested != null) {
            screen = requested
            onHandled()
        }
    }

    if (pairing == null) {
        LaunchedEffect(Unit) { screen = SESSIONS }
        PairScreen(store)
        return
    }

    val back = { screen = SESSIONS }
    BackHandler(screen != SESSIONS, back)
    key(screen) {
        states.SaveableStateProvider(screen) {
            when (val now = screen) {
                SESSIONS -> SessionsScreen(store, onOpen = { screen = it }, onNew = { screen = NEW }, onSettings = { screen = SETTINGS })
                NEW -> NewSessionScreen(store, back) {
                    states.removeState(NEW)
                    screen = it
                }

                SETTINGS -> SettingsScreen(store, back)
                else -> SessionScreen(store, now, back) { screen = it }
            }
        }
    }
}
