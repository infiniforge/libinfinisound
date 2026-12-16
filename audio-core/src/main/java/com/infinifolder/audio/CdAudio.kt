package com.infinifolder.audio

import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.io.RandomAccessFile
import com.infinifolder.audio.stream.*
import io.github.gretchycat.infinistream.StreamMetadata

/** Byte window of unconverted little-endian stereo PCM inside a CD-compatible WAVE. */
data class CdPcmRange(val offset:Long,val length:Long)

/** Red Book track conversion through the installed codec registry; sources are borrowed read-only. */
object CdAudio {
    /** Header-free payload window; reading it requires no decoding or PCM cache. */
    fun nativePcmRange(input:AudioInput):CdPcmRange? = WavePcmDecoder.cdPcmRange(input)
    /** Classic CD-compatible WAVE/Vorbis headers; the consumer decides engine support. */
    fun nativeFileType(input: AudioInput): String? {
        val probe=input.probe()
        val bytes=probe.bytes
        if(WavePcmDecoder.matches(input,probe))return if(WavePcmDecoder.isCdCompatible(input))"WAVE" else null
        if(bytes.size>=27 && String(bytes,0,4,Charsets.US_ASCII)=="OggS") {
            val start=27+(bytes[26].toInt() and 255)
            if(start+30<=bytes.size && bytes[start]==1.toByte() && String(bytes,start+1,6,Charsets.US_ASCII)=="vorbis") {
                val channels=bytes[start+11].toInt() and 255
                var rate=0;repeat(4) {rate=rate or ((bytes[start+12+it].toInt() and 255) shl (it*8))}
                if(channels==2 && rate==44100)return "OGG"
            }
        }
        return null
    }

