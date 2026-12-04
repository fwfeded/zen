package dev.zen.launcher

import android.content.ComponentName
import android.content.Context
import android.content.pm.LauncherApps
import android.graphics.drawable.Drawable
import android.os.Process
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

data class AppEntry(val pkg:String,val component:String,val name:String,private val drawable:Lazy<Drawable>) {
    constructor(pkg:String,component:String,name:String,icon:Drawable):this(pkg,component,name,lazyOf(icon))
    constructor(pkg:String,component:String,name:String,loadIcon:()->Drawable):this(pkg,component,name,lazy(loadIcon))
    val icon:Drawable get()=drawable.value
}
class LauncherGateway(private val context:Context) {
    private val launcher=context.getSystemService(LauncherApps::class.java)
    private data class Cached(val entry:AppEntry,val version:String,val configuration:Int)
    private val cache=ConcurrentHashMap<String,Cached>()
    private val revision=AtomicLong()
    fun invalidate(packages:Set<String>){
        revision.incrementAndGet()
        cache.entries.removeIf{it.value.entry.pkg in packages}
    }
    fun apps():List<AppEntry> = PerformanceTrace.measure("apps.load") {
        val started=revision.get()
        val configuration=context.resources.configuration.hashCode()
        val result=launcher.getActivityList(null,Process.myUserHandle())
        .filter { it.componentName.packageName!=context.packageName }
        .distinctBy { it.componentName.packageName }
        .map {
            val component=it.componentName.flattenToString()
            val name=it.label.toString()
            val info=it.applicationInfo
            val version="${info.sourceDir}:${info.splitSourceDirs?.contentHashCode()}:${info.icon}"
            val old=cache[component]
            if(old!=null&&old.version==version&&old.configuration==configuration&&old.entry.name==name)old.entry
            else AppEntry(it.componentName.packageName,component,name){
                runCatching{it.getIcon(0)}.getOrNull() ?: context.packageManager.defaultActivityIcon
            }.also{entry->
                // A change arriving during a scan must not repopulate the cache with stale icons.
                if(started==revision.get())cache[component]=Cached(entry,version,configuration)
            }
        }
        .sortedBy { it.name.lowercase() }
        if(started==revision.get())cache.keys.retainAll(result.map{it.component}.toSet())
        result
    }
    fun launch(entry:AppEntry):Boolean = runCatching {
        launcher.startMainActivity(ComponentName.unflattenFromString(entry.component),Process.myUserHandle(),null,null)
    }.isSuccess
}
