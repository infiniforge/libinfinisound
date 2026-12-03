package com.infinifolder.audio

import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.io.RandomAccessFile
import com.infinifolder.audio.stream.FileAudioInput

/** Red Book track conversion through the installed codec registry; sources are borrowed read-only. */
object CdAudio {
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
