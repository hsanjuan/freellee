package link.hector.freellee.data

import link.hector.freellee.data.DeviceStore.RecordItem
import java.time.Instant
import java.time.ZoneId
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.math.sqrt

private const val SECONDS_PER_HOUR = 3_600L
private const val SECONDS_PER_MINUTE = 60L
private const val MIN_LEARNED_MAINS = 5
private const val MIN_LEARNED_NAPS = 3
private const val MIN_CLASSIFIER_POSITIVES = 6
private const val MIN_CLASSIFIER_NEGATIVES = 3
private const val SCHEDULE_BANDWIDTH_MINUTES = 75.0
private const val MIN_BOUNDARY_CORRECTION_SECONDS = 10 * SECONDS_PER_MINUTE
private const val MAX_BOUNDARY_CORRECTION_SECONDS = 2 * SECONDS_PER_HOUR
private const val MIN_BOUNDARY_SAMPLES = 5

/**
 * Features shared by the heuristic scorer and the small locally trained candidate model.
 * Offsets are minutes since the start of the session's sleep day (16:00 local time).
 */
internal data class SleepCandidateFeatures(
    val durationSeconds: Long,
    val startOffsetMinutes: Double,
    val endOffsetMinutes: Double,
    val riseCelsius: Double,
    val fallCelsius: Double,
    val coverage: Double,
    val isNight: Boolean,
) {
    val durationHours: Double get() = durationSeconds / 3_600.0
}

internal fun sleepCandidateFeatures(
    startEpochSecond: Long,
    endEpochSecond: Long,
    temperatureRecords: List<RecordItem>,
    zone: ZoneId,
    sampleSeconds: Int,
): SleepCandidateFeatures? {
    if (endEpochSecond <= startEpochSecond) return null
    val during = medianTemperature(temperatureRecords, startEpochSecond, endEpochSecond)
        ?: return null
    val coverage = temperatureCoverage(
        temperatureRecords,
        startEpochSecond,
        endEpochSecond,
        sampleSeconds,
    )
    val before = medianTemperature(
        temperatureRecords,
        startEpochSecond - 2 * SECONDS_PER_HOUR,
        startEpochSecond,
    )
    val after = medianTemperature(
        temperatureRecords,
        endEpochSecond,
        endEpochSecond + 2 * SECONDS_PER_HOUR,
    )
    val sleepDayStart = sleepDayStart(sleepDayKey(startEpochSecond, zone), zone)
    val hour = Instant.ofEpochSecond(startEpochSecond).atZone(zone).hour
    return SleepCandidateFeatures(
        durationSeconds = endEpochSecond - startEpochSecond,
        startOffsetMinutes = (startEpochSecond - sleepDayStart) / 60.0,
        endOffsetMinutes = (endEpochSecond - sleepDayStart) / 60.0,
        riseCelsius = if (before == null) 0.0 else during - before,
        fallCelsius = if (after == null) 0.0 else during - after,
        coverage = coverage,
        isNight = hour >= 20 || hour < 6,
    )
}

/**
 * Personal start/end distributions learned from recent confirmed sessions. These replace the
 * fixed time-of-day prior while there is enough history, and gradually follow schedule changes.
 */
internal class SleepSchedule(
    private val mainStarts: List<Double>,
    private val mainEnds: List<Double>,
    private val napStarts: List<Double>,
    private val napEnds: List<Double>,
) {
    val typicalMainStartMinutes: Double? =
        mainStarts.takeIf { it.size >= MIN_LEARNED_MAINS }?.median()
    val typicalMainEndMinutes: Double? =
        mainEnds.takeIf { it.size >= MIN_LEARNED_MAINS }?.median()

    fun startPrior(features: SleepCandidateFeatures): Double? {
        val values = if (features.isNight) {
            mainStarts.takeIf { it.size >= MIN_LEARNED_MAINS }
        } else {
            napStarts.takeIf { it.size >= MIN_LEARNED_NAPS }
        } ?: return null
        return kernelDensity(values, features.startOffsetMinutes)
    }

    fun endPrior(features: SleepCandidateFeatures): Double? {
        val values = if (features.isNight) {
            mainEnds.takeIf { it.size >= MIN_LEARNED_MAINS }
        } else {
            napEnds.takeIf { it.size >= MIN_LEARNED_NAPS }
        } ?: return null
        return kernelDensity(values, features.endOffsetMinutes)
    }

    fun schedulePrior(features: SleepCandidateFeatures): Double? {
        val start = startPrior(features) ?: return null
        val end = endPrior(features)
        return if (end == null) start else 0.65 * start + 0.35 * end
    }

    fun featureVector(features: SleepCandidateFeatures): DoubleArray = doubleArrayOf(
        features.durationHours / 8.0,
        features.startOffsetMinutes / (12 * 60.0),
        features.endOffsetMinutes / (16 * 60.0),
        if (features.isNight) 1.0 else 0.0,
        features.riseCelsius,
        features.fallCelsius,
        features.coverage,
        startPrior(features) ?: 0.0,
        endPrior(features) ?: 0.0,
    )
}

