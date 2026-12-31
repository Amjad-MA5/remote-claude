package dev.tether.app.ui

import android.text.format.DateUtils
import androidx.annotation.DrawableRes
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.tether.app.data.SessionState

/** Shows at a glance whether a session is working, waiting for the user, or at rest. */
@Composable
fun Knot(state: SessionState, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    val label = when (state) {
        SessionState.Running -> "Working"
        SessionState.NeedsYou -> "Needs you"
        SessionState.Idle -> "Not running"
    }
    val pulse = if (state == SessionState.Running) {
        rememberInfiniteTransition(label = "pulse").animateFloat(
            initialValue = 0.15f,
            targetValue = 0.6f,
            animationSpec = infiniteRepeatable(tween(900), RepeatMode.Reverse),
            label = "pulse",
        )
    } else {
        null
    }
    Canvas(modifier.size(16.dp).semantics { contentDescription = label }) {
        when (state) {
            SessionState.Running -> {
                drawCircle(colors.primary, radius = 7.dp.toPx(), alpha = pulse?.value ?: 0f)
                drawCircle(colors.primary, radius = 4.dp.toPx())
            }

            SessionState.NeedsYou -> drawCircle(colors.tertiary, radius = 5.dp.toPx(), style = Stroke(3.5.dp.toPx()))
            SessionState.Idle -> drawCircle(colors.outline, radius = 3.5.dp.toPx(), style = Stroke(1.5.dp.toPx()))
        }
    }
}

@Composable
fun ActionIcon(@DrawableRes icon: Int, label: String, onClick: () -> Unit) {
    IconButton(onClick) { Icon(painterResource(icon), contentDescription = label) }
}

fun ago(time: Long, now: Long = System.currentTimeMillis()): String =
    if (now - time < DateUtils.MINUTE_IN_MILLIS) {
        "Now"
    } else {
        DateUtils.getRelativeTimeSpanString(time, now, DateUtils.MINUTE_IN_MILLIS, DateUtils.FORMAT_ABBREV_RELATIVE).toString()
    }
