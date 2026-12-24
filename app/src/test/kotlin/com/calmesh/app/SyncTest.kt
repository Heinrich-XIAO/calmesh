package com.calmesh.app

import org.junit.Assert.*
import org.junit.Test
import kotlin.random.Random

private const val DAY = Planner.DAY_MS
private const val HOUR = 3_600_000L

private class World(vararg names: String, masked: Set<String> = emptySet()) : EventStore, GroupStore {
    var now = 1_000 * DAY
    private var nextId = 1L
    val cals = names.associateWith { LinkedHashMap<Long, Event>() }
    val flagged = names.associateWith { mutableSetOf<Long>() }
    val offline = mutableSetOf<String>()
    var config = names.map { CalendarConfig(it, it in masked) }
    val saved = LinkedHashMap<String, Group>()
    var writes = 0
    var crashAfterWrites = Int.MAX_VALUE
    val engine = Engine(this, this) { now }

    private fun lastEnd(c: Content) = if (c.recurring) null else c.start + c.durationMs
    private fun wrote() { if (++writes > crashAfterWrites) error("crash") }

    fun add(cal: String, title: String, start: Long = now + DAY, protected: Boolean = false, c: Content = Content(title, start = start, durationMs = HOUR)): Long {
        val id = nextId++
        cals.getValue(cal)[id] = Event(id, "s$id", c, protected, lastEnd = lastEnd(c))
        return id
    }
    fun edit(cal: String, id: Long, f: (Content) -> Content) {
        val e = cals.getValue(cal).getValue(id); val c = f(e.content)
        cals.getValue(cal)[id] = e.copy(content = c, lastEnd = lastEnd(c))
    }
    fun userDeletes(cal: String, id: Long) { cals.getValue(cal).remove(id); flagged.getValue(cal) += id }
    fun titles(cal: String) = cals.getValue(cal).values.map { it.content.title }.sorted()
    fun only(cal: String) = cals.getValue(cal).values.single()
    fun sync(allow: Boolean = false) = engine.sync(config, allow).also { if (online) upload() }
    var online = true
    var nextSeries = 0
    /** An account's own sync gives new events an id. Until then a series cannot hold changed occurrences. */
    fun upload() = cals.values.forEach { rows -> rows.replaceAll { id, e -> e.copy(syncId = e.syncId ?: "s$id") } }
    private fun put(cal: String, id: Long, syncId: String?, c: Content): Written {
        val complete = c.occurrences.isEmpty() || syncId != null
        val stored = if (complete) c else c.copy(occurrences = emptyMap())
        cals.getValue(cal)[id] = Event(id, syncId, stored, lastEnd = lastEnd(c))
        return Written(id, complete)
    }
    fun settled() { val o = sync(); assertEquals(Outcome(0, 0, 0, 0, emptyList()), o) }

    override fun snapshot(calendar: String) = if (calendar in offline) null else
        Snapshot(cals.getValue(calendar).values.toList(), flagged.getValue(calendar).toSet())
    override fun read(calendar: String, eventId: Long) = cals.getValue(calendar)[eventId]
    override fun create(calendar: String, content: Content): Written { wrote(); return put(calendar, nextId++, null, content) }
    override fun update(calendar: String, eventId: Long, content: Content, mayReplace: Boolean): Written { wrote(); return put(calendar, eventId, cals.getValue(calendar).getValue(eventId).syncId, content) }
    override fun delete(calendar: String, eventId: Long) { wrote(); cals.getValue(calendar).remove(eventId) }
    override fun load() = saved.values.toList()
    override fun save(group: Group) { saved[group.id] = group }
    override fun remove(id: String) { saved.remove(id) }
}

class SyncTest {
    private fun four() = World("samsung", "school", "personal", "alt", masked = setOf("school"))

    @Test fun `every calendar gets every event and school copies hide details`() {
        val w = four()
        w.add("samsung", "Gym"); w.add("school", "Maths", w.now + 2 * DAY); w.add("personal", "Dentist", w.now + 3 * DAY)
        assertEquals(9, w.sync().created)
        for (c in listOf("samsung", "personal", "alt")) assertEquals(listOf("Dentist", "Gym", "Maths"), w.titles(c))
        assertEquals(listOf("Busy", "Busy", "Maths"), w.titles("school"))
        w.settled()
    }

    @Test fun `editing a copy changes the original and the other copies`() {
        val w = four(); w.add("samsung", "Gym"); w.sync()
        w.edit("alt", w.only("alt").id) { it.copy(title = "Gym with Sam", start = it.start + HOUR) }
        w.sync()
        assertEquals("Gym with Sam", w.only("samsung").content.title)
        assertEquals(w.only("alt").content.start, w.only("school").content.start)
        assertEquals("Busy", w.only("school").content.title)
        w.settled()
    }

