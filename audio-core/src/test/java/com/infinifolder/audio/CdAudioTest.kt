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
}