/**
 * Locally learned sleep knowledge. Everything is derived from recent confirmed and rejected
 * sessions, so the existing "reset all sleep corrections" action also resets adaptation.
 */
internal class SleepPersonalization private constructor(
    val schedule: SleepSchedule?,
    val onsetRiseCelsius: Double,
    val onsetSustainCelsius: Double,
    val wakeFallCelsius: Double,
    val maxMainDurationSeconds: Long,
    val startCorrectionSeconds: Long,
    val endCorrectionSeconds: Long,
    private val candidateModel: SleepCandidateModel?,
) {
    fun candidateProbability(features: SleepCandidateFeatures): Double? =
        candidateModel?.probability(features, schedule)

    fun typicalMainStartEpoch(sessionStartEpochSecond: Long, zone: ZoneId): Long? {
        val minutes = schedule?.typicalMainStartMinutes ?: return null
        val dayStart = sleepDayStart(sleepDayKey(sessionStartEpochSecond, zone), zone)
        return dayStart + (minutes * SECONDS_PER_MINUTE).roundToLong()
    }

    fun typicalMainEndEpoch(sessionStartEpochSecond: Long, zone: ZoneId): Long? {
        val minutes = schedule?.typicalMainEndMinutes ?: return null
        val dayStart = sleepDayStart(sleepDayKey(sessionStartEpochSecond, zone), zone)
        return dayStart + (minutes * SECONDS_PER_MINUTE).roundToLong()
    }

    /** Applies the median boundary correction the user has been making on this device. */
    fun applyLearnedBoundaries(session: SleepSession): SleepSession {
        if (startCorrectionSeconds == 0L && endCorrectionSeconds == 0L) return session
        val start = session.startEpochSecond + startCorrectionSeconds
        val end = session.endEpochSecond + endCorrectionSeconds
        if (end - start < SECONDS_PER_HOUR) return session
        return session.copy(
            id = "det_${start}_$end",
            startEpochSecond = start,
            endEpochSecond = end,
        )
    }

    companion object {
        val DEFAULT = SleepPersonalization(
            schedule = null,
            onsetRiseCelsius = 0.8,
            onsetSustainCelsius = 0.5,
            wakeFallCelsius = 0.5,
            maxMainDurationSeconds = 14 * SECONDS_PER_HOUR,
            startCorrectionSeconds = 0L,
            endCorrectionSeconds = 0L,
            candidateModel = null,
        )

        fun learn(
            history: List<SleepSession>,
            temperatureRecords: List<RecordItem>,
            nowEpochSecond: Long,
            zone: ZoneId,
            sampleSeconds: Int,
            detectionDays: Int,
        ): SleepPersonalization {
            if (history.isEmpty()) return DEFAULT
            val windowStart = nowEpochSecond - detectionDays * 86_400L
            val recent = history.filter {
                it.startEpochSecond >= windowStart &&
                    it.endEpochSecond <= nowEpochSecond &&
                    it.endEpochSecond > it.startEpochSecond
            }
            if (recent.isEmpty()) return DEFAULT

            val confirmed = recent.filter {
                !it.invalid && it.source == SleepSessionSource.USER
            }
            val mains = confirmed.filter {
                it.kind == SleepSessionKind.MAIN && it.durationSeconds >= 2 * SECONDS_PER_HOUR
            }
            val naps = confirmed.filter { it.kind == SleepSessionKind.NAP }
            val schedule = buildSchedule(mains, naps, zone)

            val mainFeatures = mains.mapNotNull {
                sleepCandidateFeatures(
                    it.startEpochSecond,
                    it.endEpochSecond,
                    temperatureRecords,
                    zone,
                    sampleSeconds,
                )
            }.filter { it.coverage >= MIN_TEMP_COVERAGE }
            val onsetRise = mainFeatures
                .map { it.riseCelsius }
                .median()
                ?.let { (it * 0.6).coerceIn(0.25, 0.8) }
                ?: DEFAULT.onsetRiseCelsius
            val onsetSustain = (onsetRise * 0.7).coerceIn(0.2, 0.5)
            val wakeFall = mainFeatures
                .map { it.fallCelsius }
                .median()
                ?.let { (it * 0.6).coerceIn(0.25, 0.5) }
                ?: DEFAULT.wakeFallCelsius
            val maxMain = mains
                .map { it.durationSeconds }
                .percentile(0.95)
                ?.plus(90 * SECONDS_PER_MINUTE)
                ?.coerceIn(10 * SECONDS_PER_HOUR, 14 * SECONDS_PER_HOUR)
                ?: DEFAULT.maxMainDurationSeconds

            val corrections = confirmed.mapNotNull { session ->
                val detectedStart = session.detectedStartEpochSecond ?: return@mapNotNull null
                val detectedEnd = session.detectedEndEpochSecond ?: return@mapNotNull null
                (session.startEpochSecond - detectedStart) to
                    (session.endEpochSecond - detectedEnd)
            }
            val startCorrection = corrections
                .map { it.first.toDouble() }
                .median()
                ?.roundToLong()
                ?.takeIf { corrections.size >= MIN_BOUNDARY_SAMPLES }
                ?.coerceIn(-MAX_BOUNDARY_CORRECTION_SECONDS, MAX_BOUNDARY_CORRECTION_SECONDS)
                ?.takeIf { abs(it) >= MIN_BOUNDARY_CORRECTION_SECONDS }
                ?: 0L
            val endCorrection = corrections
                .map { it.second.toDouble() }
                .median()
                ?.roundToLong()
                ?.takeIf { corrections.size >= MIN_BOUNDARY_SAMPLES }
                ?.coerceIn(-MAX_BOUNDARY_CORRECTION_SECONDS, MAX_BOUNDARY_CORRECTION_SECONDS)
                ?.takeIf { abs(it) >= MIN_BOUNDARY_CORRECTION_SECONDS }
                ?: 0L

            val examples = candidateExamples(
                sessions = recent,
                temperatureRecords = temperatureRecords,
                zone = zone,
                sampleSeconds = sampleSeconds,
            )
            val model = trainCandidateModel(examples, schedule)

            return SleepPersonalization(
                schedule = schedule,
                onsetRiseCelsius = onsetRise,
                onsetSustainCelsius = onsetSustain,
                wakeFallCelsius = wakeFall,
                maxMainDurationSeconds = maxMain,
                startCorrectionSeconds = startCorrection,
                endCorrectionSeconds = endCorrection,
                candidateModel = model,
            )
        }

        private fun buildSchedule(
            mains: List<SleepSession>,
            naps: List<SleepSession>,
            zone: ZoneId,
        ): SleepSchedule? {
            if (mains.size < MIN_LEARNED_MAINS && naps.size < MIN_LEARNED_NAPS) return null
            return SleepSchedule(
                mainStarts = mains.map { startOffsetMinutes(it, zone) },
                mainEnds = mains.map { endOffsetMinutes(it, zone) },
                napStarts = naps.map { startOffsetMinutes(it, zone) },
                napEnds = naps.map { endOffsetMinutes(it, zone) },
            )
        }

        private fun candidateExamples(
            sessions: List<SleepSession>,
            temperatureRecords: List<RecordItem>,
            zone: ZoneId,
            sampleSeconds: Int,
        ): List<Pair<SleepCandidateFeatures, Boolean>> {
            val seen = mutableSetOf<String>()
            return sessions.mapNotNull { session ->
                val label = when {
                    session.invalid -> false
                    session.source == SleepSessionSource.USER -> true
                    else -> return@mapNotNull null
                }
                val detectedStart = session.detectedStartEpochSecond
                    ?: session.startEpochSecond.takeIf {
                        session.source == SleepSessionSource.DETECTED
                    }
                    ?: return@mapNotNull null
                val detectedEnd = session.detectedEndEpochSecond
                    ?: session.endEpochSecond.takeIf {
                        session.source == SleepSessionSource.DETECTED
                    }
                    ?: return@mapNotNull null
                val key = "${detectedStart}_$detectedEnd"
                if (!seen.add(key)) return@mapNotNull null
                val features = sleepCandidateFeatures(
                    detectedStart,
                    detectedEnd,
                    temperatureRecords,
                    zone,
                    sampleSeconds,
                ) ?: return@mapNotNull null
                if (features.durationSeconds < SECONDS_PER_HOUR) return@mapNotNull null
                features to label
            }
        }

        private fun trainCandidateModel(
            examples: List<Pair<SleepCandidateFeatures, Boolean>>,
            schedule: SleepSchedule?,
        ): SleepCandidateModel? {
            val positives = examples.count { it.second }
            val negatives = examples.size - positives
            if (positives < MIN_CLASSIFIER_POSITIVES ||
                negatives < MIN_CLASSIFIER_NEGATIVES
            ) {
                return null
            }

            val xs = examples.map { candidateFeatureVector(it.first, schedule) }
            val ys = examples.map { if (it.second) 1.0 else 0.0 }
            val dimensions = xs.first().size
            val means = DoubleArray(dimensions) { index ->
                xs.sumOf { it[index] } / xs.size
            }
            val scales = DoubleArray(dimensions) { index ->
                sqrt(xs.sumOf { (it[index] - means[index]) * (it[index] - means[index]) } / xs.size)
                    .coerceAtLeast(1e-6)
            }
            val normalized = xs.map { x ->
                DoubleArray(dimensions) { index ->
                    (x[index] - means[index]) / scales[index]
                }
            }

            val weights = DoubleArray(dimensions + 1)
            val positiveWeight = examples.size / (2.0 * positives)
            val negativeWeight = examples.size / (2.0 * negatives)
            val learningRate = 0.2
            val regularization = 0.08
            repeat(500) {
                val gradient = DoubleArray(dimensions + 1)
                normalized.forEachIndexed { index, x ->
                    var z = weights[0]
                    for (dimension in x.indices) {
                        z += weights[dimension + 1] * x[dimension]
                    }
                    val sampleWeight = if (ys[index] > 0.5) positiveWeight else negativeWeight
                    val error = (sigmoid(z) - ys[index]) * sampleWeight
                    gradient[0] += error
                    for (dimension in x.indices) {
                        gradient[dimension + 1] += error * x[dimension]
                    }
                }
                for (index in gradient.indices) {
                    gradient[index] /= examples.size
                    if (index > 0) gradient[index] += regularization * weights[index]
                    weights[index] -= learningRate * gradient[index]
                }
            }
            return SleepCandidateModel(means, scales, weights)
        }
    }
}

