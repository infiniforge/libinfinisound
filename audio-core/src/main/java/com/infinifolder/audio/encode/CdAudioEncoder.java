package com.infinifolder.audio.encode;

import java.io.*;
import java.security.*;
import de.sciss.jump3r.mp3.*;
import de.sciss.jump3r.mpg.MPGLib;
import de.sciss.jump3r.mpg.Common;
import de.sciss.jump3r.mpg.Interface;

/** Streaming CD audio export. Input is borrowed signed 16-bit LE stereo, 44,100 Hz.
 * FLAC uses RFC 9639 independent-channel constant/fixed-order-2/verbatim subframes.
 * MP3 uses the public Jump3r/LAME APIs with a patched delay/padding tag. */
public final class CdAudioEncoder {
 public enum Format { MP3, FLAC }
 public interface Progress { void update(long frames,long total)throws IOException; }
 private CdAudioEncoder() {}
 public static void encode(InputStream input,File output,long frames,Format format,Progress progress)throws IOException {
  if(frames<=0 || frames>Integer.MAX_VALUE)throw new IOException("Invalid CD sample count");
  try {if(format==Format.FLAC)flac(input,output,frames,progress);else mp3(input,output,frames,progress);}
  catch(IOException|RuntimeException error){output.delete();throw error;}
 }
 private static void read(InputStream in,byte[] data,int length)throws IOException {
  for(int n=0;n<length;) {if(Thread.currentThread().isInterrupted())throw new InterruptedIOException("Audio export cancelled");int got=in.read(data,n,length-n);if(got<=0)throw new EOFException("Truncated CD audio");n+=got;}
 }
 private static int sample(byte[] b,int at){return (short)((b[at]&255)|(b[at+1]<<8));}
 private static void mp3(InputStream input,File output,long frames,Progress progress)throws IOException {
  Lame lame=new Lame(); GainAnalysis ga=new GainAnalysis(); BitStream bs=new BitStream();
  Presets presets=new Presets();QuantizePVT qp=new QuantizePVT();Quantize q=new Quantize();
  VBRTag tag=new VBRTag();Version version=new Version();ID3Tag id3=new ID3Tag();
  Reservoir reservoir=new Reservoir();Takehiro takehiro=new Takehiro();
  MPGLib mpg=new MPGLib();Interface intf=new Interface();Common common=new Common();
  lame.setModules(ga,bs,presets,qp,q,tag,version,id3,mpg);bs.setModules(ga,mpg,version,tag);
  id3.setModules(bs,version);presets.setModules(lame);q.setModules(bs,reservoir,qp,takehiro);
  qp.setModules(takehiro,reservoir,lame.enc.psy);reservoir.setModules(bs);takehiro.setModules(qp);
  tag.setModules(lame,bs,version);mpg.setModules(intf,common);intf.setModules(tag,common);
  LameGlobalFlags flags=lame.lame_init();flags.num_channels=2;flags.in_samplerate=44100;flags.out_samplerate=44100;
  flags.num_samples=(int)frames;flags.mode=MPEGMode.JOINT_STEREO;flags.brate=320;flags.quality=2;
  flags.bWriteVbrTag=true;flags.write_id3tag_automatic=false;id3.id3tag_init(flags);
  try {
   if(lame.lame_init_params(flags)<0)throw new IOException("Cannot initialize MP3 encoder");
   byte[] pcm=new byte[4096*4],encoded=new byte[16384];int[] left=new int[4096],right=new int[4096];
   try(OutputStream out=new BufferedOutputStream(new FileOutputStream(output))) {
    for(long done=0;done<frames;) {
     int n=(int)Math.min(4096,frames-done);read(input,pcm,n*4);
     for(int i=0;i<n;i++){left[i]=sample(pcm,i*4)<<16;right[i]=sample(pcm,i*4+2)<<16;}
     int bytes=lame.lame_encode_buffer_int(flags,left,right,n,encoded,0,encoded.length);
     if(bytes<0)throw new IOException("MP3 encoding failed: "+bytes);out.write(encoded,0,bytes);done+=n;progress.update(done,frames);
    }
    int bytes=lame.lame_encode_flush(flags,encoded,0,encoded.length);
    if(bytes<0)throw new IOException("MP3 flush failed");out.write(encoded,0,bytes);
   }
   byte[] header=new byte[16384];int count=tag.getLameTagFrame(flags,header);
   if(count<=0 || count>header.length)throw new IOException("MP3 timing tag unavailable");
   try(RandomAccessFile file=new RandomAccessFile(output,"rw")){file.write(header,0,count);}
  } finally {lame.lame_close(flags);}
 }
 private static void flac(InputStream input,File output,long frames,Progress progress)throws IOException {
  final MessageDigest md5;try {md5=MessageDigest.getInstance("MD5");}catch(NoSuchAlgorithmException e){throw new IOException(e);}
  try(RandomAccessFile file=new RandomAccessFile(output,"rw")) {
   file.setLength(0);file.writeBytes("fLaC");file.writeInt(0x80000022);file.writeShort(16);file.writeShort(4096);
   file.write(new byte[6]);file.writeLong((44100L<<44)|(1L<<41)|(15L<<36)|frames);file.write(new byte[16]);
   byte[] pcm=new byte[4096*4];int[][] values=new int[2][4096];int number=0;
   for(long done=0;done<frames;) {
    int n=(int)Math.min(4096,frames-done);read(input,pcm,n*4);md5.update(pcm,0,n*4);
    for(int i=0;i<n;i++){values[0][i]=sample(pcm,i*4);values[1][i]=sample(pcm,i*4+2);}
    ByteArrayOutputStream frame=new ByteArrayOutputStream();frame.write(0xff);frame.write(0xf8);frame.write(0x79);frame.write(0x18);
    utf(frame,number++);frame.write((n-1)>>8);frame.write(n-1);frame.write(crc(frame.toByteArray(),8));
    Bits bits=new Bits(frame);subframe(bits,values[0],n);subframe(bits,values[1],n);bits.finish();
    byte[] data=frame.toByteArray();file.write(data);file.writeShort(crc(data,16));done+=n;progress.update(done,frames);
   }
   file.seek(26);file.write(md5.digest());
  }
 }
 private static void utf(ByteArrayOutputStream out,int value) {
  if(value<128){out.write(value);return;}int count=2;while(count<6 && value>=(1L<<(5*count+1)))count++;
  out.write((0xff<<(8-count)) | (value>>>(6*(count-1))));
  for(int i=count-2;i>=0;i--)out.write(0x80|((value>>>(6*i))&63));
 }
 private static int crc(byte[] bytes,int width) {
  int value=0,poly=width==8?7:0x8005,mask=(1<<width)-1;
  for(byte b:bytes){value^=(b&255)<<(width-8);for(int i=0;i<8;i++)value=((value<<1)^((value&(1<<(width-1)))!=0?poly:0))&mask;}
  return value;
 }
 private static void subframe(Bits bits,int[] data,int n) {
  boolean same=true;for(int i=1;i<n;i++)if(data[i]!=data[0]){same=false;break;}
  if(same){bits.put(0,8);bits.put(data[0],16);return;}
  int best=0;long cost=Long.MAX_VALUE;
  if(n>2)for(int k=0;k<15;k++){long c=32+10;for(int i=2;i<n;i++){int r=data[i]-2*data[i-1]+data[i-2];long u=((long)r<<1)^(r>>31);c+=1+k+(u>>k);}if(c<cost){cost=c;best=k;}}
  if(cost>=n*16L){bits.put(2,8);for(int i=0;i<n;i++)bits.put(data[i],16);return;}
  bits.put(0x14,8);bits.put(data[0],16);bits.put(data[1],16);bits.put(0,6);bits.put(best,4);
  for(int i=2;i<n;i++){int r=data[i]-2*data[i-1]+data[i-2];int u=(r<<1)^(r>>31);for(int q=u>>>best;q>0;q--)bits.put(0,1);bits.put(1,1);bits.put(u,best);}
 }
 private static final class Bits {
  final ByteArrayOutputStream out;int value,count;
  Bits(ByteArrayOutputStream out){this.out=out;}
  void put(int v,int n){for(int i=n-1;i>=0;i--){value=(value<<1)|((v>>>i)&1);if(++count==8){out.write(value);count=0;value=0;}}}
  void finish(){if(count!=0)put(0,8-count);}
 }
}
