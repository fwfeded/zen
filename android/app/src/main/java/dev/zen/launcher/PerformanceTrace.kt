package dev.zen.launcher

import android.os.SystemClock
import android.os.Trace

/** Bounded local timing samples. Keys are fixed code paths; no user data is recorded. */
internal object PerformanceTrace {
    private val samples=linkedMapOf<String,ArrayDeque<Long>>()
    fun <T> measure(name:String,work:()->T):T {
        val start=SystemClock.elapsedRealtimeNanos()
        Trace.beginSection("Zen:$name")
        return try{work()}finally{
            Trace.endSection()
            val ns=SystemClock.elapsedRealtimeNanos()-start
            synchronized(samples){
                val values=samples.getOrPut(name){ArrayDeque()}
                if(values.size==64)values.removeFirst()
                values.addLast(ns)
            }
        }
    }
    fun snapshot():Map<String,List<Long>> = synchronized(samples){samples.mapValues{it.value.toList()}}
}
