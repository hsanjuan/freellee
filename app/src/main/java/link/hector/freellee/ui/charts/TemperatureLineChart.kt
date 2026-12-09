package link.hector.freellee.ui.charts

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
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
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import link.hector.freellee.data.TemperaturePeriod
import link.hector.freellee.ui.theme.AccentAmber
import link.hector.freellee.ui.theme.AccentTeal
import link.hector.freellee.ui.theme.TextSecondary
import link.hector.freellee.ui.theme.TextTertiary
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToInt

private val TEMPERATURE_Y_AXIS_WIDTH = 44.dp

/** The placeholder line used while the chart is being prepared. */
private const val LOADING_TEMPERATURE_CELSIUS = 30.0
private val LOADING_TEMPERATURE_TICKS = listOf(28.0, 29.0, 30.0, 31.0, 32.0)

/** How long the measured points take to move from the placeholder to their real values. */
private const val REVEAL_DURATION_MS = 700

/** One day-part slice of the chart, used for the separators and labels above the plot. */
private data class ChartPeriodSegment(
    val startEpochSecond: Long,
    val endEpochSecond: Long,
    val period: TemperaturePeriod,
)

/**
 * Line chart of hourly skin-temperature averages. The whole stored range is drawn into a
 * horizontally scrollable canvas, so dragging scrolls continuously (with fling).
 */
