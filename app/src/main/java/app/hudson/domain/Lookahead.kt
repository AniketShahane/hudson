package app.hudson.domain

import app.hudson.data.feed.Timetable
import java.time.Instant
import java.time.ZoneId

/** A row in the list of later trains: an hour heading, or a scheduled train. */
sealed interface LaterRow {
    /** "8 PM", or "TOMORROW · 6 AM" once the list runs past midnight. [atMs] is the top of that hour. */
    data class Hour(val atMs: Long, val label: String) : LaterRow

    data class Train(val departure: Departure) : LaterRow
}

/** What the timetable can say right now, for the line under the live trains. */
enum class TimetableState {
    /** Not downloaded yet (or PATH's server did not answer): nothing is said. */
    NONE,
    /** Planned trains are listed. */
    CURRENT,
    /**
     * PATH's timetable has run out and no newer one is posted yet, so its last weeks stand in for
     * the days after it: listed as estimates, never as PATH's schedule.
     */
    ESTIMATED,
    /** The copy we have has run out: PATH has not published the next one yet. */
    EXPIRED,
}

/**
 * The trains after the live ones, from PATH's published timetable. The live feed only reaches a
 * quarter of an hour or so ahead; past that the list carries on from the timetable, more quietly,
 * so it is always clear which times are PATH's live word and which are only planned.
 */
object Lookahead {
    /** A planned train this close to a live one on the same line and destination is that train, running a little off time. */
    const val SAME_TRAIN_MS = 150_000L

    /** How far ahead planned trains are listed: the rest of today and into tomorrow morning. */
    const val HORIZON_MS = 30 * 3_600_000L

    /** Planned trains within the hour also say how far off they are, quietly; later ones only give the time. */
    const val COUNTDOWN_WITHIN_MS = 60 * 60_000L

    fun state(timetable: Timetable?, nowMs: Long): TimetableState = when {
        timetable == null -> TimetableState.NONE
        timetable.current(nowMs) -> TimetableState.CURRENT
        timetable.estimating(nowMs) -> TimetableState.ESTIMATED
        else -> TimetableState.EXPIRED
    }

    /**
     * The planned trains [favorite] wants, after its [live] ones. When the live list is fresh, a
     * planned train inside its window is left out: the feed lists every train it can see, so one it
     * does not show is not coming as planned, and showing it would only mislead. When the feed is
     * stale or missing, the timetable is all there is and starts from now.
     */
    fun scheduled(
        favorite: Favorite, timetable: Timetable?, live: List<Departure>, liveFresh: Boolean, nowMs: Long, horizonMs: Long = HORIZON_MS,
    ): List<Departure> {
        if (timetable == null) return emptyList()
        val from = if (liveFresh && live.isNotEmpty()) live.maxOf { it.atMs } + 1 else nowMs
        val planned = Boards.select(favorite, timetable.departures(favorite.station, from, nowMs + horizonMs, estimate = !timetable.current(nowMs)), nowMs)
        return planned.filter { p -> live.none { l -> l.label == p.label && l.colors == p.colors && Math.abs(l.atMs - p.atMs) <= SAME_TRAIN_MS } }
    }

    /** The planned trains under hour headings. Past midnight the heading says so: "TOMORROW · 6 AM". */
    fun rows(planned: List<Departure>, nowMs: Long, zone: ZoneId = ZoneId.systemDefault()): List<LaterRow> {
        val today = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()
        val out = ArrayList<LaterRow>()
        var lastHour: Long? = null
        for (d in planned) {
            val at = Instant.ofEpochMilli(d.atMs).atZone(zone)
            val top = at.withMinute(0).withSecond(0).withNano(0)
            val hourMs = top.toInstant().toEpochMilli()
            if (hourMs != lastHour) {
                val hour = TimeText.hour(d.atMs, zone)
                val label = when (at.toLocalDate()) {
                    today -> hour
                    today.plusDays(1) -> "TOMORROW · $hour"
                    else -> "${at.dayOfWeek.name.take(3)} · $hour"
                }
                out += LaterRow.Hour(hourMs, label)
                lastHour = hourMs
            }
            out += LaterRow.Train(d)
        }
        return out
    }

    /** The short line for when there is no timetable to show; [expiredNote] says why, behind an ⓘ. */
    const val EXPIRED_LINE = "No timetable from PATH right now"

    /** Why: "PATH's timetable ran out on Nov 14 …". */
    fun expiredNote(timetable: Timetable?): String {
        val last = timetable?.lastDay?.let { TimeText.day(it) }
        return (if (last != null) "PATH's published timetable ran out on $last" else "PATH's published timetable has run out") +
            " and a newer one isn't posted yet. Hudson checks every day; live trains are unaffected."
    }

    /** What the ⓘ on estimated trains says. */
    fun estimatedNote(timetable: Timetable?): String {
        val last = timetable?.lastDay?.let { TimeText.day(it) }
        return "PATH hasn't posted a timetable past ${last ?: "its last one"}, so these repeat the same weekday from its last weeks. " +
            "Live trains above are PATH's real times. Holidays are left out."
    }
}