    /** Canonical header for a known sector-padded CD PCM timeline, without decoding samples. */
    fun waveHeader(frames:Long):ByteArray {
        require(frames>0 && frames%588==0L && frames<=(0xffffffffL-36)/4)
        return java.nio.ByteBuffer.allocate(44).order(java.nio.ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray());putInt((36+frames*4).toInt());put("WAVEfmt ".toByteArray());putInt(16)
            putShort(1);putShort(2);putInt(44100);putInt(176400);putShort(4);putShort(16)
            put("data".toByteArray());putInt((frames*4).toInt())
        }.array()
    }

    /** Known-length positional CD PCM; decodes requested blocks and never prepares a complete track. */
    fun open(input: AudioInput, scratch: File, maxBytes: Long,
        processor: AudioFileProcessor = AudioFileProcessor(),
        preference: DecoderPreference = DecoderPreference.PORTABLE_FIRST,
        cancelled: () -> Boolean = { false }, frameCountCache: File? = null,
        onLengthScan: (Long) -> Unit = {}): AudioWaveSource {
        val sourceFile=(input as? FileAudioInput)?.file?.canonicalFile
        require(sourceFile!=scratch.canonicalFile) {"CD PCM cache must differ from source"}
        require(frameCountCache==null || (frameCountCache.canonicalFile!=sourceFile && frameCountCache.canonicalFile!=scratch.canonicalFile)) {"CD length metadata must differ from source and PCM cache"}
        val options=PcmOutputOptions(bitsPerSample=16,sampleRate=44100,channels=2)
        var converted=processor.openPcm(input,preference,false).forOutput(options)
        try {
            val file=(input as? FileAudioInput)?.file
            val key="v1:16:44100:2:${file?.length()}:${file?.lastModified()}:${converted.decoderName}"
            val cached=runCatching {
                val values=frameCountCache?.takeIf {it.isFile && it.length()<4096}?.readLines()
                if(values?.getOrNull(0)==key)values.getOrNull(1)?.toLongOrNull()?.takeIf {it>0} else null
            }.getOrNull()
            val frames=converted.format.totalFrames ?: cached ?: run {
                // Some installed codecs expose no exact decoded length. Measure once
                // with bounded PCM buffers, then reopen; never write the counted PCM.
                val samples=IntArray(8192);var measured=0L
                onLengthScan(0)
                while(true) {
                    if(cancelled() || Thread.currentThread().isInterrupted)throw InterruptedIOException("CD audio length scan cancelled")
                    val n=converted.read(samples,0,samples.size)
                    if(n<0)break
                    if(n<=0 || n>samples.size || n%2!=0)throw IOException("Invalid CD audio length scan")
                    measured+=n/2
                    if(measured>(minOf(maxBytes,0xffffffffL+8)-44)/4)throw IOException("CD PCM exceeds byte budget")
                    onLengthScan(measured)
                }
                converted.close()
                if(measured<=0)throw IOException("CD audio is empty")
                converted=processor.openPcm(input,preference,false).forOutput(options)
                if(frameCountCache!=null && file!=null) {
                    frameCountCache.absoluteFile.parentFile!!.mkdirs()
                    val temp=File(frameCountCache.absoluteFile.parentFile,frameCountCache.name+"-"+java.util.UUID.randomUUID()+".tmp")
                    try {
                        temp.writeText("$key\n$measured\n")
                        java.nio.file.Files.move(temp.toPath(),frameCountCache.toPath(),java.nio.file.StandardCopyOption.REPLACE_EXISTING)
                    } finally {temp.delete()}
                }
                measured
            }
            val padded=((frames+587)/588)*588
            if(padded<=0 || padded>(minOf(maxBytes,0xffffffffL+8)-44)/4)throw IOException("CD PCM exceeds byte budget")
            return openPaddedWave(converted, scratch, frames, padded, 4096, processor, cancelled)
        } catch(error:Throwable) {converted.close();scratch.delete();throw error}
    }

    /**
     * Open a track on the disc's published timeline. Unknown durations are learned only at
     * playback EOF. The decoder runs on demand and any short tail is padded with silence.
     */
    fun openForPlayback(input: AudioInput, scratch: File, publishedFrames: Long,
        processor: AudioFileProcessor = AudioFileProcessor(),
        preference: DecoderPreference = DecoderPreference.PORTABLE_FIRST,
        cancelled: () -> Boolean = { false }, onLength: (Long) -> Unit = {}): AudioWaveSource {
        require(publishedFrames in 1..(0xffffffffL - 36) / 4 && publishedFrames % 588 == 0L)
        require((input as? FileAudioInput)?.file?.canonicalFile != scratch.canonicalFile) {
            "CD PCM cache must differ from source"
        }
        val pcm = processor.openPcm(input, preference, false)
            .forOutput(PcmOutputOptions(bitsPerSample = 16, sampleRate = 44100, channels = 2))
        try {
            val frames = pcm.format.totalFrames
            val source = openPaddedWave(pcm, scratch, frames, publishedFrames, 1024, processor, cancelled, onLength)
            try { if (frames != null) onLength(frames) }
            catch (error: Throwable) { source.close(); throw error }
            return source
        } catch (error: Throwable) {
            pcm.close()
            scratch.delete()
            throw error
        }
    }

    private fun openPaddedWave(pcm: PcmStream, scratch: File, frames: Long?, padded: Long,
        cacheFrames: Int, processor: AudioFileProcessor, cancelled: () -> Boolean,
        onLength: (Long) -> Unit = {}): AudioWaveSource {
        open class Pad : PcmStream {
            override val format = pcm.format.copy(totalFrames = padded)
            override val decoderName get() = pcm.decoderName
            override val sourceFormat get() = pcm.sourceFormat
            var position = 0L
            private var end = frames?.coerceAtMost(padded)

            override fun read(samples: IntArray, offset: Int, length: Int): Int {
                if (position >= padded) return -1
                val contentEnd = end ?: padded
                if (position < contentEnd) {
                    val requested = minOf(length.toLong(), (contentEnd - position) * 2).toInt()
                    val count = pcm.read(samples, offset, requested)
                    if (count in 1..requested && count % 2 == 0) {
                        position += count / 2
                        return count
                    }
                    if (count != -1 || end != null) throw IOException("Incomplete decoded CD audio")
                    end = position
                    onLength(position)
                }
                val count = minOf(length / 2L, padded - position).toInt() * 2
                java.util.Arrays.fill(samples, offset, offset + count, 0)
                position += count / 2
                return count
            }

            override fun close() = pcm.close()
        }
        val stream = if (frames != null && pcm is FrameSeekablePcmStream) object : Pad(), FrameSeekablePcmStream {
            override fun seekToFrame(frame: Long) {
                require(frame in 0..padded)
                pcm.seekToFrame(minOf(frame, frames))
                position = frame
            }
        } else Pad()
        val directory = scratch.absoluteFile.parentFile!!
        directory.mkdirs()
        return processor.cacheWaveSource(stream, scratch, PcmOutputOptions(), null, {
            if (directory.usableSpace < 16 * 1024 * 1024) throw InterruptedIOException("Not enough space for CD PCM cache")
            cancelled()
        }, StreamMetadata(), cacheFrames)
    }

    fun prepare(input: AudioInput, destination: File, maxBytes: Long,
        processor: AudioFileProcessor = AudioFileProcessor(),
        preference: DecoderPreference = DecoderPreference.PLATFORM_FIRST,
        cancelled: () -> Boolean = { false }): File {
        require((input as? FileAudioInput)?.file?.canonicalFile != destination.canonicalFile) { "CD audio output must differ from source" }
        require(!destination.exists()) { "CD audio destination already exists" }
        val parent=destination.absoluteFile.parentFile!!
        parent.mkdirs()
        require(destination.createNewFile()) { "CD audio destination already exists" }
        try {
            processor.prepare(input,destination,PcmOutputOptions(bitsPerSample=16,sampleRate=44100,channels=2),
                preference,cancelled={
                    if(parent.usableSpace<1024*1024) throw InterruptedIOException("Not enough space for CD audio")
                    cancelled()
                },maxBytes=maxBytes)
            RandomAccessFile(destination,"rw").use { out ->
                val data=out.length()-44
                val padded=((data+2351)/2352)*2352
                if(padded+44>maxBytes || padded+36>0xffffffffL) throw IOException("CD audio exceeds byte budget")
                if(cancelled() || Thread.currentThread().isInterrupted) throw InterruptedIOException("CD audio conversion cancelled")
                out.seek(out.length())
                out.write(ByteArray((padded-data).toInt()))
                fun le32(value: Long) { repeat(4) {out.write((value ushr (8*it)).toInt() and 255)} }
                out.seek(4);le32(padded+36)
                out.seek(40);le32(padded)
            }
            return destination
        } catch(error: Exception) {
            destination.delete()
            throw error
        }
    }
}
