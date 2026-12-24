package com.calmesh.app

import android.Manifest.permission.READ_CALENDAR
import android.Manifest.permission.WRITE_CALENDAR
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager.PERMISSION_GRANTED
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.provider.CalendarContract
import org.json.JSONObject
import java.util.concurrent.Executors

/** Which copies belong together, stored one JSON row per event. */
class GroupDb(context: Context) : SQLiteOpenHelper(context, "groups.db", null, 1), GroupStore {
    override fun onCreate(db: SQLiteDatabase) = db.execSQL("CREATE TABLE groups(id TEXT PRIMARY KEY, members TEXT NOT NULL)")
    override fun onUpgrade(db: SQLiteDatabase, from: Int, to: Int) = Unit

    override fun load(): List<Group> = readableDatabase.rawQuery("SELECT id, members FROM groups", null).use { c ->
        generateSequence { if (c.moveToNext()) Group(c.getString(0), decode(JSONObject(c.getString(1)))) else null }.toList()
    }

    override fun save(group: Group) = writableDatabase.execSQL("REPLACE INTO groups VALUES(?, ?)", arrayOf(group.id, encode(group.members)))
    override fun remove(id: String) = writableDatabase.execSQL("DELETE FROM groups WHERE id = ?", arrayOf(id))

    private fun encode(members: Map<String, Member>) = JSONObject().apply {
        for ((cal, m) in members) put(cal, when (m) {
            Member.Dismissed -> JSONObject()
            is Member.Linked -> JSONObject().put("id", m.eventId).putOpt("sync", m.syncId).put("fp", m.fingerprint)
                .put("ours", m.createdByUs).put("masked", m.masked).putOpt("missing", m.missingSince).put("incomplete", m.incomplete)
        })
    }.toString()

    private fun decode(json: JSONObject) = json.keys().asSequence().associateWith { cal ->
        val o = json.getJSONObject(cal)
        if (!o.has("id")) Member.Dismissed else Member.Linked(
            o.getLong("id"), if (o.has("sync")) o.getString("sync") else null, o.getString("fp"),
            o.getBoolean("ours"), o.getBoolean("masked"), if (o.has("missing")) o.getLong("missing") else null, o.getBoolean("incomplete"),
        )
    }
}

class Settings(context: Context) {
    private val p = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
    var on by flag("on")
    var chosen: List<CalendarConfig>?
        get() = p.getStringSet("chosen", null)?.sorted()?.map { CalendarConfig(it, it in p.getStringSet("hidden", emptySet())!!) }
        set(v) = p.edit().putStringSet("chosen", v!!.map { it.key }.toSet())
            .putStringSet("hidden", v.filter { it.hideDetails }.map { it.key }.toSet()).apply()
    var lastRun: Long
        get() = p.getLong("lastRun", 0)
        set(v) = p.edit().putLong("lastRun", v).apply()
    var held: Int
        get() = p.getInt("held", 0)
        set(v) = p.edit().putInt("held", v).apply()
    var result: String
        get() = p.getString("result", "")!!
        set(v) = p.edit().putString("result", v).apply()

    private fun flag(name: String) = object : kotlin.properties.ReadWriteProperty<Any, Boolean> {
        override fun getValue(thisRef: Any, property: kotlin.reflect.KProperty<*>) = p.getBoolean(name, false)
        override fun setValue(thisRef: Any, property: kotlin.reflect.KProperty<*>, value: Boolean) = p.edit().putBoolean(name, value).apply()
    }
}

/** The single way in for the screen and the background job. Runs one at a time. */
object Sync {
    val worker = Executors.newSingleThreadExecutor()

    fun permitted(c: Context) = listOf(READ_CALENDAR, WRITE_CALENDAR).all { c.checkSelfPermission(it) == PERMISSION_GRANTED }

    @Synchronized fun preview(c: Context): Plan = GroupDb(c).use { engine(c, it).plan(Settings(c).chosen!!) }

    @Synchronized fun run(c: Context, allowMassDelete: Boolean = false) {
        val s = Settings(c)
        if (!s.on) return
        s.result = try {
            check(permitted(c)) { "Calendar permission is off" }
            val o = GroupDb(c).use { engine(c, it).sync(s.chosen!!, allowMassDelete) }
            s.held = o.heldDeletions
            "${o.created} added, ${o.updated} updated, ${o.deleted} removed" +
                if (o.errors.isEmpty()) "" else "\n${o.errors.size} failed: ${o.errors.first()}"
        } catch (e: Exception) {
            "Failed: ${e.message ?: e.javaClass.simpleName}"
        }
        s.lastRun = System.currentTimeMillis()
    }

    @Synchronized fun removeCopies(c: Context): Int {
        val s = Settings(c)
        s.on = false; s.held = 0
        SyncJob.cancel(c)
        return GroupDb(c).use { engine(c, it).removeCopies(CalendarStore(c.contentResolver).calendars.map { cal -> cal.key }) }
    }

    private fun engine(c: Context, db: GroupDb) = Engine(CalendarStore(c.contentResolver), db, System::currentTimeMillis)
}

class SyncJob : JobService() {
    override fun onStartJob(params: JobParameters): Boolean {
        Sync.worker.execute {
            Sync.run(this)
            // A change-triggered job fires once, so each run arms the next.
            if (Settings(this).on) watch(this)
            jobFinished(params, false)
        }
        return true
    }

    override fun onStopJob(params: JobParameters) = true

    companion object {
        private const val PERIODIC = 1
        private const val ON_CHANGE = 2

        private fun scheduler(c: Context) = c.getSystemService(JobScheduler::class.java)
        private fun job(c: Context, id: Int) = JobInfo.Builder(id, ComponentName(c, SyncJob::class.java))

        fun start(c: Context) {
            scheduler(c).schedule(job(c, PERIODIC).setPeriodic(15 * 60_000L).setPersisted(true).build())
            watch(c)
        }

        private fun watch(c: Context) {
            scheduler(c).schedule(job(c, ON_CHANGE)
                .addTriggerContentUri(JobInfo.TriggerContentUri(CalendarContract.CONTENT_URI, JobInfo.TriggerContentUri.FLAG_NOTIFY_FOR_DESCENDANTS))
                .setTriggerContentUpdateDelay(3_000).setTriggerContentMaxDelay(30_000).build())
        }

        fun cancel(c: Context) = scheduler(c).cancelAll()
    }
}
