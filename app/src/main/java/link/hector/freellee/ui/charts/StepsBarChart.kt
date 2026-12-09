package link.hector.freellee.ui.charts

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import link.hector.freellee.ui.theme.AccentAmber
import link.hector.freellee.ui.theme.AccentGreen
import link.hector.freellee.ui.theme.TextSecondary
import link.hector.freellee.ui.theme.TextTertiary
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.min
import kotlin.math.roundToInt

private val STEP_Y_AXIS_WIDTH = 40.dp

/** How long the bars take to grow from the baseline to their value. */
private const val STEP_REVEAL_DURATION_MS = 750

/**
 * Animates 0 → 1 each time [active] becomes true, so charts replay when the tab is shown.
 *
 * The returned state is read inside the chart draw scopes, which keeps the reveal animation on
 * the draw phase instead of recomposing the whole card every frame. Hoisting this above the
 * scrolling content also means scrolling a card out of view and back does not restart it.
 */
@Composable
internal fun rememberChartReveal(active: Boolean): State<Float> {
    val reveal = remember { Animatable(0f) }
    LaunchedEffect(active) {
        if (!active) return@LaunchedEffect
        reveal.snapTo(0f)
        reveal.animateTo(
            targetValue = 1f,
            animationSpec = tween(STEP_REVEAL_DURATION_MS, easing = FastOutSlowInEasing),
        )
    }
    return reveal.asState()
}

/**
 * Bar chart of daily step totals. The whole stored range is drawn into a horizontally
 * scrollable canvas, so dragging scrolls continuously (with fling) and bars can be partially
 * visible at either edge.
 */