@Composable
fun TemperatureLineChart(
    data: TemperatureChartData,
    modifier: Modifier = Modifier,
    loading: Boolean = false,
    active: Boolean = true,
) {
    val zone = remember { ZoneId.systemDefault() }
    val points = data.points
    val baselines = data.baselines
    val windowStart = data.windowStartEpochSecond
    val endHour = data.endHourEpochSecond
    val totalHours = data.totalHours

    val allValues = buildList {
        points.mapNotNullTo(this) { it.medianCelsius }
        baselines.mapTo(this) { it.celsius }
    }
    // Keep the real range while loading so the axis and grid stay put between the placeholder
    // and the final chart. Only a genuinely empty chart needs a readable fallback.
    val ticks = if (allValues.isEmpty()) {
        LOADING_TEMPERATURE_TICKS
    } else {
        temperatureAxisTicks(allValues)
    }
    val valueMin = ticks.first()
    val valueMax = ticks.last()

    // Keep a chart that already has readings on screen while it refreshes. The reveal animation is
    // only played when the chart goes from empty to populated instead of replaying on every sync.
    val hasChartData = allValues.isNotEmpty()
    val reveal = remember { Animatable(0f) }
    LaunchedEffect(active, loading, hasChartData) {
        if (!active) return@LaunchedEffect
        if (!hasChartData) {
            reveal.snapTo(0f)
            return@LaunchedEffect
        }
        if (reveal.value < 1f) {
            reveal.animateTo(
                targetValue = 1f,
                animationSpec = tween(REVEAL_DURATION_MS, easing = FastOutSlowInEasing),
            )
        }
    }

    // Only run the infinite sweep while the placeholder is actually on screen. Leaving it
    // running when idle would invalidate the chart canvas every frame and make scrolling janky.
    val shimmerProgress = if (loading && active) {
        val shimmer = rememberInfiniteTransition(label = "temperature-loading")
        val progress by shimmer.animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(1800, easing = LinearEasing),
                repeatMode = RepeatMode.Restart,
            ),
            label = "temperature-loading-sweep",
        )
        progress
    } else {
        0f
    }

    val scrollState = rememberScrollState()
    var lastMaxValue by remember { mutableIntStateOf(0) }
    LaunchedEffect(scrollState.maxValue) {
        val maxValue = scrollState.maxValue
        if (maxValue <= 0) return@LaunchedEffect
        // Only follow the newest data when the user was already at the end; otherwise respect
        // their position while they inspect an older part of the chart.
        val wasAtEnd = lastMaxValue == 0 || scrollState.value >= lastMaxValue - 2
        lastMaxValue = maxValue
        if (wasAtEnd) scrollState.scrollTo(maxValue)
    }

    val density = LocalDensity.current
    val labelStyle = MaterialTheme.typography.labelSmall.copy(
        color = TextTertiary,
        fontSize = 10.sp,
    )
    val textMeasurer = rememberTextMeasurer()
    val gridColor = TextTertiary.copy(alpha = 0.18f)
    val measuredColor = AccentAmber
    val baselineColor = AccentTeal
    val timeFormatter = remember(zone) {
        DateTimeFormatter.ofPattern("HH:mm", Locale.getDefault()).withZone(zone)
    }
    val xTickLabels = remember(points, labelStyle, textMeasurer, timeFormatter, zone) {
        // Every visible day repeats the same clock labels, so measure each "HH:mm" once and
        // reuse the layout instead of measuring one per data point.
        val layouts = mutableMapOf<String, TextLayoutResult>()
        points.mapNotNull { point ->
            val localHour = Instant.ofEpochSecond(point.startEpochSecond).atZone(zone).hour
            if (localHour % 6 != 0) return@mapNotNull null
            val text = timeFormatter.format(Instant.ofEpochSecond(point.startEpochSecond))
            point.startEpochSecond to layouts.getOrPut(text) {
                textMeasurer.measure(text, labelStyle)
            }
        }
    }
    // Pre-measure the four day-part labels once instead of once per segment per frame.
    val periodLabelLayouts = remember(labelStyle, textMeasurer) {
        TemperaturePeriod.entries.associateWith { textMeasurer.measure(it.label, labelStyle) }
    }
    // Day-part boundaries (00:00, 06:00, 12:00, 18:00) clipped to the visible range.
    val periodSegments = remember(windowStart, endHour, zone) {
        val starts = mutableListOf<Pair<Long, TemperaturePeriod>>()
        var day = Instant.ofEpochSecond(windowStart).atZone(zone).toLocalDate().minusDays(1)
        val lastDay = Instant.ofEpochSecond(endHour).atZone(zone).toLocalDate().plusDays(1)
        val chronology = listOf(
            TemperaturePeriod.NIGHT,
            TemperaturePeriod.MORNING,
            TemperaturePeriod.AFTERNOON,
            TemperaturePeriod.EVENING,
        )
        while (!day.isAfter(lastDay)) {
            chronology.forEach { period ->
                starts += day.atTime(period.hours.first, 0)
                    .atZone(zone)
                    .toEpochSecond() to period
            }
            day = day.plusDays(1)
        }
        starts.sortBy { it.first }
        buildList {
            starts.zipWithNext().forEach { (current, next) ->
                val from = maxOf(current.first, windowStart)
                val to = minOf(next.first, endHour)
                if (to > from) {
                    add(ChartPeriodSegment(from, to, current.second))
                }
            }
        }
    }

    BoxWithConstraints(
        modifier = modifier
            .fillMaxWidth()
            .semantics {
                contentDescription = if (loading) {
                    "Skin temperature line chart, loading"
                } else {
                    "Skin temperature line chart"
                }
            },
    ) {
        val viewportWidthPx = with(density) {
            (maxWidth - TEMPERATURE_Y_AXIS_WIDTH).toPx()
        }.coerceAtLeast(1f)
        val hourWidthPx = viewportWidthPx / TEMPERATURE_WINDOW_HOURS
        val fullWidthPx = hourWidthPx * totalHours
        val fullWidth = with(density) { fullWidthPx.toDp() }

        Column(modifier = Modifier.fillMaxWidth()) {
            TemperaturePeriodLabel(
                scrollState = scrollState,
                fullWidthPx = fullWidthPx,
                viewportWidthPx = viewportWidthPx,
                windowStart = windowStart,
                totalHours = totalHours,
                zone = zone,
            )
            Spacer(Modifier.height(4.dp))

            Row(modifier = Modifier.fillMaxWidth().height(184.dp)) {
                ChartYAxis(
                    ticks = ticks,
                    valueMin = valueMin,
                    valueMax = valueMax,
                    labelFor = { "%.1f°".format(Locale.getDefault(), it) },
                    width = TEMPERATURE_Y_AXIS_WIDTH,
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
                            val spanSeconds = (endHour - windowStart).toFloat().coerceAtLeast(1f)
                            val axisRange = (valueMax - valueMin).coerceAtLeast(0.0001)
                            val visibleStart = scrollState.value.toFloat()
                            val visibleEnd = visibleStart + viewportWidthPx

                            fun xFor(epochSecond: Long): Float =
                                left + ((epochSecond - windowStart) / spanSeconds) * (right - left)

                            fun yFor(value: Double): Float =
                                bottom - ((value - valueMin) / axisRange * plotHeight).toFloat()

                            ticks.forEach { value ->
                                val y = yFor(value)
                                drawLine(
                                    color = gridColor,
                                    start = Offset(left, y),
                                    end = Offset(right, y),
                                    strokeWidth = 1.dp.toPx(),
                                )
                            }

                            xTickLabels.forEach { (epochSecond, labelLayout) ->
                                val x = xFor(epochSecond)
                                val halfLabel = labelLayout.size.width / 2f
                                if (x + halfLabel < visibleStart || x - halfLabel > visibleEnd) {
                                    return@forEach
                                }
                                drawLine(
                                    color = gridColor,
                                    start = Offset(x, top),
                                    end = Offset(x, bottom),
                                    strokeWidth = 1.dp.toPx(),
                                )
                                drawText(
                                    textLayoutResult = labelLayout,
                                    topLeft = Offset(
                                        x = (x - labelLayout.size.width / 2f)
                                            .coerceIn(0f, size.width - labelLayout.size.width),
                                        y = bottom + 4.dp.toPx(),
                                    ),
                                )
                            }

                            // Time since the last sync: the readings are not missing, just pending.
                            // Kept on screen during a refresh when there is already data.
                            if (!loading || hasChartData) {
                                data.unsyncedRange?.let { range ->
                                    val xStart =
                                        xFor(range.startEpochSecond.coerceAtLeast(windowStart))
                                    val xEnd = xFor(range.endEpochSecond.coerceAtMost(endHour))
                                    if (xEnd > xStart) {
                                        drawRect(
                                            color = TextTertiary.copy(alpha = 0.06f * reveal.value),
                                            topLeft = Offset(xStart, top),
                                            size = Size(xEnd - xStart, plotHeight),
                                        )
                                        var stripeX = xStart
                                        while (stripeX < xEnd) {
                                            drawLine(
                                                color = TextTertiary.copy(
                                                    alpha = 0.22f * reveal.value,
                                                ),
                                                start = Offset(stripeX, top),
                                                end = Offset(stripeX, top + plotHeight),
                                                strokeWidth = 1.dp.toPx(),
                                            )
                                            stripeX += 6.dp.toPx()
                                        }
                                    }
                                }

                                // Shade gaps with no valid readings (not worn, outdoors, spike filtered out).
                                data.notWornRanges.forEach { range ->
                                    val xStart =
                                        xFor(range.startEpochSecond.coerceAtLeast(windowStart))
                                    val xEnd = xFor(range.endEpochSecond.coerceAtMost(endHour))
                                    if (xEnd <= xStart) return@forEach
                                    drawRect(
                                        color = TextTertiary.copy(alpha = 0.18f * reveal.value),
                                        topLeft = Offset(xStart, top),
                                        size = Size(xEnd - xStart, plotHeight),
                                    )
                                }
                            }

                            val dashEffect = PathEffect.dashPathEffect(
                                floatArrayOf(6.dp.toPx(), 5.dp.toPx()),
                            )

                            // Values start at the 30 °C placeholder and slide to their final
                            // position when the data lands. The alpha follows so the lines fade
                            // in rather than popping.
                            fun displayValue(value: Double): Double =
                                LOADING_TEMPERATURE_CELSIUS +
                                    (value - LOADING_TEMPERATURE_CELSIUS) * reveal.value

                            var previousBaseline: BaselineSegment? = null
                            baselines.forEach { segment ->
                                val xStart = xFor(segment.startEpochSecond)
                                val xEnd = xFor(segment.endEpochSecond)
                                val celsius = displayValue(segment.celsius)
                                val y = yFor(celsius)
                                previousBaseline?.let { previous ->
                                    drawLine(
                                        color = baselineColor.copy(
                                            alpha = 0.75f * reveal.value,
                                        ),
                                        start = Offset(xStart, yFor(displayValue(previous.celsius))),
                                        end = Offset(xStart, y),
                                        strokeWidth = 1.5.dp.toPx(),
                                        pathEffect = dashEffect,
                                    )
                                }
                                drawLine(
                                    color = baselineColor.copy(alpha = 0.75f * reveal.value),
                                    start = Offset(xStart, y),
                                    end = Offset(xEnd, y),
                                    strokeWidth = 1.5.dp.toPx(),
                                    pathEffect = dashEffect,
                                )
                                previousBaseline = segment
                            }

                            val path = Path()
                            var drawing = false
                            points.forEach { point ->
                                val median = point.medianCelsius
                                if (median == null) {
                                    drawing = false
                                } else {
                                    val x = xFor(
                                        (point.startEpochSecond + point.endEpochSecond) / 2,
                                    )
                                    val y = yFor(displayValue(median))
                                    if (drawing) {
                                        path.lineTo(x, y)
                                    } else {
                                        path.moveTo(x, y)
                                        drawing = true
                                    }
                                }
                            }
                            drawPath(
                                path = path,
                                color = measuredColor.copy(alpha = reveal.value),
                                style = Stroke(
                                    width = 2.5.dp.toPx(),
                                    cap = StrokeCap.Round,
                                    join = StrokeJoin.Round,
                                ),
                            )
                            points.forEach { point ->
                                val median = point.medianCelsius ?: return@forEach
                                drawCircle(
                                    color = measuredColor.copy(alpha = reveal.value),
                                    radius = 2.5.dp.toPx(),
                                    center = Offset(
                                        xFor((point.startEpochSecond + point.endEpochSecond) / 2),
                                        yFor(displayValue(median)),
                                    ),
                                )
                            }

                            if (loading) {
                                // While there is data, the pending line continues horizontally from
                                // the newest reading instead of hiding the chart behind a
                                // placeholder. A genuinely empty chart sweeps across the window.
                                val latest = points.lastOrNull { it.medianCelsius != null }
                                val lineStart = latest?.let {
                                    xFor((it.startEpochSecond + it.endEpochSecond) / 2)
                                }?.coerceIn(left, right) ?: left
                                val lineY = latest
                                    ?.let { yFor(displayValue(it.medianCelsius!!)) }
                                    ?: yFor(LOADING_TEMPERATURE_CELSIUS)
                                if (right > lineStart) {
                                    drawLine(
                                        color = measuredColor.copy(alpha = 0.35f),
                                        start = Offset(lineStart, lineY),
                                        end = Offset(right, lineY),
                                        strokeWidth = 2.5.dp.toPx(),
                                        cap = StrokeCap.Round,
                                    )
                                }
                                val sweepWidth = 96.dp.toPx()
                                // Limit the sweep to the visible part of the pending line and scale
                                // it down when that part is short, so the highlight still visibly
                                // travels instead of covering the whole gap at once.
                                val segmentStart = maxOf(lineStart, visibleStart)
                                val segmentEnd = minOf(right, visibleEnd)
                                if (segmentEnd > segmentStart) {
                                    val segmentLength = segmentEnd - segmentStart
                                    val sweepLength = minOf(sweepWidth, segmentLength / 2f)
                                    val travel = segmentLength - sweepLength
                                    val sweepStart = segmentStart + travel * shimmerProgress
                                    val sweepEnd = sweepStart + sweepLength
                                    drawLine(
                                        color = measuredColor.copy(alpha = 0.16f),
                                        start = Offset(sweepStart, lineY),
                                        end = Offset(sweepEnd, lineY),
                                        strokeWidth = 10.dp.toPx(),
                                        cap = StrokeCap.Round,
                                    )
                                    drawLine(
                                        color = measuredColor,
                                        start = Offset(sweepStart, lineY),
                                        end = Offset(sweepEnd, lineY),
                                        strokeWidth = 2.5.dp.toPx(),
                                        cap = StrokeCap.Round,
                                    )
                                }
                            }

                            // Day-part separators and labels, drawn last so they stay legible.
                            periodSegments.forEach { segment ->
                                val xStart = xFor(segment.startEpochSecond)
                                val xEnd = xFor(segment.endEpochSecond)
                                // Segments scrolled out of view cost nothing to skip.
                                if (xEnd < visibleStart || xStart > visibleEnd) return@forEach
                                if (xStart > left + 0.5f) {
                                    drawLine(
                                        color = TextTertiary.copy(alpha = 0.4f),
                                        start = Offset(xStart, top),
                                        end = Offset(xStart, bottom),
                                        strokeWidth = 1.dp.toPx(),
                                    )
                                }
                                val layout = periodLabelLayouts.getValue(segment.period)
                                val labelLeft = (xStart + xEnd) / 2f - layout.size.width / 2f
                                val labelRight = labelLeft + layout.size.width
                                // Skip labels cut by the viewport edge instead of showing a
                                // stray letter when the chart is scrolled.
                                if (xEnd - xStart > layout.size.width + 8.dp.toPx() &&
                                    labelLeft >= visibleStart &&
                                    labelRight <= visibleEnd
                                ) {
                                    drawText(
                                        textLayoutResult = layout,
                                        topLeft = Offset(labelLeft, top + 2.dp.toPx()),
                                    )
                                }
                            }
                        }
                    }

                    if (!loading && points.all { it.medianCelsius == null } && baselines.isEmpty()) {
                        Text(
                            text = "No temperature readings yet",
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
                    add(LegendEntry("Measured", measuredColor))
                    if (baselines.isNotEmpty()) {
                        add(LegendEntry("Usual", baselineColor, dashed = true))
                    }
                    if (data.notWornRanges.isNotEmpty()) {
                        add(
                            LegendEntry(
                                "No readings",
                                TextTertiary.copy(alpha = 0.18f),
                                band = true,
                            ),
                        )
                    }
                    if (data.unsyncedRange != null) {
                        add(
                            LegendEntry(
                                "Unsynced",
                                TextTertiary,
                                band = true,
                                hatched = true,
                            ),
                        )
                    }
                },
            )
        }
    }
}

