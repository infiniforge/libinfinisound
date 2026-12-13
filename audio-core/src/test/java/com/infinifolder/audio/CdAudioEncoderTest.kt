package com.infinifolder.audio

import com.infinifolder.audio.encode.CdAudioEncoder
import com.infinifolder.audio.stream.*
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.nio.file.Files
import kotlin.math.sin

class CdAudioEncoderTest {
 private fun pcm(frames:Int,kind:Int)=ByteArray(frames*4).apply {
  val random=java.util.Random(73)
  for(i in 0 until frames*2) {
   val sample=when(kind) {0->0;1->if(i%2==0)-32768 else 32767;2->random.nextInt(65536)-32768;else->(sin(i*.031)*30000).toInt()}
   this[i*2]=sample.toByte();this[i*2+1]=(sample shr 8).toByte()
  }
 }
 @Test fun flacRoundTripsBitsAcrossShortBlocksRiceVerbatimAndFrameNumbers() {
  for((frames,kind) in listOf(1 to 0,17 to 1,9001 to 2,44137 to 3,528385 to 0)) {
   val source=pcm(frames,kind);val file=Files.createTempFile("encoded-",".flac").toFile()
   try {
    CdAudioEncoder.encode(ByteArrayInputStream(source),file,frames.toLong(),CdAudioEncoder.Format.FLAC) {_,_->}
    FlacPcmDecoder.open(MemoryAudioInput(file.readBytes(),"encoded.flac")).use {stream ->
     assertEquals(frames.toLong(),stream.format.totalFrames)
     val buffer=IntArray(2048);var at=0
     while(true) {val n=stream.read(buffer,0,buffer.size);if(n<0)break;assertTrue(n>0)
      for(i in 0 until n){val expected=((source[at*2].toInt() and 255) or (source[at*2+1].toInt() shl 8)).toShort().toInt() shl 16;assertEquals(expected,buffer[i]);at++}}
     assertEquals(frames*2,at)
    }
   }finally {file.delete()}
  }
 }
 @Test fun mp3ContainsTimingTagAndDecodesToOriginalFrameCount() {
  val frames=44137;val file=Files.createTempFile("encoded-",".mp3").toFile()
  try {
   CdAudioEncoder.encode(ByteArrayInputStream(pcm(frames,3)),file,frames.toLong(),CdAudioEncoder.Format.MP3) {_,_->}
   MpegPcmDecoder.open(MemoryAudioInput(file.readBytes(),"encoded.mp3")).use {stream ->
    val buffer=IntArray(4096);var samples=0L
    while(true){val n=stream.read(buffer,0,buffer.size);if(n<0)break;assertTrue(n>0);samples+=n}
    assertEquals(frames*2L,samples)
   }
  }finally {file.delete()}
 }
 @Test fun truncatedInputNeverPublishesAnEncodedFile() {
  val file=Files.createTempFile("encoded-",".flac").toFile()
  try {CdAudioEncoder.encode(ByteArrayInputStream(byteArrayOf(0)),file,100,CdAudioEncoder.Format.FLAC) {_,_->};fail("Expected truncation failure")}
  catch(expected:java.io.EOFException){assertFalse(file.exists())}
 }
}
