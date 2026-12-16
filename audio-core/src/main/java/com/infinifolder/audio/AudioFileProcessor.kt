package com.infinifolder.audio

import com.infinifolder.audio.stream.*
import java.io.ByteArrayOutputStream
import com.infinifolder.audio.model.AudioPcmData
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException

/** The available PCM decoder needs a full pass before it can publish an exact WAVE timeline. */
class AudioPreparationRequiredException(name: String, cause: Throwable? = null) :
    IOException("Progressive WAVE requires an exact PCM frame count for $name", cause)

/** All codec selection and platform fallback belong here, independent of the audio output. */
class AudioFileProcessor @JvmOverloads constructor(platformDecoders: List<PcmDecoder> = emptyList(),
    fallbackDecoders: List<PcmDecoder> = emptyList(), preferredDecoders: List<PcmDecoder> = emptyList()) {
    private val platform = platformDecoders.toList()
    private val fallback = fallbackDecoders.toList()
    private val preferred = preferredDecoders.toList()
    private fun candidates(input: AudioInput, preference: DecoderPreference, allowBufferedLegacy: Boolean = true): List<PcmDecoder> {
        val probe = input.probe()
        val platform = this.platform + SoundCapabilities.decoders("platform")
        val fallback = this.fallback + SoundCapabilities.decoders("fallback")
        val preferred = this.preferred + SoundCapabilities.decoders("preferred")
        val portable = StandardAudioDecoders.decoders + LegacyPcmDecoder
        val customFirst = PortableAudioProcessing.prefersBufferedDecode(probe)
        val candidates = when (preference) {
            DecoderPreference.PORTABLE_ONLY -> portable
            DecoderPreference.PORTABLE_FIRST -> portable + platform
            DecoderPreference.PLATFORM_FIRST -> if (customFirst) listOf(LegacyPcmDecoder) + platform + portable else platform + portable
        }
        val all = when (preference) {
            DecoderPreference.PORTABLE_ONLY -> candidates
            DecoderPreference.PORTABLE_FIRST -> candidates + preferred + fallback
            DecoderPreference.PLATFORM_FIRST -> preferred + candidates + fallback
        }
        return all.distinct().filter { (allowBufferedLegacy || it !== LegacyPcmDecoder) && it.matches(input, probe) }
    }
    private fun openDecoder(decoder: PcmDecoder, input: AudioInput): PcmStream = try {
        decoder.open(input)
    } catch (error: LinkageError) {
        throw IOException("Codec backend ${decoder.name} is unavailable", error)
    }
    /** Explicit buffered compatibility API. Streaming hosts should use openPcm or prepare. */
    fun decodeBuffered(input: AudioInput, preference: DecoderPreference = DecoderPreference.PLATFORM_FIRST,
        observer: AudioDecodeObserver? = null): AudioDecodeResult? {
        for (decoder in candidates(input, preference)) {
            checkDecodeCancellation()
            try {
                val result = openDecoder(decoder,input).use { stream ->
                    val output = ByteArrayOutputStream()
                    val samples = IntArray(4096 * stream.format.channels)
                    val bytes = ByteArray(samples.size * 2)
                    while (true) {
                        val count = stream.read(samples, 0, samples.size)
                        if (count < 0) break
                        if (count == 0 || count % stream.format.channels != 0) throw IOException("Invalid PCM read")
                        for (i in 0 until count) {
                            bytes[i * 2] = (samples[i] shr 16).toByte()
                            bytes[i * 2 + 1] = (samples[i] shr 24).toByte()
                        }
                        output.write(bytes, 0, count * 2)
                    }
                    if (output.size() == 0) throw IOException("No decoded PCM")
                    val expected = stream.format.totalFrames
                    if (expected != null && output.size().toLong() / 2 / stream.format.channels != expected)
                        throw IOException("Incomplete decoded PCM")
                    val pcm = AudioPcmData.from16BitLittleEndian(output.toByteArray(),stream.format.sampleRate,stream.format.channels)
                    AudioDecodeResult(pcm, stream.decoderName ?: decoder.name, stream.sourceFormat)
                }
                observer?.decoded(result)
                return result
            } catch (cancel: InterruptedIOException) { throw cancel }
            catch (error: Exception) { observer?.warning(decoder.name,error) }
        }
        observer?.unsupported()
        return null
    }

    fun openPcm(input: AudioInput, preference: DecoderPreference = DecoderPreference.PLATFORM_FIRST): PcmStream =
        openPcm(input,preference,true)

    /** Streaming integrations can exclude the compatibility decoder which buffers the complete input/PCM. */
    fun openPcm(input: AudioInput, preference: DecoderPreference, allowBufferedLegacy: Boolean): PcmStream {
        var failure: Exception? = null
        for (decoder in candidates(input, preference,allowBufferedLegacy)) {
            checkDecodeCancellation()
            try { return openDecoder(decoder,input) }
            catch (cancel: InterruptedIOException) { throw cancel }
            catch (error: Exception) { if (failure == null) failure = error else failure.addSuppressed(error) }
        }
        throw IOException("No decoder accepted ${input.name}", failure)
    }

    /**
     * Package an already-decoded or synthesized, exact-length PCM stream as a
     * lazily cached WAVE source. The supplied scratch file remains host-owned.
     */
    fun openWaveSource(stream: PcmStream, scratch: File,
        output: PcmOutputOptions = PcmOutputOptions(), observer: AudioPreparationObserver? = null, cancelled: () -> Boolean = { false },
        metadata: io.github.gretchycat.infinistream.StreamMetadata = io.github.gretchycat.infinistream.StreamMetadata()
    ): AudioWaveSource = cacheWaveSource(stream, scratch, output, observer, cancelled, metadata, 4096)

    internal fun cacheWaveSource(stream: PcmStream, scratch: File, output: PcmOutputOptions,
        observer: AudioPreparationObserver?, cancelled: () -> Boolean,
        metadata: io.github.gretchycat.infinistream.StreamMetadata, cacheFrames: Int): AudioWaveSource {
        val pcm = stream.forOutput(output)
        val sourceClosed = java.util.concurrent.atomic.AtomicBoolean(false)
        try {
            if (pcm.format.totalFrames == null) throw IOException("An exact PCM length is required")
            if (cancelled()) throw InterruptedIOException("Audio preparation cancelled")
            val result = AudioPreparation(pcm.format, pcm.decoderName ?: "PCM", pcm.sourceFormat)
            val source = PcmWaveSource(pcm, scratch, { sourceClosed.get() || cancelled() }, metadata, cacheFrames) {
                observer?.prepared(it)
            }
            return AudioWaveSource(source, result, true, metadata, { sourceClosed.set(true) })
        } catch (error: Throwable) {
            runCatching { pcm.close() }
            scratch.delete()
            throw error
        }
    }

    /** Known-length PCM is pulled lazily into an explicit disk cache. An opt-out rejects full PCM preparation. */
    fun openWaveSource(input: AudioInput, scratch: File,
        preference: DecoderPreference = DecoderPreference.PLATFORM_FIRST,
        observer: AudioPreparationObserver? = null, cancelled: () -> Boolean = { false },
        metadata: io.github.gretchycat.infinistream.StreamMetadata = io.github.gretchycat.infinistream.StreamMetadata(),
        allowFullPreparation: Boolean = true,
    ): AudioWaveSource = openWaveSource(input,scratch,PcmOutputOptions(),preference,observer,cancelled,metadata,allowFullPreparation)

    /** Same decoder/fallback/cache contracts with explicitly negotiated output packing. */
    fun openWaveSource(input: AudioInput, scratch: File, output: PcmOutputOptions,
        preference: DecoderPreference = DecoderPreference.PLATFORM_FIRST,
        observer: AudioPreparationObserver? = null, cancelled: () -> Boolean = { false },
        metadata: io.github.gretchycat.infinistream.StreamMetadata = io.github.gretchycat.infinistream.StreamMetadata(),
        allowFullPreparation: Boolean = true,
    ): AudioWaveSource {
        require((input as? FileAudioInput)?.file?.canonicalFile != scratch.canonicalFile) { "PCM output must differ from source" }
        val sourceClosed = java.util.concurrent.atomic.AtomicBoolean(false)
        val isCancelled = { sourceClosed.get() || cancelled() }
        var failure: Exception? = null
        var needsFullPreparation = false
        try {
            for (decoder in candidates(input, preference)) {
                checkDecodeCancellation()
                if (isCancelled()) throw InterruptedIOException("Audio preparation cancelled")
                if (!allowFullPreparation && decoder === LegacyPcmDecoder) {
                    needsFullPreparation = true
                    continue
                }
                var stream: PcmStream? = null
                try {
                    val pcm = openDecoder(decoder, input).forOutput(output)
                    stream = pcm
                    if (pcm.format.totalFrames != null) {
                        val result = AudioPreparation(pcm.format, pcm.decoderName ?: decoder.name, pcm.sourceFormat)
                        val source = PcmWaveSource(pcm, scratch, isCancelled, metadata) { observer?.prepared(it) }
                        stream = null // Source owns the decoder from here onwards.
                        val recover: ((IOException) -> Pair<io.github.gretchycat.infinistream.ByteSource, AudioPreparation>)? =
                            if (allowFullPreparation) { error ->
                                observer?.warning(result.decoder, error)
                                val prepared = prepare(input, scratch, output, preference, observer, isCancelled)
                                io.github.gretchycat.infinistream.FileSourceResource(scratch).open() to prepared
                            } else null
                        return AudioWaveSource(source, result, true, metadata, { sourceClosed.set(true) }, recover)
                    }
                    if (!allowFullPreparation) {
                        needsFullPreparation = true
                        continue
                    }
                    val metrics = PcmSignalAccumulator()
                    val format = PcmWaveWriter.write(pcm, scratch, metrics::add, cancelled)
                    pcm.close(); stream = null
                    val result = AudioPreparation(format, pcm.decoderName ?: decoder.name, pcm.sourceFormat, metrics.finish(format))
                    observer?.prepared(result)
                    return AudioWaveSource(io.github.gretchycat.infinistream.FileSourceResource(scratch).open(), result, false, metadata)
                } catch (cancel: InterruptedIOException) { throw cancel }
                catch (error: Exception) {
                    observer?.warning(decoder.name, error)
                    if (failure == null) failure = error else failure.addSuppressed(error)
                } finally { stream?.close() }
            }
            if (needsFullPreparation) throw AudioPreparationRequiredException(input.name, failure)
            throw IOException("Unable to decode ${input.name}", failure)
        } catch (error: Throwable) { scratch.delete(); throw error }
    }

    /** Writes only to the supplied host-owned PCM staging file; failed attempts are discarded. */
    fun prepare(
        input: AudioInput,
        destination: File,
        preference: DecoderPreference = DecoderPreference.PLATFORM_FIRST,
        observer: AudioPreparationObserver? = null,
        cancelled: () -> Boolean = { false }
    ): AudioPreparation = prepare(input,destination,PcmOutputOptions(),preference,observer,cancelled)

    fun prepare(input: AudioInput, destination: File, output: PcmOutputOptions,
        preference: DecoderPreference = DecoderPreference.PLATFORM_FIRST,
        observer: AudioPreparationObserver? = null, cancelled: () -> Boolean = { false },
        maxBytes: Long = Long.MAX_VALUE
    ): AudioPreparation {
        require((input as? FileAudioInput)?.file?.canonicalFile != destination.canonicalFile) { "PCM output must differ from source" }
        try {
            if (cancelled()) throw InterruptedIOException("Audio preparation cancelled")
            var failure: Exception? = null
            for (decoder in candidates(input, preference)) {
                checkDecodeCancellation()
                if (cancelled()) throw InterruptedIOException("Audio preparation cancelled")
                try {
                    val result = openDecoder(decoder,input).forOutput(output).use { stream ->
                        val metrics = PcmSignalAccumulator()
                        val format = PcmWaveWriter.write(stream, destination, metrics::add, cancelled, maxBytes)
                        AudioPreparation(format, stream.decoderName ?: decoder.name, stream.sourceFormat, metrics.finish(format))
                    }
                    if (cancelled()) throw InterruptedIOException("Audio preparation cancelled")
                    observer?.prepared(result)
                    return result
                } catch (cancel: InterruptedIOException) {
                    destination.delete()
                    throw cancel
                } catch (error: Exception) {
                    destination.delete()
                    observer?.warning(decoder.name, error)
                    if (failure == null) failure = error else failure.addSuppressed(error)
                }
            }
            destination.delete()
            throw IOException("Unable to decode ${input.name}", failure)
        } catch (error: Exception) {
            destination.delete()
            throw error
        }
    }

    fun durationMs(input: AudioInput, preference: DecoderPreference = DecoderPreference.PLATFORM_FIRST): Long =
        openPcm(input, preference).use { stream ->
            stream.format.durationMs?.let { return it }
            val buffer = IntArray(4096 * stream.format.channels)
            var samples = 0L
            while (true) {
                val count = stream.read(buffer, 0, buffer.size)
                if (count < 0) break
                if (count == 0) throw IOException("PCM stream made no progress")
                samples += count
            }
            samples / stream.format.channels * 1000 / stream.format.sampleRate
        }
}