    @Test fun `moving a hidden copy moves the event but keeps its title`() {
        val w = four(); w.add("personal", "Dentist"); w.sync()
        w.edit("school", w.only("school").id) { it.copy(start = it.start + HOUR) }
        w.sync()
        assertEquals("Dentist", w.only("personal").content.title)
        assertEquals(w.only("school").content.start, w.only("personal").content.start)
        w.settled()
    }

    @Test fun `deleting anywhere deletes everywhere`() {
        val w = four(); w.add("samsung", "Gym"); w.sync()
        w.userDeletes("alt", w.only("alt").id); w.sync()
        w.cals.values.forEach { assertTrue(it.isEmpty()) }
        w.settled()
    }

    @Test fun `a vanished event is only treated as deleted after the grace period`() {
        val w = four(); val id = w.add("samsung", "Gym"); w.sync()
        w.cals.getValue("samsung").remove(id)
        w.sync(); assertEquals(1, w.cals.getValue("alt").size)
        w.now += Planner.GRACE_MS; w.sync()
        assertEquals(0, w.cals.getValue("alt").size)
    }

    @Test fun `an account re-downloading with new row ids causes no writes`() {
        val w = four(); w.add("samsung", "Gym"); w.sync()
        val e = w.only("personal"); w.cals.getValue("personal").clear()
        w.sync()
        w.cals.getValue("personal")[999] = e.copy(id = 999)
        w.now += Planner.GRACE_MS * 2
        w.settled()
        assertEquals(999L, w.only("personal").id)
    }

    @Test fun `removing an account deletes nothing`() {
        val w = four(); w.add("samsung", "Gym"); w.add("school", "Maths", w.now + 2 * DAY); w.sync()
        w.offline += "school"; w.sync(); w.now += DAY / 2; w.settled()
        assertEquals(listOf("Gym", "Maths"), w.titles("alt"))
        w.offline.clear(); w.settled()
    }

    @Test fun `large deletions wait for approval`() {
        val w = four()
        val ids = (1..20).map { w.add("personal", "E$it", w.now + it * DAY) }
        w.sync(); ids.forEach { w.userDeletes("personal", it) }
        assertEquals(20, w.sync().heldDeletions)
        assertEquals(20, w.cals.getValue("alt").size)
        w.sync(allow = true)
        assertEquals(0, w.cals.getValue("alt").size)
    }

    @Test fun `events with guests are never written`() {
        val w = four(); val id = w.add("school", "Class trip", protected = true); w.sync()
        val before = w.only("school")
        w.edit("alt", w.only("alt").id) { it.copy(title = "changed") }
        w.sync()
        assertEquals(before, w.only("school")); assertEquals("Class trip", w.only("alt").content.title)
        w.userDeletes("alt", w.only("alt").id); w.sync()
        assertEquals(before, w.only("school")); assertTrue(w.cals.getValue("alt").isEmpty())
        w.settled()
        w.userDeletes("school", id); w.sync()
        w.cals.values.forEach { assertTrue(it.isEmpty()) }
    }

    @Test fun `declining an invitation removes its copies`() {
        val w = four(); val id = w.add("school", "Assembly", protected = true); w.sync()
        w.cals.getValue("school")[id] = w.only("school").copy(inactive = true); w.sync()
        assertTrue(w.cals.getValue("alt").isEmpty()); assertEquals(1, w.cals.getValue("school").size)
        w.settled()
    }

    @Test fun `an event already in two calendars is paired not duplicated`() {
        val w = four(); w.add("personal", "Dentist"); w.add("alt", "dentist "); w.sync()
        w.cals.values.forEach { assertEquals(1, it.size) }
    }

    @Test fun `reinstalling recognises existing copies`() {
        val w = four(); w.add("samsung", "Gym"); w.add("school", "Maths", w.now + 2 * DAY); w.sync()
        w.saved.clear()
        assertEquals(0, w.sync().created); w.settled()
    }

    @Test fun `past events are not copied and ageing out deletes nothing`() {
        val w = four(); w.add("alt", "Old", w.now - 5 * DAY); val id = w.add("personal", "Soon")
        w.sync(); assertEquals(listOf("Soon"), w.titles("samsung"))
        w.now += 400 * DAY; w.cals.getValue("personal").remove(id)
        w.sync(); w.now += DAY; w.sync()
        assertEquals(listOf("Soon"), w.titles("samsung"))
    }

    @Test fun `server reformatting does not bounce back`() {
        val w = four()
        w.add("personal", "", c = Content("Call", "Line one\nLine two & more", start = w.now + DAY, durationMs = HOUR, rrule = "FREQ=WEEKLY;BYDAY=MO"))
        w.sync()
        w.edit("alt", w.only("alt").id) { it.copy(description = "<p>Line one<br>Line two &amp; more</p>", rrule = "FREQ=WEEKLY;WKST=SU;BYDAY=MO") }
        w.settled()
    }

