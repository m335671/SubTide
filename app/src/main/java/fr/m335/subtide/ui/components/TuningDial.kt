package fr.m335.subtide.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.pager.PagerState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import kotlin.math.roundToInt
import fr.m335.subtide.ui.theme.SubTideTheme

/**
 * A radio-dial-style page indicator: dense hairline ticks with a sliding vermillion pointer over
 * the current page's label — replaces a generic swipe-dot indicator with something that reads as
 * "tuning a frequency" rather than a modern app tab bar.
 *
 * Tapping anywhere on the dial tunes to the nearest label's page — the whole strip is the touch
 * target rather than the tiny labels themselves, which also keeps the labels pinned exactly under
 * the pointer's positions (no padding added around them).
 */
@Composable
fun TuningDial(pagerState: PagerState, labels: List<String>, modifier: Modifier = Modifier) {
    val colors = SubTideTheme.colors
    val derived = SubTideTheme.derivedColors
    val type = SubTideTheme.typography
    val scope = rememberCoroutineScope()
    val pageFraction = (pagerState.currentPage + pagerState.currentPageOffsetFraction)
        .coerceIn(0f, (labels.size - 1).toFloat())
    val horizontalPadding = 20.dp

    Column(
        modifier = modifier
            .fillMaxWidth()
            .pointerInput(labels.size) {
                detectTapGestures { tap ->
                    if (labels.size < 2) return@detectTapGestures
                    // Same geometry as the pointer below: page i sits at i/(n-1) of the padded width.
                    val padding = horizontalPadding.toPx()
                    val trackWidth = (size.width - 2 * padding).coerceAtLeast(1f)
                    val fraction = ((tap.x - padding) / trackWidth).coerceIn(0f, 1f)
                    val page = (fraction * (labels.size - 1)).roundToInt()
                    scope.launch { pagerState.animateScrollToPage(page) }
                }
            }
            .padding(horizontal = horizontalPadding, vertical = 8.dp),
    ) {
        Canvas(modifier = Modifier.fillMaxWidth().height(18.dp)) {
            val minorTickCount = 48
            for (i in 0..minorTickCount) {
                val x = size.width * i / minorTickCount
                drawLine(
                    color = derived.line,
                    start = Offset(x, size.height * 0.55f),
                    end = Offset(x, size.height),
                    strokeWidth = 1.dp.toPx(),
                )
            }
            val pointerX = if (labels.size > 1) size.width * pageFraction / (labels.size - 1) else size.width / 2f
            drawLine(
                color = colors.accent,
                start = Offset(pointerX, 0f),
                end = Offset(pointerX, size.height),
                strokeWidth = 2.dp.toPx(),
            )
        }
        Row(modifier = Modifier.fillMaxWidth().padding(top = 4.dp), horizontalArrangement = Arrangement.SpaceBetween) {
            labels.forEachIndexed { index, label ->
                val isCurrent = index == pagerState.currentPage
                Text(
                    text = label,
                    style = type.eyebrow,
                    color = if (isCurrent) colors.accent else colors.muted,
                    // Taps are handled by the dial-wide pointerInput above; this exposes each label
                    // as a selectable tab to TalkBack, which can't target that gesture on its own.
                    modifier = Modifier.semantics {
                        role = Role.Tab
                        selected = isCurrent
                        onClick(label = label) {
                            scope.launch { pagerState.animateScrollToPage(index) }
                            true
                        }
                    },
                )
            }
        }
    }
}
