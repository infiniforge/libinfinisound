package com.infinifolder.audio.analysis

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln1p
import kotlin.math.sqrt

/** A PCM-timeline event. The distribution follows [SpectralOnsetDetector.bandEdgesHz] in ascending order. */
data class MusicalOnset(
    val presentationTimeUs: Long,
    val strength: Float,
    val coverage: Float,
    val steepness: Float,
    val frequencyDistribution: List<Float>,
    val confidence: Float,
)

/** Pass contiguous decoded PCM with its absolute frame index. A seek/rate-format change starts new history. */
class SpectralOnsetDetector(
    val sampleRate: Int,
    val channels: Int,
    private val onOnset: (MusicalOnset) -> Unit,
) {
    init { require(sampleRate in 1_000..768_000 && channels in 1..32) }

    fun interface Diagnostics {
        /** Arrays belong to the detector and are valid only during this call. */
        fun hop(timeUs: Long, flux: Float, coverage: Float, bandFlux: FloatArray, threshold: FloatArray)
    }

    // About 21 ms of PCM and a 5 ms hop at standard rates. Extra overlap at high rates
    // preserves the same time resolution instead of increasing work in proportion to the rate.
    private val size = when {
        sampleRate <= 13_000 -> 256
        sampleRate <= 32_000 -> 512
        sampleRate <= 64_000 -> 1024
        sampleRate <= 128_000 -> 2048
        else -> 4096
    }
    private val hop = size / 4
    private val mask = size - 1
    private val stereo = channels > 1
    private val left = FloatArray(size)
    private val right = if (stereo) FloatArray(size) else left
    private val real = DoubleArray(size)
    private val imag = DoubleArray(size)
    private val window = DoubleArray(size) { .5 - .5 * cos(2.0 * Math.PI * it / mask) }
    private val magnitudeScale = 2.0 / window.sum()
    private val bins = size / 2
    private val bandForBin = IntArray(bins) { bin ->
        val hz = bin.toDouble() * sampleRate / size
        (0 until BAND_COUNT).firstOrNull { hz >= bandEdgesHz[it] && hz < bandEdgesHz[it + 1] } ?: -1
    }
    private val bandSizes = IntArray(BAND_COUNT).also { counts ->
        for (band in bandForBin) if (band >= 0) counts[band]++
    }
    private val activeBands = bandSizes.count { it > 0 }.coerceAtLeast(1)
    private val background = FloatArray(bins)
    private var previous = FloatArray(bins)
    private var spectrum = FloatArray(bins)
    private val flux = FloatArray(BAND_COUNT)
    private val powerByBand = FloatArray(BAND_COUNT)
    private val thresholds = FloatArray(BAND_COUNT)
    private val mean = FloatArray(BAND_COUNT)
    private val deviation = FloatArray(BAND_COUNT)
    private val broadness = FloatArray(BAND_COUNT)
    private val distribution = FloatArray(BAND_COUNT)
    private val peakDistribution = FloatArray(BAND_COUNT)
    private val historyRate = response(.48)
    private val whiteningRate = response(.7)
    private val riseRate = response(.038)
    private var nextFrame = -1L
    private var writeIndex = 0
    private var untilWindow = size
    private var belowPeak = 0f
    private var peak = 0f
    private var peakFrame = 0L
    private var peakCoverage = 0f
    private var peakSteepness = 0f
    private var peakConfidence = 0f
    private var lastOnsetFrame = Long.MIN_VALUE / 2
    private var havePrevious = false
    private var recentHops = 0
    private var startedQuiet = false

    fun reset() {
        nextFrame = -1L
        writeIndex = 0
        untilWindow = size
        havePrevious = false
        recentHops = 0
        belowPeak = 0f
        peak = 0f
        lastOnsetFrame = Long.MIN_VALUE / 2
        background.fill(0f)
        previous.fill(0f)
        mean.fill(0f)
        deviation.fill(0f)
        broadness.fill(0f)
    }

    fun push(samples: FloatArray, firstFrame: Long, frames: Int = samples.size / channels, diagnostics: Diagnostics? = null) {
        require(firstFrame >= 0 && frames in 0..samples.size / channels)
        if (firstFrame != nextFrame) reset()
        nextFrame = firstFrame
        for (frame in 0 until frames) {
            val offset = frame * channels
            var l = samples[offset].finitePcm()
            var r = if (stereo) samples[offset + 1].finitePcm() else l
            // Preserve opposite-phase stereo, and give surround/center-only content a path into the analysis.
            if (channels > 2) {
                for (channel in 2 until channels) {
                    val value = samples[offset + channel].finitePcm()
                    if (channel % 2 == 0) l += value else r += value
                }
            }
            left[writeIndex] = l
            if (stereo) right[writeIndex] = r
            writeIndex = (writeIndex + 1) and mask
            nextFrame++
            if (--untilWindow == 0) {
                untilWindow = hop
                analyze(nextFrame - size / 2, diagnostics)
            }
        }
    }

    private fun analyze(centerFrame: Long, diagnostics: Diagnostics?) {
        for (i in 0 until size) {
            val index = (writeIndex + i) and mask
            real[i] = left[index] * window[i]
            imag[i] = if (stereo) right[index] * window[i] else 0.0
        }
        AudioSignalAnalysis.fft(real, imag)
        flux.fill(0f)
        powerByBand.fill(0f)
        var strongestMagnitude = 0f
        for (bin in 1 until bins) {
            val band = bandForBin[bin]
            if (band < 0) continue
            // Pack left and right into one complex FFT. The mirrored pair has the
            // sum of both channel powers, even if the channels are out of phase.
            val power = real[bin] * real[bin] + imag[bin] * imag[bin]
            val mirror = size - bin
            val averaged = if (stereo) (power + real[mirror] * real[mirror] + imag[mirror] * imag[mirror]) * .25 else power
            val magnitude = (sqrt(averaged) * magnitudeScale).toFloat()
            // Seed the normalizer from the current input when playback starts
            // mid-song, instead of interpreting every occupied bin as rising.
            if (!havePrevious) background[bin] = magnitude
            strongestMagnitude = maxOf(strongestMagnitude, magnitude)
            powerByBand[band] += magnitude * magnitude
            val current = ln1p(magnitude / (.00085f + .55f * background[bin]))
            spectrum[bin] = current
            val neighbor = maxOf(previous[bin - 1], previous[minOf(bin + 1, bins - 1)])
            // Discount small movements of existing partials while retaining sudden new energy.
            val reference = maxOf(previous[bin], neighbor * .82f)
            flux[band] += (current - reference).coerceAtLeast(0f)
            background[bin] += (magnitude - background[bin]) * whiteningRate
        }
        val swap = previous
        previous = spectrum
        spectrum = swap

        var fluxSum = 0f
        var significant = 0
        var best = 0f
        var evidence = 0f
        var fast = 0f
        // Learn the local texture quickly on a new source, then adapt slowly
        // enough to keep a single genuine attack from setting its own threshold.
        val adaptation = if (recentHops < 18) maxOf(historyRate, .20f - .009f * recentHops) else historyRate
        val leakageFloor = .0008f + strongestMagnitude * .012f
        for (band in 0 until BAND_COUNT) {
            val n = bandSizes[band]
            if (n == 0) continue
            val value = if (havePrevious) flux[band] / n else 0f
            flux[band] = value
            fluxSum += value
            val threshold = .018f + .95f * mean[band] + 2.4f * deviation[band]
            thresholds[band] = threshold
            // Reject window leakage far below the actual signal. The adaptive
            // flux threshold still decides which audible bands are rising.
            val present = powerByBand[band] > leakageFloor * leakageFloor
            val ratio = if (havePrevious && present) value / threshold else 0f
            val surplus = (ratio - 1f).coerceIn(0f, 9f)
            distribution[band] = surplus
            if (ratio > 1.2f) significant++
            best = maxOf(best, surplus)
            evidence += surplus

            // Compare the current rise with a short history of rises in this
            // band. A smooth crescendo adapts to that history during the ramp.
            val acceleration = ((value - broadness[band]) / (value + threshold)).coerceIn(0f, 1f)
            if (ratio > 1f) fast = maxOf(fast, acceleration)
            val residual = (value - mean[band]).coerceIn(-threshold * 2f, threshold * 2f)
            mean[band] += adaptation * residual
            deviation[band] += adaptation * (abs(residual) - deviation[band])
            broadness[band] += riseRate * (value.coerceAtMost(threshold * 4f) - broadness[band])
        }
        if (!havePrevious) startedQuiet = strongestMagnitude < .0014f
        havePrevious = true
        if (recentHops < 18) recentHops++
        val coverage = significant.toFloat() / activeBands
        val novelty = (.70f * best + .42f * evidence / activeBands + 2.2f * coverage) * fast
        // At an abrupt source boundary, let a few windows establish whether
        // the incoming signal is already sounding. Silence needs no warm-up.
        val score = if (startedQuiet || recentHops >= 6) novelty else 0f
        val confidence = ((score - .48f) / 3.1f).coerceIn(0f, 1f)
        diagnostics?.hop(toTimeUs(centerFrame), fluxSum / (activeBands * .24f), coverage, flux, thresholds)
        // A one-hop lookahead selects the local peak. Timestamp the peak's
        // window center, never the time at which the FFT or callback ran.
        if (peak >= 1.05f && peak > belowPeak && peak >= score && peakSteepness >= .36f &&
            peakFrame - lastOnsetFrame >= sampleRate * 38L / 1000L
        ) {
            lastOnsetFrame = peakFrame
            val sum = peakDistribution.sum()
            onOnset(MusicalOnset(
                toTimeUs(peakFrame), (peak / (peak + 2.4f)).coerceIn(0f, 1f),
                peakCoverage, peakSteepness,
                peakDistribution.map { if (sum > 0f) it / sum else 0f }, peakConfidence,
            ))
        }
        belowPeak = peak
        peak = score
        peakFrame = centerFrame
        peakCoverage = coverage
        peakSteepness = fast
        peakConfidence = confidence
        if (score >= 1.05f) distribution.copyInto(peakDistribution)
    }

    private fun toTimeUs(frame: Long) = frame * 1_000_000L / sampleRate
    private fun response(seconds: Double) = (1.0 - exp(-hop / (sampleRate * seconds))).toFloat()
    private fun Float.finitePcm() = if (isFinite()) coerceIn(-1f, 1f) else 0f

    companion object {
        val bandEdgesHz: List<Int> = listOf(15, 105, 215, 430, 860, 1720, 3440, 6880, 10900, 16000, 21000)
        const val BAND_COUNT = 10
    }
}
