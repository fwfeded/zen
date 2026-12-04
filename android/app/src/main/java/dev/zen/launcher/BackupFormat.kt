package dev.zen.launcher

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.io.ByteArrayOutputStream
import java.time.LocalDate
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import java.util.zip.ZipEntry

@Serializable internal data class BackupManifest(
    val format:String="zen-backup",val version:Int=2,val createdAt:Long,
    val appVersion:String,val language:String="",val state:AppState
)
internal data class PreparedBackup(val manifest:BackupManifest,val themes:Map<String,File>,val directory:File)

internal object BackupFormat {
    const val MAX_BYTES=256L*1024*1024
    private const val MAX_MANIFEST=8*1024*1024
    private val json=Json{encodeDefaults=true}
    private val cardId=Regex("card-[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}")
    private val themePath=Regex("themes/(card-[a-f0-9-]{36})\\.zentheme")
    private val packageName=Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+")
    fun activeWork(s:AppState)=s.timer.status in setOf("running","paused")||s.goals.any{it.active}
    fun remapThemes(s:AppState,cards:List<InstalledTheme>):AppState {
        require(cards.size==s.themeCards.size)
        val ids=s.themeCards.map{it.id}.zip(cards.map{it.id}).toMap()
        fun scope(key:String):String {val head=key.substringBefore('/');return (ids[head]?:head)+key.removePrefix(head)}
        return s.copy(themeCards=cards,settings=s.settings.copy(theme=ids[s.settings.theme]?:s.settings.theme),
            quoteEdits=s.quoteEdits.map{it.copy(scope=scope(it.scope))},copyIndices=s.copyIndices.mapKeys{scope(it.key)})
    }
    fun snapshot(state:AppState,language:String,createdAt:Long,appVersion:String):BackupManifest {
        val ms=state.settings.focusDurationSeconds*1000L
        return BackupManifest(createdAt=createdAt,appVersion=appVersion,language=language,state=PlanningTools.migrate(state).copy(
            settings=state.settings.copy(todoOverlay=false),
            timer=Timer(durationMs=ms,remainingMs=ms),usage=UsageCursor(),
            goals=state.goals.map{it.copy(active=false,notified=false)},monitorMessage="",recoveryNote="",
            // Keep a deliberately chosen city, never a stale automatic location or retry timer.
            weather=if(state.weather.mode=="manual")Weather(city=state.weather.city,mode="manual")else Weather()
        ))
    }
    private fun validate(m:BackupManifest){
        require(m.format=="zen-backup"&&m.version in 1..2&&m.createdAt>=0&&m.appVersion.length<=100){"version"}
        require(m.language in setOf("","en","zh-CN","zh-TW")){"language"}
        val s=m.state;val p=s.settings
        require(s.schemaVersion==1){"version"}
        require(s.themeCards.size<=20&&s.themeCards.map{it.id}.distinct().size==s.themeCards.size){"themes"}
        s.themeCards.forEach{require(cardId.matches(it.id)){"themes"};ThemeCardFormat.validate(it.card)}
        val allowedThemes=ThemeCardFormat.builtins+s.themeCards.map{it.id}
        require(p.theme in allowedThemes&&p.phase in setOf("auto","day","night")&&p.category in setOf("scene","focus","rest")){"settings"}
        fun duration(minutes:Int,seconds:Int?)=minutes in 1..1440&&(seconds==null||seconds in 1..MAX_DURATION_SECONDS)
        require(duration(p.focusMinutes,p.focusSeconds)&&duration(p.restMinutes,p.restSeconds)&&duration(p.snoozeMinutes,p.snoozeSeconds)){"duration"}
        require(p.homeIconDp in 24..64&&p.timerRepeatSeconds in setOf(0,3,5,10)){"settings"}
        require(p.favorites.size<=4&&p.favorites.distinct().size==p.favorites.size){"favorites"}
        require(p.reminderPackages.size<=2000&&p.priorityPackages.size<=2000){"packages"}
        require((p.favorites+p.reminderPackages+p.priorityPackages).all{it.length<=255&&packageName.matches(it)}){"packages"}
        require(p.rhythms.size<=500&&p.rhythms.map{it.id}.distinct().size==p.rhythms.size){"rhythms"}
        require(p.rhythms.all{it.id.length in 1..128&&duration(it.focus,it.focusSeconds)&&duration(it.rest,it.restSeconds)}){"rhythms"}
        require(s.todos.size<=50_000&&s.todos.map{it.id}.distinct().size==s.todos.size){"todos"}
        s.todos.forEach{require(it.id.length in 1..128&&it.text.isNotBlank()&&it.text.length<=80&&it.nextStep.length<=120){"todos"};if(it.date.isNotEmpty())date(it.date)}
        require(s.planningVersion in 0..1){"version"}
        require(s.planLists.size<=500&&s.planLists.map{it.id}.distinct().size==s.planLists.size){"lists"}
        s.planLists.forEach{require(it.id.length in 1..128&&it.name.trim().length in 1..40){"lists"}}
        require(s.notes.size<=PlanningTools.MAX_NOTES&&s.notes.map{it.id}.distinct().size==s.notes.size){"notes"}
        require(s.notes.sumOf{it.body.length.toLong()}<=PlanningTools.MAX_NOTE_TOTAL){"notes"}
        s.notes.forEach{require(it.id.length in 1..128&&it.body.length<=PlanningTools.MAX_NOTE_LENGTH&&it.updatedAt>=0){"notes"}}
        require((s.todos.mapNotNull{it.listId}+s.notes.mapNotNull{it.listId}+s.notes.mapNotNull{it.taskId}).all{it.length in 1..128}){"references"}
        require(s.daily.size<=50_000&&s.daily.values.all{it>=0}&&runCatching{s.daily.values.fold(0L){a,b->Math.addExact(a,b)}}.isSuccess){"statistics"}
        s.daily.keys.forEach{date(it)}
        require(s.goals.size<=2000&&s.goals.map{it.id}.distinct().size==s.goals.size){"goals"}
        require(s.goals.all{it.id.length in 1..128&&packageName.matches(it.pkg)&&it.component.startsWith(it.pkg+"/")&&it.component.length<=512&&
            it.label.length<=500&&it.text.length<=1000&&it.usedMs>=0&&it.thresholdMs>=0&&it.startedAt>=0}){"goals"}
        require(s.quoteEdits.size<=20_000&&s.quoteEdits.map{it.scope to it.id}.distinct().size==s.quoteEdits.size){"quotes"}
        require(s.quoteEdits.all{it.scope.length in 1..200&&it.id.length in 1..128&&it.text.length<=160}){"quotes"}
        require(s.copyIndices.size<=20_000&&s.copyIndices.all{(k,v)->k.length in 1..200&&v>=0}){"quotes"}
        s.focusBookmark?.let{require(it.todoId.length in 1..128&&it.nextStep.length<=120){"bookmark"}}
        s.weather.city?.let{require(it.id.length<=255&&it.name.length<=255&&it.region.length<=255&&it.zone.length<=100&&it.lat.isFinite()&&it.lat in -90.0..90.0&&it.lon.isFinite()&&it.lon in -180.0..180.0){"city"}}
    }
    private fun date(value:String){
        require(value.length==10&&runCatching{LocalDate.parse(value).year in 1..9999}.getOrDefault(false)){"date"}
    }
    fun write(output:OutputStream,manifest:BackupManifest,themeWriter:(InstalledTheme,OutputStream)->Unit){
        validate(manifest)
        val data=json.encodeToString(manifest).toByteArray(Charsets.UTF_8)
        require(data.size<=MAX_MANIFEST){"size"}
        var total=data.size.toLong()
        ZipOutputStream(output).use{zip->
            zip.putNextEntry(ZipEntry("backup.json"));zip.write(data);zip.closeEntry()
            manifest.state.themeCards.forEach{entry->
                zip.putNextEntry(ZipEntry("themes/${entry.id}.zentheme"))
                var count=0L
                val bounded=object:OutputStream(){
                    override fun write(b:Int){write(byteArrayOf(b.toByte()),0,1)}
                    override fun write(b:ByteArray,off:Int,len:Int){
                        count+=len;total+=len
                        require(count<=ThemeCardFormat.MAX_ARCHIVE&&total<=MAX_BYTES){"size"}
                        zip.write(b,off,len)
                    }
                    override fun close(){} // An inner ZIP must not close the outer archive.
                }
                themeWriter(entry,bounded);zip.closeEntry()
            }
        }
    }
    fun read(input:InputStream,directory:File):PreparedBackup {
        require(directory.isDirectory&&directory.listFiles().orEmpty().isEmpty()){"directory"}
        val themes=linkedMapOf<String,File>();var metadata:ByteArray?=null;var total=0L
        val names=mutableSetOf<String>()
        val bounded=object:java.io.FilterInputStream(input){
            var count=0L
            override fun read():Int=`in`.read().also{if(it>=0){count++;require(count<=MAX_BYTES){"size"}}}
            override fun read(b:ByteArray,off:Int,len:Int):Int=`in`.read(b,off,len).also{if(it>0){count+=it;require(count<=MAX_BYTES){"size"}}}
        }
        ZipInputStream(bounded).use{zip->
            while(true){
                val entry=zip.nextEntry?:break
                val theme=themePath.matchEntire(entry.name)?.groupValues?.get(1)
                require(!entry.isDirectory&&(entry.name=="backup.json"||theme!=null)&&names.size<21&&names.add(entry.name)){"entry"}
                val limit=if(theme==null)MAX_MANIFEST else ThemeCardFormat.MAX_ARCHIVE
                val memory=if(theme==null)ByteArrayOutputStream()else null
                val target=theme?.let{File(directory,"$it.zentheme").also{file->themes[it]=file}}
                val sink:OutputStream=memory?:target!!.outputStream()
                sink.use{out->
                    val buf=ByteArray(8192);var count=0L
                    while(true){val n=zip.read(buf);if(n<0)break;count+=n;total+=n;require(count<=limit&&total<=MAX_BYTES){"size"};out.write(buf,0,n)}
                }
                if(memory!=null)metadata=memory.toByteArray()
                zip.closeEntry()
            }
        }
        val text=requireNotNull(metadata){"manifest"}.toString(Charsets.UTF_8)
        require(json.parseToJsonElement(text).jsonObject["format"]?.jsonPrimitive?.content=="zen-backup"){"format"}
        val manifest=json.decodeFromString<BackupManifest>(text);validate(manifest)
        require(themes.keys==manifest.state.themeCards.map{it.id}.toSet()){"themes"}
        manifest.state.themeCards.forEach{entry->
            val parsed=themes.getValue(entry.id).inputStream().use{ThemeCardFormat.read(it)}
            require(parsed.first==entry.card){"theme-mismatch"}
        }
        return PreparedBackup(manifest.copy(state=PlanningTools.migrate(manifest.state)),themes,directory)
    }
}
