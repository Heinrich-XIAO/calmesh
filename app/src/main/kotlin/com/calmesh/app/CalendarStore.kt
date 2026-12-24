package com.calmesh.app

import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.database.Cursor
import android.provider.CalendarContract.ACCOUNT_TYPE_LOCAL
import android.provider.CalendarContract.Attendees
import android.provider.CalendarContract.CALLER_IS_SYNCADAPTER
import android.provider.CalendarContract.Calendars
import android.provider.CalendarContract.Events

private const val GOOGLE = "com.google"

data class PhoneCalendar(val id: Long, val key: String, val name: String, val account: String, val type: String, val google: Boolean, val primary: Boolean, val owner: String)

/** Reads and writes the phone's shared calendar database. Android's own account sync uploads what is written here. */
class CalendarStore(private val cr: ContentResolver) : EventStore {

    /** Calendars the user can write to. Row ids change when an account is re-added, so calendars are known by [PhoneCalendar.key]. */
    val calendars: List<PhoneCalendar> by lazy {
        val out = mutableListOf<PhoneCalendar>()
        cr.query(
            Calendars.CONTENT_URI,
            arrayOf(Calendars._ID, Calendars.ACCOUNT_NAME, Calendars.ACCOUNT_TYPE, Calendars.OWNER_ACCOUNT,
                Calendars.CALENDAR_DISPLAY_NAME, Calendars.SYNC_EVENTS),
            "${Calendars.CALENDAR_ACCESS_LEVEL} >= ${Calendars.CAL_ACCESS_CONTRIBUTOR}", null, Calendars._ID,
        ).orFail().use { c ->
            while (c.moveToNext()) {
                val account = c.text(1); val type = c.text(2); val owner = c.text(3); val name = c.text(4)
                val google = type == GOOGLE
                // Google purges a calendar's events from the phone when its sync is off. That must not look like deletions.
                if (google && c.getInt(5) == 0) continue
                val key = listOf(type, account, owner, if (type == ACCOUNT_TYPE_LOCAL) name else "").joinToString("|")
                out += PhoneCalendar(c.getLong(0), key, name, account, type, google, google && owner == account, owner)
            }
        }
        out.distinctBy { it.key }
    }

    private val byKey by lazy { calendars.associateBy { it.key } }

    override fun snapshot(calendar: String): Snapshot? {
        val cal = byKey[calendar] ?: return null
        return load(cal, null)
    }

    override fun read(calendar: String, eventId: Long) =
        load(byKey.getValue(calendar), eventId).events.firstOrNull { it.id == eventId }

    private class Row(
        val id: Long, val syncId: String?, val title: String, val description: String, val location: String,
        val start: Long, val durationMs: Long, val allDay: Boolean, val timezone: String,
        val rrule: String?, val rdate: String?, val exdate: String?, val free: Boolean,
        val cancelled: Boolean, val organizer: String, val lastDate: Long?,
        val originalId: Long?, val originalSyncId: String?, val originalTime: Long?,
    )