@Composable
private fun TemperaturePeriodLabel(
    scrollState: ScrollState,
    fullWidthPx: Float,
    viewportWidthPx: Float,
    windowStart: Long,
    totalHours: Int,
    zone: ZoneId,
) {
    val label by remember(
        scrollState,
        fullWidthPx,
        viewportWidthPx,
        windowStart,
        totalHours,
        zone,
    ) {
        derivedStateOf {
            if (fullWidthPx <= 0f || totalHours <= 0) {
                ""
            } else {
                val startHours = (
                    (scrollState.value / fullWidthPx) * totalHours
                    ).roundToInt().coerceIn(0, totalHours)
                val endHours = (
                    ((scrollState.value + viewportWidthPx) / fullWidthPx) * totalHours
                    ).roundToInt().coerceIn(0, totalHours)
                val start = shiftHours(windowStart, startHours.toLong(), zone)
                val end = shiftHours(windowStart, endHours.toLong(), zone)
                formatTemperaturePeriod(start, end, zone)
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

private fun formatTemperaturePeriod(startEpochSecond: Long, endEpochSecond: Long, zone: ZoneId): String {
    val formatter = DateTimeFormatter.ofPattern("d MMM HH:mm", Locale.getDefault()).withZone(zone)
    return "${formatter.format(Instant.ofEpochSecond(startEpochSecond))} – " +
        formatter.format(Instant.ofEpochSecond(endEpochSecond))
}
