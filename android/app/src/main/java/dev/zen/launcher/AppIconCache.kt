package dev.zen.launcher

import android.graphics.Bitmap
import android.util.LruCache
import androidx.core.graphics.drawable.toBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal object AppIconCache {
    private data class Key(val entry:AppEntry,val pixels:Int)
    private val cache=object:LruCache<Key,Bitmap>(4*1024*1024){
        override fun sizeOf(key:Key,value:Bitmap)=value.allocationByteCount
    }
    private val rasterLock=Mutex()
    fun peek(entry:AppEntry,pixels:Int):Bitmap?=cache.get(Key(entry,pixels))
    suspend fun load(entry:AppEntry,pixels:Int):Bitmap=withContext(Dispatchers.Default){
        rasterLock.withLock{
            val key=Key(entry,pixels)
            cache.get(key)?:PerformanceTrace.measure("icon.raster"){
                entry.icon.toBitmap(pixels,pixels).also{cache.put(key,it)}
            }
        }
    }
}
