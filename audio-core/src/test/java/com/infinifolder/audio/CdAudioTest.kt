package com.infinifolder.audio
import com.infinifolder.audio.stream.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.io.*
class CdAudioTest {
 @get:Rule val temp=TemporaryFolder()
 private fun source():File {
  val file=temp.newFile("mono.wav")
  val stream=object:PcmStream {
   override val format=PcmFormat(22050,1,1000,24)
   var left=1000
   override fun read(samples:IntArray,offset:Int,length:Int):Int {
    if(left==0)return -1
    val n=minOf(left,length);repeat(n){samples[offset+it]=0x12345600};left-=n;return n
   }
   override fun close() {}
  }
  PcmWaveWriter.write(stream,file)
  return file
 }
 @Test fun cdHeadersExposeExactSilenceCapableTimelineWithoutDecoding() {
  val header=CdAudio.waveHeader(588)
  assertEquals(44,header.size)
  val input=MemoryAudioInput(header+ByteArray(2352),"pending.wav")
  assertEquals("WAVE",CdAudio.nativeFileType(input))
  assertEquals(CdPcmRange(44,2352),CdAudio.nativePcmRange(input))
  for(frames in listOf(0L,587L,Long.MAX_VALUE))try {CdAudio.waveHeader(frames);fail()}catch(expected:IllegalArgumentException){}
 }
 @Test fun convertsRateChannelsAndPrecisionAndPadsCdSectors() {
  val file=source();val original=file.readBytes();val output=File(temp.root,"cd.wav")
  CdAudio.prepare(FileAudioInput(file),output,100000,preference=DecoderPreference.PORTABLE_ONLY)
  assertEquals(0,(output.length()-44)%2352)
  AudioFileProcessor().openPcm(FileAudioInput(output),DecoderPreference.PORTABLE_ONLY).use {
   assertEquals(44100,it.format.sampleRate);assertEquals(2,it.format.channels);assertEquals(16,it.format.bitsPerSample)
   assertEquals(2352L,it.format.totalFrames)
  }
  assertArrayEquals(original,file.readBytes())
 }
 @Test fun byteLimitCancellationAndExistingOutputPreserveSources() {
  val file=source();val original=file.readBytes();val output=File(temp.root,"cd.wav")
  try {CdAudio.prepare(FileAudioInput(file),output,100,preference=DecoderPreference.PORTABLE_ONLY);fail()}catch(expected:IOException){}
  assertFalse(output.exists())
  try {CdAudio.prepare(FileAudioInput(file),output,100000,preference=DecoderPreference.PORTABLE_ONLY,cancelled={true});fail()}catch(expected:InterruptedIOException){}
  assertFalse(output.exists());assertArrayEquals(original,file.readBytes())
  output.writeText("keep")
  try {CdAudio.prepare(FileAudioInput(file),output,100000);fail()}catch(expected:IllegalArgumentException){}
  assertEquals("keep",output.readText())
 }
 @Test fun positionalCdAudioKeepsLongTracksLazyAndSeeksWithoutDecodingThePrefix() {
  val source=temp.newFile("long.wav")
  val frames=44100L*600
  RandomAccessFile(source,"rw").use {out ->
   fun le16(n:Int) {repeat(2){out.write(n ushr (it*8) and 255)}}
   fun le32(n:Long) {repeat(4){out.write((n ushr (it*8)).toInt() and 255)}}
   out.writeBytes("RIFF");le32(36+frames*4);out.writeBytes("WAVEfmt ");le32(16);le16(1);le16(2);le32(44100);le32(176400);le16(4);le16(16);out.writeBytes("data");le32(frames*4)
   out.setLength(44+frames*4)
  }
  val scratch=File(temp.root,"lazy.cache")
  CdAudio.open(FileAudioInput(source),scratch,200000000,preference=DecoderPreference.PORTABLE_ONLY).use {wave ->
   assertTrue(wave.progressive)
   assertTrue(scratch.length()<wave.metadata.length!!)
   assertEquals(0,wave.preparation.format.totalFrames!!%588)
   val bytes=ByteArray(64)
   assertEquals(64,wave.readAt(44+4*44100L*590,bytes,0,64))
   assertTrue(wave.metadata.attributes.getValue("cachedPcmBytes").toLong()<100000)
   assertTrue(wave.metadata.attributes.getValue("decoderFrameSeeks").toLong()>0)
  }
  assertEquals(44+frames*4,source.length())
 }
 @Test fun nativePcmWindowExcludesContainerHeadersAndMetadata() {
  val source=temp.newFile("stereo.wav")
  val stream=object:PcmStream {
   override val format=PcmFormat(44100,2,1176,16)
   var left=2352
   override fun read(samples:IntArray,offset:Int,length:Int):Int {if(left==0)return -1;val n=minOf(left,length);repeat(n){samples[offset+it]=0x12340000};left-=n;return n}
   override fun close() {}
  }
  PcmWaveWriter.write(stream,source)
  val encoded=source.readBytes()
  val junk="JUNK".toByteArray()+byteArrayOf(8,0,0,0)+ByteArray(8)
  val expanded=encoded.copyOfRange(0,36)+junk+encoded.copyOfRange(36,encoded.size)
  val riff=expanded.size-8;repeat(4){expanded[4+it]=(riff ushr (it*8)).toByte()};source.writeBytes(expanded)
  val original=source.readBytes();val range=CdAudio.nativePcmRange(FileAudioInput(source))!!
  assertEquals(60L,range.offset);assertEquals(4704L,range.length)
  assertEquals(0x34,original[range.offset.toInt()].toInt() and 255);assertEquals(0x12,original[range.offset.toInt()+1].toInt() and 255)
  assertNull(CdAudio.nativePcmRange(FileAudioInput(source())))
  assertArrayEquals(original,source.readBytes())
 }
 @Test fun emptyUnknownLengthAudioFailsWithoutCreatingAPcmFile() {
  var closed=false;var read=0
  val decoder=object:PcmDecoder {
   override val name="UnknownLength"
   override fun matches(input:AudioInput,probe:AudioProbe)=true
   override fun open(input:AudioInput)=object:PcmStream {
    override val format=PcmFormat(44100,2,null,16)
    override fun read(samples:IntArray,offset:Int,length:Int):Int {read++;return -1}
    override fun close() {closed=true}
   }
  }
  val scratch=File(temp.root,"no-full-decode.wav")
  try {CdAudio.open(MemoryAudioInput(byteArrayOf(1),"test.unknown"),scratch,100000,AudioFileProcessor(listOf(decoder)),DecoderPreference.PLATFORM_FIRST);fail()}catch(expected:IOException){}
  assertTrue(closed);assertEquals(1,read);assertFalse(scratch.exists())
 }
 @Test fun nativeVorbisRequiresCdRateAndStereo() {
  fun header(rate:Int,channels:Int):ByteArray {
   val bytes=ByteArray(58);"OggS".toByteArray().copyInto(bytes);bytes[26]=1;bytes[27]=30;bytes[28]=1;"vorbis".toByteArray().copyInto(bytes,29);bytes[39]=channels.toByte()
   repeat(4){bytes[40+it]=(rate ushr (it*8)).toByte()};return bytes
  }
  assertEquals("OGG",CdAudio.nativeFileType(MemoryAudioInput(header(44100,2),"track.ogg")))
  assertNull(CdAudio.nativeFileType(MemoryAudioInput(header(22050,1),"track.ogg")))
 }
 @Test fun measuredLengthsAreCachedWithoutSavingTheCountedPcm() {
  val encoded=temp.newFile("finite.unknown").apply {writeBytes(byteArrayOf(1))}
  val proof=File(temp.root,"length.txt")
  var scans=0;var opens=0
  val decoder=object:PcmDecoder {
   override val name="CountedFinite"
   override fun matches(input:AudioInput,probe:AudioProbe)=true
   override fun open(input:AudioInput):PcmStream {
    opens++
    return object:PcmStream {
     override val format=PcmFormat(44100,2,null,16)
     var left=10000
     override fun read(samples:IntArray,offset:Int,length:Int):Int {
      if(left==0)return -1
      val n=minOf(left,length/2);repeat(n*2){samples[offset+it]=0x12340000};left-=n;return n*2
     }
     override fun close() {}
    }
   }
  }
  val processor=AudioFileProcessor(listOf(decoder))
  for(i in 1..2) {
   val scratch=File(temp.root,"cache$i.wav")
   CdAudio.open(FileAudioInput(encoded),scratch,100000,processor,DecoderPreference.PLATFORM_FIRST,
    frameCountCache=proof,onLengthScan={if(it==0L)scans++}).use {wave ->
    assertTrue(wave.progressive);assertTrue(scratch.length()<wave.metadata.length!!)
   }
  }
  assertEquals(1,scans);assertEquals(3,opens);assertTrue(proof.length()<4096)
 }
 @Test fun playbackPublishesUnknownLengthPcmBeforeReachingTheEnd() {
  val sourceFrames = 1200
  var decoded = 0
  var opens = 0
  val lengths = mutableListOf<Long>()
  val decoder = object : PcmDecoder {
   override val name = "UnknownLengthPlayback"
   override fun matches(input: AudioInput, probe: AudioProbe) = true
   override fun open(input: AudioInput): PcmStream {
    opens++
    return object : PcmStream {
     override val format = PcmFormat(44100, 2, null, 16)
     override fun read(samples: IntArray, offset: Int, length: Int): Int {
      val count = minOf(length / 2, sourceFrames - decoded)
      if (count == 0) return -1
      java.util.Arrays.fill(samples, offset, offset + count * 2, 0x12340000)
      decoded += count
      return count * 2
     }
     override fun close() {}
    }
   }
  }
  val declaredFrames = 5880L
  val scratch = File(temp.root, "streaming.wav")
  CdAudio.openForPlayback(MemoryAudioInput(byteArrayOf(1), "track.unknown"), scratch, declaredFrames,
   AudioFileProcessor(listOf(decoder)), DecoderPreference.PLATFORM_FIRST, onLength = { lengths.add(it) }).use { wave ->
   val sample = ByteArray(4)
   val expected = byteArrayOf(0x34, 0x12, 0x34, 0x12)
   assertEquals(44 + declaredFrames * 4, wave.metadata.length)
   assertEquals(4, wave.readAt(44, sample, 0, 4))
   assertArrayEquals(expected, sample)
   assertTrue(decoded in 1 until sourceFrames)
   assertTrue(lengths.isEmpty())
   assertEquals(1, opens)
   assertEquals(4, wave.readAt(44L + (sourceFrames - 1) * 4, sample, 0, 4))
   assertArrayEquals(expected, sample)
   assertEquals(4, wave.readAt(44L + sourceFrames * 4, sample, 0, 4))
   assertArrayEquals(ByteArray(4), sample)
   assertEquals(listOf(sourceFrames.toLong()), lengths)
  }
 }
 @Test fun positionalPreparationCannotOverwriteItsEncodedSource() {
  val file=source();val original=file.readBytes()
  try {CdAudio.open(FileAudioInput(file),file,100000);fail()}catch(expected:IllegalArgumentException){}
  try {CdAudio.open(FileAudioInput(file),File(temp.root,"cache.wav"),100000,frameCountCache=file);fail()}catch(expected:IllegalArgumentException){}
  assertArrayEquals(original,file.readBytes())
 }
}