    @Test fun `one changed occurrence of a series reaches the other calendars`() {
        val w = four(); val s = w.now + DAY
        w.add("school", "", c = Content("Maths", start = s, durationMs = HOUR, rrule = "FREQ=DAILY")); w.sync()
        w.edit("school", w.only("school").id) {
            it.copy(occurrences = mapOf(
                s + DAY to Occurrence(true, "Maths", "", "", s + DAY, HOUR, false),
                s + 2 * DAY to Occurrence(false, "Test", "", "", s + 2 * DAY, 2 * HOUR, false)))
        }
        w.sync()
        assertEquals(w.only("school").content.occurrences, w.only("alt").content.occurrences)
        w.settled()
    }

    @Test fun `changed occurrences wait for the series to upload and an unfinished copy never wins`() {
        val w = four(); val s = w.now + DAY
        val changes = mapOf(s + DAY to Occurrence(true, "", "", "", 0, 0, false))
        w.add("school", "", c = Content("Maths", start = s, durationMs = HOUR, rrule = "FREQ=DAILY", occurrences = changes))
        w.online = false; w.sync(); w.settled()
        assertTrue(w.only("alt").content.occurrences.isEmpty())
        w.edit("alt", w.only("alt").id) { it.copy(title = "Further maths") }; w.settled()
        w.online = true; w.upload(); w.sync()
        w.cals.values.forEach { assertEquals(changes, it.values.single().content.occurrences) }
        assertEquals("Further maths", w.only("school").content.title)
        w.settled()
    }

    @Test fun `reinstalling while a copy is unfinished still finishes it`() {
        val w = four(); val s = w.now + DAY
        w.add("personal", "", c = Content("Club", start = s, durationMs = HOUR, rrule = "FREQ=DAILY",
            occurrences = mapOf(s + DAY to Occurrence(true, "", "", "", 0, 0, false))))
        w.online = false; w.sync(); w.saved.clear(); w.sync(); w.online = true; w.upload(); w.sync()
        w.cals.values.forEach { assertEquals(1, it.values.single().content.occurrences.size) }
        w.settled()
    }

    @Test fun `turning hiding on and off rewrites copies only`() {
        val w = four(); w.add("samsung", "Gym"); w.add("school", "Maths", w.now + 2 * DAY); w.sync()
        w.config = w.config.map { it.copy(hideDetails = it.key == "alt") }; w.sync()
        assertEquals(listOf("Gym", "Maths"), w.titles("school")); assertEquals(listOf("Busy", "Busy"), w.titles("alt"))
        assertEquals(listOf("Gym", "Maths"), w.titles("samsung")); w.settled()
    }

    @Test fun `remove copies leaves only originals`() {
        val w = four(); w.add("samsung", "Gym"); w.add("school", "Maths", w.now + 2 * DAY); w.sync()
        assertEquals(6, w.engine.removeCopies(w.cals.keys))
        assertEquals(listOf("Gym"), w.titles("samsung")); assertEquals(listOf("Maths"), w.titles("school"))
        assertTrue(w.titles("personal").isEmpty())
    }

    /** Random edits, deletions and crashes must always end with identical calendars and no further writes. */
    @Test fun `random use always converges`() {
        repeat(3000) { seed ->
            val r = Random(seed); val w = four(); val names = w.cals.keys.toList()
            repeat(12) {
                val cal = names.random(r); val rows = w.cals.getValue(cal)
                w.online = r.nextBoolean()
                when (r.nextInt(6)) {
                    5 -> { val s = w.now + DAY + r.nextInt(4) * HOUR
                        w.add(cal, "", c = Content("S${w.nextSeries++}", start = s, durationMs = HOUR, rrule = "FREQ=DAILY",
                            occurrences = mapOf(s + r.nextInt(3) * DAY to Occurrence(true, "", "", "", 0, 0, false)))) }
                    0, 1 -> w.add(cal, "T${r.nextInt(4)}", w.now + DAY + r.nextInt(4) * HOUR)
                    2 -> rows.keys.randomOrNull(r)?.let { w.edit(cal, it) { c -> c.copy(start = w.now + DAY + r.nextInt(100) * HOUR) } }
                    3 -> rows.keys.randomOrNull(r)?.let { w.userDeletes(cal, it) }
                    4 -> { w.writes = 0; w.crashAfterWrites = r.nextInt(6); w.sync(); w.crashAfterWrites = Int.MAX_VALUE }
                }
                if (r.nextBoolean()) w.sync()
            }
            w.online = true; w.upload()
            repeat(4) { w.sync(true); w.now += Planner.GRACE_MS }
            assertEquals("seed $seed", Outcome(0, 0, 0, 0, emptyList()), w.sync())
            val starts = names.map { n -> w.cals.getValue(n).values.map { "${it.content.start} ${it.content.occurrences.keys}" }.sorted() }
            assertEquals("seed $seed", 1, starts.toSet().size)
            assertEquals("seed $seed", 1, (names - "school").map { w.titles(it) }.toSet().size)
        }
    }
}
