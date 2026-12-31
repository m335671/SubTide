package fr.m335.subtide.ui.components

import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import coil3.request.crossfade
import fr.m335.subtide.ui.theme.SubTideTheme
import kotlinx.coroutines.delay

/** How long the glitch runs after a track change or a DJ line — the official app's value. */
const val COVER_GLITCH_MS = 3000L

private const val GLITCH_FRAME_MS = 90L
private const val COVER_CROSSFADE_MS = 280
private val GlitchTeal = Color(0xFF16D6CF)

/** One glitch frame: ghost and tear shifts in dp, tear position and height as fractions of the cover. */
private class GlitchFrame(
    val ghost1Dp: Float,
    val ghost2Dp: Float,
    val tearY: Float,
    val tearShiftDp: Float,
    val tearHeight: Float,
)

private val GLITCH_FRAMES = listOf(
    GlitchFrame(-3f, 3f, 0.10f, -5f, 0.06f),
    GlitchFrame(2f, -2f, 0.46f, 5f, 0.05f),
    GlitchFrame(-2f, 2f, 0.70f, -4f, 0.04f),
    GlitchFrame(3f, -3f, 0.24f, 4f, 0.05f),
    GlitchFrame(-1f, 1f, 0.58f, -3f, 0.04f),
)

/**
 * The main screen's cover. While [glitching] it plays the "bad reception" burst ported from the
 * official app's `CoverArt.tsx` (https://github.com/getsubwave/app): two shifted translucent copies
 * of the cover that read as a blur, two torn colour bands, and corner ticks. There is no real blur
 * involved, so it renders the same on every Android version (`Modifier.blur` needs Android 12).
 */
@Composable
fun CoverArt(coverUrl: String?, glitching: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val colors = SubTideTheme.colors
    val tickAlpha by animateFloatAsState(
        targetValue = if (glitching) 1f else 0f,
        animationSpec = tween(durationMillis = 200, easing = LinearOutSlowInEasing),
        label = "coverTicks",
    )
    var frameIndex by remember { mutableIntStateOf(0) }
    LaunchedEffect(glitching) {
        while (glitching) {
            delay(GLITCH_FRAME_MS)
            frameIndex = (frameIndex + 1) % GLITCH_FRAMES.size
        }
    }

    Box(
        modifier = modifier
            .size(120.dp)
            .drawBehind { drawCornerTicks(colors.ink, tickAlpha) }
            .background(colors.field)
            .clickable(
                enabled = coverUrl != null,
                onClickLabel = "Show the cover full screen",
                role = Role.Button,
                onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .clipToBounds()
                .drawWithContent {
                    drawContent()
                    if (glitching) drawGlitch(GLITCH_FRAMES[frameIndex], colors.accent)
                },
        ) {
            if (coverUrl != null) {
                CoverImage(coverUrl, ContentScale.Crop, Modifier.fillMaxSize())
            } else {
                Canvas(modifier = Modifier.fillMaxSize()) {
                    val step = 14.dp.toPx()
                    var x = -size.height
                    while (x < size.width) {
                        drawLine(
                            color = colors.muted.copy(alpha = 0.35f),
                            start = Offset(x, size.height),
                            end = Offset(x + size.height, 0f),
                            strokeWidth = 1.dp.toPx(),
                        )
                        x += step
                    }
                }
            }
        }
        Box(Modifier.fillMaxSize().border(BorderStroke(1.dp, colors.ink)))
    }
}

/** The cover as large as the screen allows; a tap anywhere or Back closes it. */
@Composable
fun CoverFullScreen(coverUrl: String, onDismiss: () -> Unit) {
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.92f))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClickLabel = "Close",
                    onClick = onDismiss,
                )
                .windowInsetsPadding(WindowInsets.safeDrawing)
                .padding(12.dp),
            contentAlignment = Alignment.Center,
        ) {
            CoverImage(coverUrl, ContentScale.Fit, Modifier.fillMaxSize(), contentDescription = "Cover")
        }
    }
}

/**
 * Keeps the last loaded picture up while the next one loads, then crossfades: the previous track's
 * cover on a track change, or the small cover while the full-screen one is decoded.
 */
@Composable
private fun CoverImage(
    url: String,
    contentScale: ContentScale,
    modifier: Modifier = Modifier,
    contentDescription: String? = null,
) {
    val context = LocalContext.current
    var loadedUrl by remember { mutableStateOf(url) }
    val request = remember(context, url) {
        ImageRequest.Builder(context)
            .data(url)
            .memoryCacheKey(url)
            .placeholderMemoryCacheKey(loadedUrl)
            .crossfade(COVER_CROSSFADE_MS)
            .build()
    }
    AsyncImage(
        model = request,
        contentDescription = contentDescription,
        contentScale = contentScale,
        onSuccess = { loadedUrl = url },
        modifier = modifier,
    )
}

private fun ContentDrawScope.drawGlitch(frame: GlitchFrame, accent: Color) {
    val bounds = Rect(Offset.Zero, size)
    val ghostPaint = Paint().apply { alpha = 0.4f }
    for (shift in floatArrayOf(frame.ghost1Dp, frame.ghost2Dp)) {
        drawContext.canvas.saveLayer(bounds, ghostPaint)
        translate(left = shift.dp.toPx()) { this@drawGlitch.drawContent() }
        drawContext.canvas.restore()
    }
    val tearSize = Size(size.width, frame.tearHeight * size.height)
    val tearShift = frame.tearShiftDp.dp.toPx()
    drawRect(accent, Offset(tearShift, frame.tearY * size.height), tearSize, alpha = 0.5f)
    drawRect(GlitchTeal, Offset(-tearShift, (frame.tearY + 0.12f) * size.height), tearSize, alpha = 0.45f)
}

/** Registration marks just outside the four corners. */
private fun DrawScope.drawCornerTicks(color: Color, alpha: Float) {
    if (alpha == 0f) return
    val out = 4.dp.toPx()
    val length = 14.dp.toPx()
    val stroke = 1.5.dp.toPx()
    for (right in listOf(false, true)) {
        for (bottom in listOf(false, true)) {
            val edgeX = if (right) size.width + out else -out
            val edgeY = if (bottom) size.height + out else -out
            drawRect(
                color,
                Offset(if (right) edgeX - length else edgeX, if (bottom) edgeY - stroke else edgeY),
                Size(length, stroke),
                alpha,
            )
            drawRect(
                color,
                Offset(if (right) edgeX - stroke else edgeX, if (bottom) edgeY - length else edgeY),
                Size(stroke, length),
                alpha,
            )
        }
    }
}
