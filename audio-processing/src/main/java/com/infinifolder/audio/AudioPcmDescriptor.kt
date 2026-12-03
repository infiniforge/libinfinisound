package com.infinifolder.audio

import android.content.Context
import android.os.Handler
import android.os.ParcelFileDescriptor
import android.os.ProxyFileDescriptorCallback
import android.os.storage.StorageManager
import android.system.ErrnoException
import android.system.OsConstants

/** Android file projection for a caller-owned positional PCM view, with no encoded-file staging. */
object AudioPcmDescriptor {
    fun openReadOnly(context:Context,length:Long,handler:Handler,
        readAt:(Long,ByteArray,Int)->Int,onError:(Exception,Long,Int)->Unit={_,_,_->}):ParcelFileDescriptor {
        require(length>=0)
        val callback=object:ProxyFileDescriptorCallback() {
            override fun onGetSize()=length
            override fun onRead(offset:Long,size:Int,data:ByteArray):Int {
                if(offset<0 || size<0 || size>data.size)throw ErrnoException("PCM byte range",OsConstants.EINVAL)
                if(size==0 || offset>=length)return 0
                val requested=minOf(size.toLong(),length-offset).toInt()
                try {
                    val count=readAt(offset,data,requested)
                    if(count<0 || count>requested)throw java.io.IOException("Invalid PCM positional read")
                    if(count==0)throw java.io.EOFException("PCM view ended before its declared length")
                    return count
                } catch(error:Exception) {
                    onError(error,offset,requested)
                    throw ErrnoException("PCM view read",OsConstants.EIO,error)
                }
            }
            override fun onWrite(offset:Long,size:Int,data:ByteArray):Int=throw ErrnoException("PCM view is read-only",OsConstants.EBADF)
            override fun onRelease() {} // The caller retains PCM/cache ownership until its output closes.
        }
        return (context.getSystemService(Context.STORAGE_SERVICE) as StorageManager)
            .openProxyFileDescriptor(ParcelFileDescriptor.MODE_READ_ONLY,callback,handler)
    }
}