    private fun load(cal: PhoneCalendar, only: Long?): Snapshot {
        var where = "${Events.CALENDAR_ID} = ${cal.id}"
        if (only != null) where += " AND (${Events._ID} = $only OR ${Events.ORIGINAL_ID} = $only)"
        val rows = mutableListOf<Row>()
        val deleted = mutableSetOf<Long>()
        cr.query(
            Events.CONTENT_URI,
            arrayOf(Events._ID, Events._SYNC_ID, Events.TITLE, Events.DESCRIPTION, Events.EVENT_LOCATION, Events.DTSTART,
                Events.DTEND, Events.DURATION, Events.ALL_DAY, Events.EVENT_TIMEZONE, Events.RRULE, Events.RDATE, Events.EXDATE,
                Events.AVAILABILITY, Events.STATUS, Events.SELF_ATTENDEE_STATUS, Events.ORGANIZER, Events.LAST_DATE,
                Events.ORIGINAL_ID, Events.ORIGINAL_SYNC_ID, Events.ORIGINAL_INSTANCE_TIME, Events.DELETED),
            where, null, Events._ID,
        ).orFail().use { c ->
            while (c.moveToNext()) {
                val id = c.getLong(0)
                if (c.getInt(21) == 1) { deleted += id; continue }
                val start = c.getLong(5)
                val duration = if (!c.isNull(6)) c.getLong(6) - start else parseDuration(c.text(7))
                rows += Row(
                    id, c.textOrNull(1), c.text(2), c.text(3), c.text(4), start, duration, c.getInt(8) == 1,
                    c.textOrNull(9) ?: "UTC", c.textOrNull(10), c.textOrNull(11), c.textOrNull(12),
                    c.getInt(13) == Events.AVAILABILITY_FREE,
                    (!c.isNull(14) && c.getInt(14) == Events.STATUS_CANCELED) || c.getInt(15) == Attendees.ATTENDEE_STATUS_DECLINED,
                    c.text(16), if (c.isNull(17)) null else c.getLong(17),
                    if (c.isNull(18)) null else c.getLong(18), c.textOrNull(19), if (c.isNull(20)) null else c.getLong(20),
                )
            }
        }

        val guests = guests(cal, only)
        val ids = rows.mapTo(HashSet()) { it.id }
        val idBySync = rows.filter { it.syncId != null }.associate { it.syncId!! to it.id }
        fun parent(r: Row) = r.originalTime?.let { r.originalId?.takeIf(ids::contains) ?: r.originalSyncId?.let(idBySync::get) }
        val changesTo = rows.filter { parent(it) != null }.groupBy { parent(it)!! }

        val events = rows.filter { parent(it) == null }.map { r ->
            val changes = changesTo[r.id].orEmpty()
            val content = Content(
                r.title, r.description, r.location, r.start, r.durationMs, r.allDay, r.timezone, r.rrule, r.rdate, r.exdate, r.free,
                changes.associate { x ->
                    // Text and times of a cancelled occurrence are meaningless and differ between servers.
                    x.originalTime!! to if (x.cancelled) Occurrence(true, "", "", "", 0, 0, false)
                    else Occurrence(false, x.title, x.description, x.location, x.start, x.durationMs, x.allDay)
                },
            )
            val someoneElses = cal.google && r.organizer.isNotEmpty() && !r.organizer.equals(cal.owner, ignoreCase = true)
            Event(
                r.id, r.syncId, content,
                protected = someoneElses || r.id in guests || changes.any { it.id in guests },
                inactive = r.cancelled,
                lastEnd = if (content.recurring) r.lastDate else r.start + r.durationMs,
            )
        }
        return Snapshot(events, deleted)
    }

    /** Events with anyone invited besides the calendar's owner. */
    private fun guests(cal: PhoneCalendar, only: Long?): Set<Long> {
        val out = mutableSetOf<Long>()
        // The provider joins attendees to events, so this can filter on the event's calendar.
        var where = "${Events.CALENDAR_ID} = ${cal.id}"
        if (only != null) where += " AND ${Attendees.EVENT_ID} = $only"
        cr.query(Attendees.CONTENT_URI, arrayOf(Attendees.EVENT_ID, Attendees.ATTENDEE_EMAIL), where, null, null)
            .orFail().use { c ->
                while (c.moveToNext()) if (!c.text(1).equals(cal.owner, ignoreCase = true)) out += c.getLong(0)
            }
        return out
    }

    override fun create(calendar: String, content: Content): Written {
        val v = values(content).apply {
            put(Events.CALENDAR_ID, byKey.getValue(calendar).id)
            // The original already reminds the user. Reminders on every copy would ring four times.
            put(Events.HAS_ALARM, 0)
        }
        val uri = cr.insert(Events.CONTENT_URI, v) ?: error("could not add an event to $calendar")
        val id = ContentUris.parseId(uri)
        if (content.occurrences.isEmpty()) return Written(id, true)
        if (!readyForOccurrences(calendar, id)) return Written(id, false)
        content.occurrences.forEach { (at, o) -> addOccurrence(id, at, o) }
        return Written(id, true)
    }

    override fun update(calendar: String, eventId: Long, content: Content, mayReplace: Boolean): Written {
        val current = read(calendar, eventId)?.content ?: error("event $eventId is gone")
        val sameSeries = current.start == content.start && current.rrule == content.rrule && current.rdate == content.rdate
        val occurrencesStillFit = current.occurrences.isEmpty() || (sameSeries && content.occurrences.keys.containsAll(current.occurrences.keys))
        if (!occurrencesStillFit && mayReplace) {
            // An occurrence cannot be un-cancelled in place, so the copy is rebuilt.
            val written = create(calendar, content)
            delete(calendar, eventId)
            return written
        }
        write(eventId, values(content))
        if (content.occurrences.isEmpty()) return Written(eventId, true)
        if (!readyForOccurrences(calendar, eventId)) return Written(eventId, false)
        for ((at, o) in content.occurrences) {
            if (current.occurrences[at] == o) continue
            val row = occurrenceRow(eventId, at)
            if (row == null) addOccurrence(eventId, at, o)
            else write(row, occurrenceValues(o).apply {
                if (!o.cancelled) { put(Events.DTEND, o.start + o.durationMs); putNull(Events.DURATION) }
            })
        }
        return Written(eventId, true)
    }

