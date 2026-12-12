package com.infinifolder.audio

import com.infinifolder.audio.analysis.MusicalOnset
import com.infinifolder.audio.analysis.SpectralOnsetDetector
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin
import kotlin.math.tanh
import kotlin.random.Random
import org.junit.Test
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue

class SpectralOnsetDetectorTest {
    @Test fun localizedKicksAndQuietHatsSurviveSustainedBassAndIrregularBufferSizes() {
        val rate = 48_000
        val pcm = arrangement(rate, 2, compressed = false)
        val shortChunks = detect(pcm, rate, 2, 317)
        assertEquals(shortChunks, detect(pcm, rate, 2, 2317))
        val kick = near(shortChunks, 620, 25, "bass kick")
        val hat = near(shortChunks, 813, 25, "quiet hi-hat")
        near(shortChunks, 872, 25, "second hi-hat close to the first")
        val snare = near(shortChunks, 1110, 25, "broadband snare")
        assertTrue(kick.frequencyDistribution.take(2).sum() > hat.frequencyDistribution.take(2).sum())
        assertTrue(hat.frequencyDistribution.drop(6).sum() > kick.frequencyDistribution.drop(6).sum())
        assertTrue(snare.coverage > kick.coverage && snare.coverage > hat.coverage)
        for (hit in listOf(kick, hat, snare)) {
            assertTrue(hit.strength in 0f..1f && hit.confidence in 0f..1f && hit.steepness in 0f..1f)
            assertTrue(hit.frequencyDistribution.sum() in .999f..1.001f)
        }
    }

    @Test fun reducedDynamicRangeStillPreservesOffBeatPercussion() {
        for (rate in listOf(22_050, 44_100, 96_000)) {
            val hits = detect(arrangement(rate, 1, compressed = true), rate, 1, 771)
            for (time in listOf(620, 813, 872, 1110, 1403, 1940)) near(hits, time, 28, "compressed $rate Hz")
            assertTrue(describe(hits), hits.count { it.presentationTimeUs in 575_000L..1_980_000L } <= 10)
        }
    }

    @Test fun sustainedAndSlowlyChangingAmbientChordsStayQuiet() {
        val rate = 48_000
        val pcm = FloatArray(rate * 4) { i ->
            val t = i.toDouble() / rate
            val fade = .3 + .25 * sin(2 * PI * .3 * t)
            ((sin(2 * PI * 82.4 * t) * .36 + sin(2 * PI * 164.8 * t) * .2 +
                sin(2 * PI * 247.2 * t + .7 * sin(2 * PI * .6 * t)) * .13) * fade).toFloat()
        }
        val hits = detect(pcm, rate, 1, 211)
        assertTrue(describe(hits), hits.none { it.presentationTimeUs > 120_000L })
    }

    @Test fun discontinuousDecodeDoesNotCompareWindowAcrossASeek() {
        val rate = 48_000
        val events = mutableListOf<MusicalOnset>()
        val detector = SpectralOnsetDetector(rate, 1, events::add)
        detector.push(FloatArray(rate / 4), 0)
        val sustained = FloatArray(rate / 2) { i -> (.4 * sin(2 * PI * 220 * i / rate)).toFloat() }
        detector.push(sustained, rate * 5L)
        assertTrue(describe(events), events.isEmpty())
    }

    private fun arrangement(rate: Int, channels: Int, compressed: Boolean): FloatArray {
        val random = Random(131)
        var previousNoise = 0.0
        val result = FloatArray(rate * 5 / 2 * channels)
        for (i in 0 until result.size / channels) {
            val t = i.toDouble() / rate
            val noise = random.nextDouble(-1.0, 1.0)
            val high = (noise - previousNoise) * .5
            previousNoise = noise
            val accompaniment = .33 * sin(2 * PI * 122 * t) + .17 * sin(2 * PI * 385 * t) +
                .08 * sin(2 * PI * 720 * t) * (1.0 + .2 * sin(2 * PI * 3 * t))
            var value = accompaniment
            for (start in doubleArrayOf(.620, 1.403, 1.940)) {
                val dt = t - start
                if (dt in 0.0..0.16) value += .64 * sin(2 * PI * (71 - 62 * dt) * dt) * exp(-dt * 36)
            }
            for (start in doubleArrayOf(.813, .872, 1.633)) {
                val dt = t - start
                if (dt in 0.0..0.056) value += .046 * exp(-dt * 95) *
                    (high * .55 + sin(2 * PI * minOf(7_150, rate / 3) * dt) * .65 + sin(2 * PI * 9_450 * dt) * .36)
            }
            val snareTime = t - 1.110
            if (snareTime in 0.0..0.14) value += .55 * exp(-snareTime * 47) * noise
            val peak = if (compressed) .72 * tanh(value * 4.1) else value.coerceIn(-1.0, 1.0)
            result[i * channels] = peak.toFloat()
            if (channels == 2) result[i * channels + 1] = -peak.toFloat()
        }
        return result
    }

    private fun detect(pcm: FloatArray, rate: Int, channels: Int, chunk: Int): List<MusicalOnset> {
        val result = mutableListOf<MusicalOnset>()
        val detector = SpectralOnsetDetector(rate, channels, result::add)
        val buffer = FloatArray(chunk * channels)
        for (first in 0 until pcm.size / channels step chunk) {
            val frames = minOf(chunk, pcm.size / channels - first)
            pcm.copyInto(buffer, 0, first * channels, (first + frames) * channels)
            detector.push(buffer, first.toLong(), frames)
        }
        return result
    }

    private fun near(hits: List<MusicalOnset>, timeMs: Int, tolerance: Int, context: String): MusicalOnset =
        hits.minByOrNull { kotlin.math.abs(it.presentationTimeUs / 1000 - timeMs) }
            ?.takeIf { kotlin.math.abs(it.presentationTimeUs / 1000 - timeMs) <= tolerance }
            ?: error("$context at $timeMs ms: ${describe(hits)}")

    private fun describe(hits: List<MusicalOnset>): String =
        hits.joinToString { "${it.presentationTimeUs / 1000}ms/${it.strength}/${it.coverage}" }
}
