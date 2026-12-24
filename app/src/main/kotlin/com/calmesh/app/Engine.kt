package com.calmesh.app

/** [eventId] changes if the event had to be replaced. [complete] is false if changed occurrences must be written later. */
data class Written(val eventId: Long, val complete: Boolean)

interface EventStore {
    fun snapshot(calendar: String): Snapshot?
    fun read(calendar: String, eventId: Long): Event?
    fun create(calendar: String, content: Content): Written
    fun update(calendar: String, eventId: Long, content: Content, mayReplace: Boolean): Written
    fun delete(calendar: String, eventId: Long)
}

interface GroupStore {
    fun load(): List<Group>
    fun save(group: Group)
    fun remove(id: String)
}

data class Outcome(val created: Int, val updated: Int, val deleted: Int, val heldDeletions: Int, val errors: List<String>)

class Engine(private val events: EventStore, private val groups: GroupStore, private val clock: () -> Long) {

    fun plan(calendars: List<CalendarConfig>, allowMassDelete: Boolean = false): Plan {
        val snapshots = calendars.mapNotNull { c -> events.snapshot(c.key)?.let { c.key to it } }.toMap()
        return Planner(calendars, snapshots, clock(), allowMassDelete).plan(groups.load())
    }

    fun sync(calendars: List<CalendarConfig>, allowMassDelete: Boolean = false): Outcome {
        val plan = plan(calendars, allowMassDelete)
        var created = 0; var updated = 0; var deleted = 0
        val errors = mutableListOf<String>()
        for (step in plan.steps) {
            try {
                var after = step.after
                var progress = step.before
                for (w in step.writes) when (w) {
                    is Write.Create -> {
                        val written = events.create(w.calendar, w.content)
                        after = after!!.with(w.calendar, written, w.masked, createdByUs = true)
                        // Saved before the next write, so a crash here cannot leave an unknown copy behind.
                        progress = progress.copy(members = progress.members + (w.calendar to after.members.getValue(w.calendar)))
                        groups.save(progress)
                        created++
                    }
                    is Write.Update -> {
                        val ours = (after!!.members.getValue(w.calendar) as Member.Linked).createdByUs
                        val written = events.update(w.calendar, w.eventId, w.content, mayReplace = ours)
                        after = after.with(w.calendar, written, w.masked, ours)
                        updated++
                    }
                    is Write.Delete -> { events.delete(w.calendar, w.eventId); deleted++ }
                }
                if (after == null) groups.remove(step.groupId) else groups.save(after)
            } catch (e: Exception) {
                errors += "${e.javaClass.simpleName}: ${e.message}"
            }
        }
        return Outcome(created, updated, deleted, plan.heldDeletions, errors)
    }

    /** Deletes every copy this app made. Originals stay. */
    fun removeCopies(calendars: Collection<String>): Int {
        var n = 0
        val snapshots = calendars.associateWith { events.snapshot(it) }
        for (g in groups.load()) {
            for ((cal, m) in g.members) {
                if (m !is Member.Linked || !m.createdByUs) continue
                val e = snapshots[cal]?.events?.firstOrNull { it.id == m.eventId || (m.syncId != null && it.syncId == m.syncId) } ?: continue
                if (e.protected) continue
                events.delete(cal, e.id); n++
            }
            groups.remove(g.id)
        }
        return n
    }

    private fun Group.with(calendar: String, written: Written, masked: Boolean, createdByUs: Boolean): Group {
        val stored = events.read(calendar, written.eventId) ?: error("event ${written.eventId} is missing right after writing it")
        return copy(members = members + (calendar to
            Member.Linked(written.eventId, stored.syncId, stored.content.fingerprint, createdByUs, masked, incomplete = !written.complete)))
    }
}