internal class SleepCandidateModel(
    private val means: DoubleArray,
    private val scales: DoubleArray,
    private val weights: DoubleArray,
) {
    fun probability(features: SleepCandidateFeatures, schedule: SleepSchedule?): Double {
        val x = candidateFeatureVector(features, schedule)
        var z = weights[0]
        for (index in x.indices) {
            z += weights[index + 1] * ((x[index] - means[index]) / scales[index])
        }
        return sigmoid(z)
    }
}

private fun candidateFeatureVector(
    features: SleepCandidateFeatures,
    schedule: SleepSchedule?,
): DoubleArray = schedule?.featureVector(features) ?: doubleArrayOf(
    features.durationHours / 8.0,
    features.startOffsetMinutes / (12 * 60.0),
    features.endOffsetMinutes / (16 * 60.0),
    if (features.isNight) 1.0 else 0.0,
    features.riseCelsius,
    features.fallCelsius,
    features.coverage,
    0.0,
    0.0,
)

private fun startOffsetMinutes(session: SleepSession, zone: ZoneId): Double {
    val dayStart = sleepDayStart(sleepDayKey(session.startEpochSecond, zone), zone)
    return (session.startEpochSecond - dayStart) / 60.0
}

private fun endOffsetMinutes(session: SleepSession, zone: ZoneId): Double {
    val dayStart = sleepDayStart(sleepDayKey(session.startEpochSecond, zone), zone)
    return (session.endEpochSecond - dayStart) / 60.0
}

private fun kernelDensity(samples: List<Double>, value: Double): Double {
    if (samples.isEmpty()) return 0.0
    val density = samples.sumOf { sample ->
        val distance = (value - sample) / SCHEDULE_BANDWIDTH_MINUTES
        exp(-0.5 * distance * distance)
    } / samples.size
    return density.coerceIn(0.0, 1.0)
}

private fun List<Double>.median(): Double? {
    if (isEmpty()) return null
    val sorted = sorted()
    val middle = sorted.size / 2
    return if (sorted.size % 2 == 0) {
        (sorted[middle - 1] + sorted[middle]) / 2.0
    } else {
        sorted[middle]
    }
}

private fun List<Long>.percentile(fraction: Double): Long? {
    if (isEmpty()) return null
    val sorted = sorted()
    val index = ((sorted.size - 1) * fraction).roundToInt().coerceIn(0, sorted.lastIndex)
    return sorted[index]
}

private fun sigmoid(value: Double): Double = if (value >= 0) {
    val exponent = exp(-value)
    1.0 / (1.0 + exponent)
} else {
    val exponent = exp(value)
    exponent / (1.0 + exponent)
}
