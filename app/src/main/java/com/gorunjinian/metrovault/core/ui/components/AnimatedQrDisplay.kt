package com.gorunjinian.metrovault.core.ui.components

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.gorunjinian.metrovault.R
import com.gorunjinian.metrovault.core.qr.AnimatedQRResult
import kotlinx.coroutines.delay
import kotlin.time.Duration.Companion.milliseconds

/**
 * Single-frame or animated QR display with playback controls (pause, step back/forward) and a
 * frame counter. Frame advancement is self-contained and resets whenever [qrResult] changes;
 * emits its pieces as siblings, so the parent Column's spacing applies between them.
 */
@Composable
fun AnimatedQrDisplay(
    qrResult: AnimatedQRResult?,
    contentDescription: String,
    modifier: Modifier = Modifier
) {
    val playback = rememberQrPlayback(qrResult)

    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier
            .fillMaxWidth()
            .aspectRatio(1f)
    ) {
        val frame = qrResult?.frames?.getOrNull(playback.frame)
        if (frame != null) {
            Card(
                modifier = Modifier.fillMaxSize(),
                colors = CardDefaults.cardColors(containerColor = Color.White)
            ) {
                Image(
                    bitmap = frame.asImageBitmap(),
                    contentDescription = contentDescription,
                    modifier = Modifier.fillMaxSize()
                )
            }
        } else {
            Text(
                text = "Failed to generate QR code",
                color = MaterialTheme.colorScheme.error
            )
        }
    }

    if (qrResult?.isAnimated == true) {
        QrPlaybackControls(playback)
        Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
            QrFrameCounter(playback, qrResult.totalParts)
        }
    }
}

/**
 * Which frame of an animated QR is showing, and whether it's playing. A new QR starts at its first
 * frame; pausing carries over to it. Made by [rememberQrPlayback].
 */
@Stable
class QrPlayback internal constructor(
    private val frameCount: Int,
    private val paused: MutableState<Boolean>
) {
    var frame by mutableIntStateOf(0)
        private set

    var isPaused: Boolean
        get() = paused.value
        set(value) {
            paused.value = value
        }

    fun next() {
        if (frameCount > 0) frame = (frame + 1) % frameCount
    }

    fun previous() {
        if (frameCount > 0) frame = (frame - 1 + frameCount) % frameCount
    }
}

/** Plays [qrResult]'s frames at its own pace while not paused. */
@Composable
fun rememberQrPlayback(qrResult: AnimatedQRResult?): QrPlayback {
    val paused = remember { mutableStateOf(false) }
    val playback = remember(qrResult) { QrPlayback(qrResult?.frames?.size ?: 0, paused) }
    LaunchedEffect(playback, paused.value) {
        val result = qrResult ?: return@LaunchedEffect
        if (!result.isAnimated || result.frames.size < 2 || paused.value) return@LaunchedEffect
        while (true) {
            delay(result.recommendedFrameDelayMs.milliseconds)
            playback.next()
        }
    }
    return playback
}

/** Previous, play/pause and next for an animated QR. Stepping works only while paused. */
@Composable
fun QrPlaybackControls(playback: QrPlayback, modifier: Modifier = Modifier) {
    val isPaused = playback.isPaused
    val stepTint = if (isPaused) MaterialTheme.colorScheme.primary
                   else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically
    ) {
        IconButton(onClick = playback::previous, enabled = isPaused) {
            Icon(
                painter = painterResource(R.drawable.ic_chevron_left),
                contentDescription = "Previous Frame",
                modifier = Modifier.size(32.dp),
                tint = stepTint
            )
        }

        FilledIconButton(
            onClick = { playback.isPaused = !isPaused },
            modifier = Modifier.size(56.dp),
            colors = IconButtonDefaults.filledIconButtonColors(
                containerColor = if (isPaused) MaterialTheme.colorScheme.primary
                                else MaterialTheme.colorScheme.secondaryContainer
            )
        ) {
            Icon(
                painter = painterResource(if (isPaused) R.drawable.ic_play_arrow else R.drawable.ic_pause),
                contentDescription = if (isPaused) "Play" else "Pause",
                modifier = Modifier.size(32.dp),
                tint = if (isPaused) MaterialTheme.colorScheme.onPrimary
                       else MaterialTheme.colorScheme.onSecondaryContainer
            )
        }

        IconButton(onClick = playback::next, enabled = isPaused) {
            Icon(
                painter = painterResource(R.drawable.ic_chevron_right),
                contentDescription = "Next Frame",
                modifier = Modifier.size(32.dp),
                tint = stepTint
            )
        }
    }
}

/** "Frame 3/12" under an animated QR of [totalParts] parts. */
@Composable
fun QrFrameCounter(playback: QrPlayback, totalParts: Int, modifier: Modifier = Modifier) {
    Card(
        modifier = modifier,
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.secondaryContainer
        )
    ) {
        Text(
            text = "Frame ${playback.frame + 1}/$totalParts",
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.Bold
        )
    }
}