    /**
     * Android hides most of a series if one occurrence is changed while the series has no sync id. Uploading supplies
     * the id. Calendars that live only on the phone never upload, so an id is made up for them.
     */
    private fun readyForOccurrences(calendar: String, eventId: Long): Boolean {
        val cal = byKey.getValue(calendar)
        if (read(calendar, eventId)?.syncId != null) return true
        if (cal.type != ACCOUNT_TYPE_LOCAL) return false
        val uri = ContentUris.withAppendedId(Events.CONTENT_URI, eventId).buildUpon()
            .appendQueryParameter(CALLER_IS_SYNCADAPTER, "true")
            .appendQueryParameter(Calendars.ACCOUNT_NAME, cal.account)
            .appendQueryParameter(Calendars.ACCOUNT_TYPE, cal.type).build()
        cr.update(uri, ContentValues().apply { put(Events._SYNC_ID, "calmesh-$eventId") }, null, null)
        return true
    }

    override fun delete(calendar: String, eventId: Long) {
        cr.delete(ContentUris.withAppendedId(Events.CONTENT_URI, eventId), null, null)
    }

    private fun write(id: Long, v: ContentValues) {
        if (cr.update(ContentUris.withAppendedId(Events.CONTENT_URI, id), v, null, null) == 0) error("event $id could not be updated")
    }

    private fun occurrenceRow(series: Long, at: Long): Long? = cr.query(
        Events.CONTENT_URI, arrayOf(Events._ID),
        "${Events.ORIGINAL_ID} = $series AND ${Events.ORIGINAL_INSTANCE_TIME} = $at AND ${Events.DELETED} = 0", null, null,
    ).orFail().use { if (it.moveToFirst()) it.getLong(0) else null }

    private fun addOccurrence(series: Long, at: Long, o: Occurrence) {
        val v = occurrenceValues(o).apply {
            put(Events.ORIGINAL_INSTANCE_TIME, at)
            if (!o.cancelled) put(Events.DURATION, formatDuration(o.durationMs, o.allDay))
        }
        cr.insert(ContentUris.withAppendedId(Events.CONTENT_EXCEPTION_URI, series), v) ?: error("could not change one occurrence")
    }

    private fun occurrenceValues(o: Occurrence) = ContentValues().apply {
        put(Events.STATUS, if (o.cancelled) Events.STATUS_CANCELED else Events.STATUS_CONFIRMED)
        if (!o.cancelled) {
            put(Events.TITLE, o.title); put(Events.DESCRIPTION, o.description); put(Events.EVENT_LOCATION, o.location)
            put(Events.DTSTART, o.start); put(Events.ALL_DAY, if (o.allDay) 1 else 0)
        }
    }

    private fun values(c: Content) = ContentValues().apply {
        put(Events.TITLE, c.title); put(Events.DESCRIPTION, c.description); put(Events.EVENT_LOCATION, c.location)
        put(Events.DTSTART, c.start)
        put(Events.ALL_DAY, if (c.allDay) 1 else 0)
        put(Events.EVENT_TIMEZONE, if (c.allDay) "UTC" else c.timezone)
        put(Events.AVAILABILITY, if (c.free) Events.AVAILABILITY_FREE else Events.AVAILABILITY_BUSY)
        put(Events.RRULE, c.rrule); put(Events.RDATE, c.rdate); put(Events.EXDATE, c.exdate)
        // The provider wants a duration on repeating events and an end time on all others.
        if (c.recurring) { put(Events.DURATION, formatDuration(c.durationMs, c.allDay)); putNull(Events.DTEND) }
        else { put(Events.DTEND, c.start + c.durationMs); putNull(Events.DURATION) }
    }

    private fun Cursor?.orFail() = this ?: error("the calendar database did not answer")
    private fun Cursor.textOrNull(i: Int): String? = getString(i)?.takeIf { it.isNotEmpty() }
    private fun Cursor.text(i: Int): String = getString(i).orEmpty()
}

private val DURATION = Regex("""P(?:(\d+)W)?(?:(\d+)D)?T?(?:(\d+)H)?(?:(\d+)M)?(?:(\d+)S)?""")

fun parseDuration(s: String): Long {
    val g = DURATION.matchEntire(s.trim().removePrefix("+")) ?: return 0
    val unit = longArrayOf(604_800, 86_400, 3_600, 60, 1)
    return (1..5).sumOf { (g.groupValues[it].toLongOrNull() ?: 0) * unit[it - 1] } * 1000
}

fun formatDuration(ms: Long, allDay: Boolean) = if (allDay) "P${ms / 86_400_000}D" else "P${ms / 1000}S"
