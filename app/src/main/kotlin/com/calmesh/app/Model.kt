package com.calmesh.app

import java.security.MessageDigest

const val BUSY = "Busy"

/** One changed or cancelled occurrence of a repeating event. */
data class Occurrence(
    val cancelled: Boolean,
    val title: String,
    val description: String,
    val location: String,
    val start: Long,
    val durationMs: Long,
    val allDay: Boolean,
)

/** What an event says, independent of which calendar holds it. */
data class Content(
    val title: String,
    val description: String = "",
    val location: String = "",
    val start: Long,
    val durationMs: Long,
    val allDay: Boolean = false,
    val timezone: String = "UTC",
    val rrule: String? = null,
    val rdate: String? = null,
    val exdate: String? = null,
    val free: Boolean = false,
    /** Keyed by the occurrence's original start time. */
    val occurrences: Map<Long, Occurrence> = emptyMap(),
) {
    val recurring get() = rrule != null || rdate != null

    fun masked() = copy(
        title = BUSY, description = "", location = "",
        occurrences = occurrences.mapValues { (_, o) -> o.copy(title = BUSY, description = "", location = "") },
    )

    /** This event's text at [other]'s times. Used when someone moves a "Busy" copy. */
    fun withTimesOf(other: Content) = other.copy(
        title = title, description = description, location = location, free = free,
        occurrences = other.occurrences.mapValues { (at, o) ->
            val mine = occurrences[at]
            o.copy(
                title = mine?.title ?: title,
                description = mine?.description ?: description,
                location = mine?.location ?: location,
            )
        },
    )

    /** Equal for contents a calendar server may have reformatted but not changed. */
    val fingerprint: String by lazy {
        val parts = mutableListOf(
            text(title), text(description), text(location), "$start", "$durationMs", "$allDay",
            if (recurring && !allDay) timezone else "", rule(rrule), dates(rdate), dates(exdate),
        )
        occurrences.toSortedMap().forEach { (at, o) ->
            parts += if (o.cancelled) "$at cancelled" else
                "$at ${text(o.title)}\u0001${text(o.description)}\u0001${text(o.location)}\u0001${o.start} ${o.durationMs} ${o.allDay}"
        }
        MessageDigest.getInstance("SHA-256").digest(parts.joinToString("\u0000").toByteArray())
            .joinToString("") { "%02x".format(it) }
    }

    val identity: String get() = "${text(title).lowercase()}\u0000$slot"
    val slot: String get() = "$start $durationMs $allDay $recurring"

    private companion object {
        fun text(s: String) = s.replace(Regex("<[^>]*>"), " ")
            .replace("&nbsp;", " ").replace("&lt;", "<").replace("&gt;", ">")
            .replace("&quot;", "\"").replace("&#39;", "'").replace("&amp;", "&")
            .replace(Regex("\\s+"), " ").trim()

        fun rule(s: String?) = s.orEmpty().uppercase().removePrefix("RRULE:").split(';')
            .filter { it.isNotBlank() && !it.startsWith("WKST=") && it != "INTERVAL=1" }.sorted().joinToString(";")

        fun dates(s: String?) = s.orEmpty().split(',', '\n').map { it.trim() }.filter { it.isNotEmpty() }.sorted().joinToString(",")
    }
}

/** An event as it exists in one calendar right now. */
data class Event(
    val id: Long,
    val syncId: String?,
    val content: Content,
    /** Has guests, or belongs to someone else. Writing to it could send emails, so it is never written. */
    val protected: Boolean = false,
    /** Declined or cancelled. Counts as absent. */
    val inactive: Boolean = false,
    /** When the last occurrence ends. Null means it repeats forever. */
    val lastEnd: Long?,
)

class Snapshot(val events: List<Event>, val deletedIds: Set<Long> = emptySet())

data class CalendarConfig(val key: String, val hideDetails: Boolean)

sealed interface Member {
    data class Linked(
        val eventId: Long,
        val syncId: String?,
        val fingerprint: String,
        val createdByUs: Boolean,
        val masked: Boolean,
        val missingSince: Long? = null,
        /** Written without its changed occurrences, which must wait until the account has uploaded the series. */
        val incomplete: Boolean = false,
    ) : Member

    /** The user removed this copy of an event that itself lives on. Do not recreate it. */
    data object Dismissed : Member
}

/** One real-world event and its counterpart in each calendar, keyed by calendar key. */
data class Group(val id: String, val members: Map<String, Member>)

sealed interface Write {
    val calendar: String
    data class Create(override val calendar: String, val content: Content, val masked: Boolean) : Write
    data class Update(override val calendar: String, val eventId: Long, val content: Content, val masked: Boolean) : Write
    data class Delete(override val calendar: String, val eventId: Long) : Write
}

/**
 * [after] is the group to store once [writes] are done. Null drops the group.
 * [before] is what to store while they are still running: it keeps the old fingerprints, so an interrupted
 * step is seen as unfinished and repeated.
 */
data class Step(val groupId: String, val writes: List<Write>, val before: Group, val after: Group?)

data class Plan(val steps: List<Step>, val heldDeletions: Int) {
    private val writes get() = steps.flatMap { it.writes }
    val creates get() = writes.filterIsInstance<Write.Create>()
    val updates get() = writes.filterIsInstance<Write.Update>()
    val deletes get() = writes.filterIsInstance<Write.Delete>()
}