@Composable
fun StepsBarChart(
    data: StepsChartData,
    modifier: Modifier = Modifier,
    reveal: State<Float>,
) {
    val days = data.days
    val reference = data.referenceAverage
    val today = data.today
    val maxValue = maxOf(
        days.maxOfOrNull { it.steps }?.toDouble() ?: 0.0,
        reference ?: 0.0,
    )
    val ticks = stepsAxisTicks(maxValue)
    val axisMax = ticks.last().takeIf { it > 0.0 } ?: 1.0

    val scrollState = rememberScrollState()
    LaunchedEffect(scrollState.maxValue) {
        if (scrollState.maxValue > 0) {
            scrollState.scrollTo(scrollState.maxValue)
        }
    }

    val density = LocalDensity.current
    val labelStyle = MaterialTheme.typography.labelSmall.copy(
        color = TextTertiary,
        fontSize = 10.sp,
    )
    val missingLabelStyle = labelStyle.copy(color = TextTertiary.copy(alpha = 0.45f))
    val todayLabelStyle = labelStyle.copy(color = AccentAmber)
    val textMeasurer = rememberTextMeasurer()
    val dayFormatter = remember { DateTimeFormatter.ofPattern("EEE d", Locale.getDefault()) }
    val dayLabelLayouts = remember(
        days,
        today,
        labelStyle,
        missingLabelStyle,
        todayLabelStyle,
        textMeasurer,
        dayFormatter,
    ) {
        days.map { day ->
            val style = when {
                day.date == today -> todayLabelStyle
                !day.hasData -> missingLabelStyle
                else -> labelStyle
            }
            textMeasurer.measure(dayFormatter.format(day.date), style)
        }
    }
    val gridColor = TextTertiary.copy(alpha = 0.18f)
    val barColor = AccentGreen
    val referenceColor = TextSecondary

    BoxWithConstraints(
        modifier = modifier
            .fillMaxWidth()
            .semantics {
                contentDescription = if (days.isEmpty()) {
                    "Daily steps bar chart"
                } else {
                    "Daily steps bar chart, ${days.first().date} to ${days.last().date}"
                }
            },
    ) {
        val viewportWidthPx = with(density) {
            (maxWidth - STEP_Y_AXIS_WIDTH).toPx()
        }.coerceAtLeast(1f)
        val slotWidthPx = viewportWidthPx / STEPS_WINDOW_DAYS
        val fullWidth = with(density) {
            (slotWidthPx * days.size).toDp()
        }

        Column(modifier = Modifier.fillMaxWidth()) {
            StepsPeriodLabel(
                days = days,
                scrollState = scrollState,
                pixelsPerDay = slotWidthPx,
                viewportWidthPx = viewportWidthPx,
            )
            Spacer(Modifier.height(4.dp))

            Row(modifier = Modifier.fillMaxWidth().height(176.dp)) {
                ChartYAxis(
                    ticks = ticks,
                    valueMin = 0.0,
                    valueMax = axisMax,
                    labelFor = ::formatStepAxis,
                    width = STEP_Y_AXIS_WIDTH,
                    modifier = Modifier.fillMaxHeight(),
                )
                Box(modifier = Modifier.weight(1f).fillMaxHeight()) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .horizontalScroll(scrollState),
                    ) {
                        Canvas(
                            modifier = Modifier
                                .width(fullWidth)
                                .fillMaxHeight(),
                        ) {
                            val left = 0f
                            val right = size.width
                            val top = ChartTopPadding.toPx()
                            val bottom = size.height - ChartBottomPadding.toPx()
                            val plotHeight = (bottom - top).coerceAtLeast(0f)
                            val slotWidth = if (days.isEmpty()) 0f else (right - left) / days.size

                            // Week boundaries: a separator between Sunday and Monday.
                            days.forEachIndexed { index, day ->
                                if (day.date.dayOfWeek.value == 7) {
                                    val x = left + slotWidth * (index + 1)
                                    drawLine(
                                        color = TextTertiary.copy(alpha = 0.35f),
                                        start = Offset(x, top),
                                        end = Offset(x, bottom),
                                        strokeWidth = 1.dp.toPx(),
                                    )
                                }
                            }

                            ticks.forEach { value ->
                                val y = bottom - (value / axisMax * plotHeight).toFloat()
                                drawLine(
                                    color = gridColor,
                                    start = Offset(left, y),
                                    end = Offset(right, y),
                                    strokeWidth = 1.dp.toPx(),
                                )
                            }

                            days.forEachIndexed { index, day ->
                                val slotStart = left + slotWidth * index
                                val centerX = slotStart + slotWidth / 2f
                                val labelLayout = dayLabelLayouts[index]
                                drawText(
                                    textLayoutResult = labelLayout,
                                    topLeft = Offset(
                                        centerX - labelLayout.size.width / 2f,
                                        bottom + 4.dp.toPx(),
                                    ),
                                )

                                if (!day.hasData) return@forEachIndexed
                                val barWidth = slotWidth * 0.55f
                                val barLeft = slotStart + (slotWidth - barWidth) / 2f
                                if (day.steps <= 0) {
                                    // A genuine zero with synced data still gets a baseline tick.
                                    drawRect(
                                        color = barColor.copy(alpha = 0.5f),
                                        topLeft = Offset(barLeft, bottom - 1.dp.toPx()),
                                        size = Size(barWidth, 1.dp.toPx()),
                                    )
                                    return@forEachIndexed
                                }
                                val barHeight =
                                    (day.steps / axisMax * plotHeight * reveal.value).toFloat()
                                val barTop = bottom - barHeight
                                val radius = min(4.dp.toPx(), barHeight / 2f)
                                val path = Path().apply {
                                    moveTo(barLeft, bottom)
                                    lineTo(barLeft, barTop + radius)
                                    quadraticTo(barLeft, barTop, barLeft + radius, barTop)
                                    lineTo(barLeft + barWidth - radius, barTop)
                                    quadraticTo(
                                        barLeft + barWidth,
                                        barTop,
                                        barLeft + barWidth,
                                        barTop + radius,
                                    )
                                    lineTo(barLeft + barWidth, bottom)
                                    close()
                                }
                                drawPath(
                                    path = path,
                                    color = if (day.date == today) AccentAmber else barColor,
                                )
                            }

                            reference?.let { value ->
                                val y = bottom - (value / axisMax * plotHeight).toFloat()
                                drawLine(
                                    color = referenceColor,
                                    start = Offset(left, y),
                                    end = Offset(right, y),
                                    strokeWidth = 1.5.dp.toPx(),
                                    pathEffect = PathEffect.dashPathEffect(
                                        floatArrayOf(6.dp.toPx(), 5.dp.toPx()),
                                    ),
                                )
                            }
                        }
                    }

                    if (days.none { it.hasData }) {
                        Text(
                            text = "No step data yet",
                            style = MaterialTheme.typography.bodySmall,
                            color = TextTertiary,
                            modifier = Modifier.align(Alignment.Center),
                        )
                    }
                }
            }

            Spacer(Modifier.height(6.dp))
            ChartLegend(
                entries = buildList {
                    add(LegendEntry("Daily steps", barColor))
                    add(LegendEntry("Today", AccentAmber))
                    if (reference != null) {
                        add(
                            LegendEntry(
                                "7-day avg ${formatStepAxis(reference)}",
                                referenceColor,
                                dashed = true,
                            ),
                        )
                    }
                },
            )
        }
    }
}

