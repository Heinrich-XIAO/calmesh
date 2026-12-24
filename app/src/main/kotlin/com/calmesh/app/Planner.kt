package com.calmesh.app

/**
 * Decides what to write so every calendar holds every event. Pure: reads a snapshot, returns a [Plan].
 *
 * An event that vanished may be a real deletion, or an account that is re-downloading. A row flagged deleted
 * is trusted at once. A row that is simply gone must stay gone for [GRACE_MS].
 */
class Planner(
    private val calendars: List<CalendarConfig>,
    private val snapshots: Map<String, Snapshot>,
    private val now: Long,
    private val allowMassDelete: Boolean = false,
    private val newId: () -> String = { java.util.UUID.randomUUID().toString() },
) {
    companion object {
        const val GRACE_MS = 10 * 60_000L
        const val MASS_DELETE = 10
        const val DAY_MS = 86_400_000L
    }

    private class Working(val group: Group) {
        val members = group.members.toMutableMap()
        val live = LinkedHashMap<String, Event>()
        val gone = mutableSetOf<String>()
    }

    private val active = calendars.filter { it.key in snapshots }

    fun plan(groups: List<Group>): Plan {
        val working = groups.map(::resolve).toMutableList()
        attachUnlinked(working)

        val steps = mutableListOf<Step>()
        val removals = mutableListOf<Step>()
        for (w in working) {
            val step = step(w) ?: continue
            if (step.writes.any { it is Write.Delete }) removals += step else steps += step
        }
        val hold = removals.size > MASS_DELETE && !allowMassDelete
        return Plan(if (hold) steps else steps + removals, if (hold) removals.size else 0)
    }

    private fun resolve(group: Group): Working {
        val w = Working(group)
        for (cal in active) {
            val m = group.members[cal.key] as? Member.Linked ?: continue
            val snap = snapshots.getValue(cal.key)
            val found = byId.getValue(cal.key)[m.eventId] ?: m.syncId?.let { bySyncId.getValue(cal.key)[it] }
            when {
                found != null && !found.inactive -> {
                    w.live[cal.key] = found
                    w.members[cal.key] = m.copy(eventId = found.id, syncId = found.syncId, missingSince = null)
                }
                found != null || m.eventId in snap.deletedIds -> w.gone += cal.key
                m.missingSince == null -> w.members[cal.key] = m.copy(missingSince = now)
                now - m.missingSince >= GRACE_MS -> w.gone += cal.key
            }
        }
        return w
    }

    private val byId = active.associate { c -> c.key to snapshots.getValue(c.key).events.associateBy { it.id } }
    private val bySyncId = active.associate { c ->
        c.key to snapshots.getValue(c.key).events.filter { it.syncId != null }.associateBy { it.syncId!! }
    }

    /** Pairs events that already match across calendars instead of duplicating them, then groups the rest. */
    private fun attachUnlinked(working: MutableList<Working>) {
        val linked = active.associate { c -> c.key to working.mapNotNull { it.live[c.key]?.id }.toSet() }
        val byIdentity = HashMap<String, MutableList<Working>>()
        val bySlot = HashMap<String, MutableList<Working>>()
        fun index(w: Working) {
            val full = full(w)?.content ?: return
            byIdentity.getOrPut(full.identity) { mutableListOf() } += w
            bySlot.getOrPut(full.slot) { mutableListOf() } += w
        }
        working.forEach(::index)

        val paired = mutableSetOf<Working>()
        for (cal in active) {
            for (e in snapshots.getValue(cal.key).events) {
                if (e.inactive || e.id in linked.getValue(cal.key)) continue
                val looksMasked = cal.hideDetails && e.content.title == BUSY && !e.protected
                fun vacant(w: Working) = cal.key !in w.live && w.members[cal.key] != Member.Dismissed
                val exact = byIdentity[e.content.identity]?.firstOrNull(::vacant)
                val match = exact ?: if (looksMasked) bySlot[e.content.slot]?.firstOrNull(::vacant) else null
                if (match == null && !upcoming(e)) continue
                val target = match ?: Working(Group(newId(), emptyMap())).also { working += it }
                val before = target.members[cal.key] as? Member.Linked
                val masked = match != null && exact == null
                target.live[cal.key] = e
                target.gone -= cal.key
                target.members[cal.key] =
                    Member.Linked(e.id, e.syncId, e.content.fingerprint, before?.createdByUs ?: masked, masked)
                if (match != null) paired += target
                if (match == null) index(target)
            }
        }
        paired.forEach(::markIncomplete)
    }

    /** After a reinstall, copies still waiting for their changed occurrences are found by what they lack. */
    private fun markIncomplete(w: Working) {
        val most = w.live.filterKeys { !w.linked(it).masked }.values.maxByOrNull { it.content.occurrences.size } ?: return
        for ((cal, e) in w.live) {
            if (!e.protected && !e.content.occurrences.keys.containsAll(most.content.occurrences.keys))
                w.members[cal] = w.linked(cal).copy(incomplete = true)
        }
    }

    private fun step(w: Working): Step? {
        val waiting = active.any { (w.members[it.key] as? Member.Linked)?.missingSince != null && it.key !in w.gone }
        if (waiting) return save(w)

        if (w.gone.isNotEmpty()) {
            if (w.live.values.none { it.protected }) return remove(w)
            w.gone.forEach { w.members[it] = Member.Dismissed }
        }

        val before = Group(w.group.id, w.members.toMap())
        val full = full(w) ?: return if (w.live.isEmpty()) null else save(w)
        fun uploading(cal: String) = w.linked(cal).incomplete && w.live.getValue(cal).syncId == null
        val changed = active.map { it.key }.filter {
            it in w.live && !uploading(it) && w.live.getValue(it).content.fingerprint != w.linked(it).fingerprint
        }
        fun seen(cal: String) = w.live.getValue(cal).content.let {
            if (w.linked(cal).incomplete) it.copy(occurrences = full.content.occurrences + it.occurrences) else it
        }
        val source = w.live.keys.firstOrNull { w.live.getValue(it).protected }
            ?: changed.filter { !w.linked(it).masked }.minByOrNull { w.linked(it).createdByUs }
        val content = source?.let(::seen)
            ?: changed.firstOrNull()?.let { full.content.withTimesOf(seen(it)) }
            ?: full.content

        val writes = mutableListOf<Write>()
        val canCreate = upcoming(source?.let(w.live::getValue) ?: full)
        for (cal in active) {
            val event = w.live[cal.key]
            if (event == null) {
                if (w.members[cal.key] == null && canCreate)
                    writes += Write.Create(cal.key, content.shownIn(cal, true), cal.hideDetails)
                continue
            }
            if (uploading(cal.key)) continue
            val m = w.linked(cal.key)
            val mask = cal.hideDetails && m.createdByUs
            val wanted = content.shownIn(cal, m.createdByUs)
            if (!event.protected && (changed.isNotEmpty() || mask != m.masked || m.incomplete) && wanted.fingerprint != event.content.fingerprint)
                writes += Write.Update(cal.key, event.id, wanted, mask)
            w.members[cal.key] = m.copy(fingerprint = event.content.fingerprint, masked = mask, incomplete = false)
        }
        return save(w, writes, before)
    }

    private fun remove(w: Working): Step {
        // Phones drop events about a year old, so an old event going missing is not a deletion.
        val old = w.live.values.isNotEmpty() && w.live.values.none(::upcoming)
        val deletes = if (old) emptyList() else w.live.map { (cal, e) -> Write.Delete(cal, e.id) }
        return Step(w.group.id, deletes, w.group, null)
    }

    private fun save(w: Working, writes: List<Write> = emptyList(), before: Group = w.group): Step? {
        val after = Group(w.group.id, w.members)
        return if (writes.isEmpty() && after == w.group) null else Step(after.id, writes, before, after)
    }

    private fun Working.linked(cal: String) = members.getValue(cal) as Member.Linked

    /** A live event holding the real text, originals first and unfinished copies last. */
    private fun full(w: Working): Event? =
        w.live.keys.filter { !w.linked(it).masked }
            .minWithOrNull(compareBy({ w.linked(it).incomplete }, { w.linked(it).createdByUs }))?.let(w.live::getValue)

    private fun Content.shownIn(cal: CalendarConfig, copy: Boolean) = if (copy && cal.hideDetails) masked() else this

    private fun upcoming(e: Event) = e.lastEnd == null || e.lastEnd > now - DAY_MS
}