@Composable
fun TodayStepsChart(
    data: StepsChartData,
    modifier: Modifier = Modifier,
    reveal: State<Float>,
) {
    val intervals = data.todayIntervals
    if (intervals.isEmpty()) {
        Text(
            text = "No steps today yet",
            style = MaterialTheme.typography.bodySmall,
            color = TextTertiary,
            modifier = modifier,
        )
        return
    }

    val zone = remember { ZoneId.systemDefault() }
    val dayStart = remember(data.today, zone) {
        data.today.atStartOfDay(zone).toEpochSecond()
    }
    val maxSteps = remember(intervals) { intervals.maxOf { it.steps }.coerceAtLeast(1) }
    val labelStyle = MaterialTheme.typography.labelSmall.copy(
        color = TextTertiary,
        fontSize = 10.sp,
    )
    val textMeasurer = rememberTextMeasurer()
    val hourFormatter = remember(zone) {
        DateTimeFormatter.ofPattern("HH:mm", Locale.getDefault()).withZone(zone)
    }
    val ticks = remember(dayStart, labelStyle, textMeasurer, hourFormatter) {
        listOf(0, 6, 12, 18).map { hour ->
            val epoch = dayStart + hour * 3_600L
            textMeasurer.measure(
                hourFormatter.format(Instant.ofEpochSecond(epoch)),
                labelStyle,
            ) to hour
        }
    }
    val gridColor = TextTertiary.copy(alpha = 0.18f)

    Canvas(
        modifier = modifier
            .fillMaxWidth()
            .height(64.dp)
            .semantics { contentDescription = "Today's steps by interval" },
    ) {
        val left = 0f
        val right = size.width
        val top = 4.dp.toPx()
        val bottom = size.height - 16.dp.toPx()
        val plotHeight = (bottom - top).coerceAtLeast(1f)
        val daySeconds = 24f * 3_600f

        fun xForOffset(offsetSeconds: Float): Float =
            left + (offsetSeconds / daySeconds).coerceIn(0f, 1f) * (right - left)

        drawLine(
            color = gridColor,
            start = Offset(left, bottom),
            end = Offset(right, bottom),
            strokeWidth = 1.dp.toPx(),
        )
        ticks.forEach { (layout, hour) ->
            val x = xForOffset(hour * 3_600f)
            if (hour > 0) {
                drawLine(
                    color = gridColor,
                    start = Offset(x, top),
                    end = Offset(x, bottom),
                    strokeWidth = 1.dp.toPx(),
                )
            }
            drawText(
                textLayoutResult = layout,
                topLeft = Offset(
                    x = (x - layout.size.width / 2f)
                        .coerceIn(0f, size.width - layout.size.width),
                    y = bottom + 3.dp.toPx(),
                ),
            )
        }

        intervals.forEach { interval ->
            val startOffset = (interval.startEpochSecond - dayStart).toFloat()
            val endOffset = (interval.endEpochSecond - dayStart).toFloat()
            if (endOffset <= startOffset) return@forEach
            val barLeft = xForOffset(startOffset)
            val barRight = xForOffset(endOffset)
            val barWidth = (barRight - barLeft - 0.5.dp.toPx()).coerceAtLeast(1f)
            val barHeight = (interval.steps.toFloat() / maxSteps) * plotHeight * reveal.value
            drawRect(
                color = AccentGreen.copy(alpha = 0.85f),
                topLeft = Offset(barLeft, bottom - barHeight),
                size = Size(barWidth, barHeight),
            )
        }
    }
}

@Composable
private fun StepsPeriodLabel(
    days: List<DailyStepsPoint>,
    scrollState: ScrollState,
    pixelsPerDay: Float,
    viewportWidthPx: Float,
) {
    val label by remember(days, scrollState, pixelsPerDay, viewportWidthPx) {
        derivedStateOf {
            if (days.isEmpty() || pixelsPerDay <= 0f) {
                ""
            } else {
                val firstIndex = floor(scrollState.value / pixelsPerDay)
                    .toInt()
                    .coerceIn(0, days.lastIndex)
                val lastIndex = (
                    ceil((scrollState.value + viewportWidthPx) / pixelsPerDay).toInt() - 1
                    ).coerceIn(0, days.lastIndex)
                formatStepPeriod(days[firstIndex].date, days[lastIndex].date)
            }
        }
    }

    Text(
        text = label,
        style = MaterialTheme.typography.labelSmall,
        color = TextSecondary,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier.fillMaxWidth(),
    )
}

private fun formatStepPeriod(start: LocalDate, end: LocalDate): String {
    val formatter = DateTimeFormatter.ofPattern("d MMM", Locale.getDefault())
    return if (start == end) {
        formatter.format(start)
    } else {
        "${formatter.format(start)} – ${formatter.format(end)}"
    }
}

private fun formatStepAxis(value: Double): String {
    if (value < 1_000.0) return value.roundToInt().toString()
    val thousands = value / 1_000.0
    return if (thousands == thousands.toInt().toDouble()) {
        "${thousands.toInt()}k"
    } else {
        "%.1fk".format(Locale.getDefault(), thousands)
    }
}
