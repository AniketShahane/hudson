package app.hudson.data.feed

import app.hudson.core.Direction
import app.hudson.core.Geo
import app.hudson.core.Line
import app.hudson.core.LineColors
import app.hudson.core.Side
import app.hudson.core.Station
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.zip.ZipInputStream

/**
 * PATH's published timetable, cut down to what the app asks of it: which trains are planned to
 * leave a station, and when. Made once from PATH's GTFS zip by [PathTimetable.parse] and kept on
 * disk in this shape, so opening the app never re-reads the zip.
 *
 * Every train is a [Trip]: the days it runs ([Service]), the stations it calls at ([Pattern]) and
 * its times, as seconds after the start of its service day (GTFS times, which run past 24:00 for
 * trains after midnight).
 */
@Serializable
data class Timetable(
    val zone: String = "America/New_York",
    val services: Map<String, Service> = emptyMap(),
    val patterns: List<Pattern> = emptyList(),
    val trips: List<Trip> = emptyList(),
    val fetchedAtMs: Long = 0,
    /** The address it was downloaded from; a copy from another address than [PathTimetable.URL] is fetched again at once. */
    val source: String = "",
) {
    /** The days a set of trains runs: weekdays in [days] (bit 0 Monday) from [start] to [end], plus [added], minus [removed]. Dates as yyyymmdd. */
    @Serializable
    data class Service(
        val days: Int = 0,
        val start: Int = 0,
        val end: Int = 0,
        val added: List<Int> = emptyList(),
        val removed: List<Int> = emptyList(),
    ) {
        fun runsOn(date: LocalDate): Boolean {
            val d = PathTimetable.ymd(date)
            if (d in removed) return false
            if (d in added) return true
            return d in start..end && (days shr (date.dayOfWeek.value - 1)) and 1 == 1
        }

        /** The last day this service has any train, or null if it has none. */
        val lastDay: Int? get() = (listOfNotNull(end.takeIf { days != 0 && it > 0 }) + added).maxOrNull()

        /** The first day this service has any train, or null if it has none. */
        val firstDay: Int? get() = (listOfNotNull(start.takeIf { days != 0 && it > 0 }) + added).minOrNull()
    }

    /** Station codes a train calls at, in order; the last is where it terminates. */
    @Serializable
    data class Pattern(val stops: List<String>, val headsign: String, val colors: List<Long> = emptyList())

    /** One train: when it runs, where it calls ([pattern] indexes [patterns]) and its time at each call. */
    @Serializable
    data class Trip(val service: String, val pattern: Int, val secs: List<Int>)

    private val zoneId: ZoneId get() = runCatching { ZoneId.of(zone) }.getOrDefault(PathTimetable.NEW_YORK)

    /** The last day any train is scheduled, or null when the timetable has none. */
    val lastDay: LocalDate? get() = services.values.mapNotNull { it.lastDay }.maxOrNull()?.let(PathTimetable::fromYmd)

    /** The first day any train is scheduled, or null when the timetable has none. */
    val firstDay: LocalDate? get() = services.values.mapNotNull { it.firstDay }.minOrNull()?.let(PathTimetable::fromYmd)

    /** True when the day of [nowMs] is inside the timetable: begun, and not yet run out. */
    fun covers(nowMs: Long): Boolean {
        val first = firstDay ?: return false
        return current(nowMs) && !first.isAfter(Instant.ofEpochMilli(nowMs).atZone(zoneId).toLocalDate())
    }

    /** True when the timetable still has trains on or after the day of [nowMs]. */
    fun current(nowMs: Long): Boolean {
        val last = lastDay ?: return false
        return !last.isBefore(Instant.ofEpochMilli(nowMs).atZone(zoneId).toLocalDate())
    }

    /** For each station, every (trip, call) that leaves from it: the last call of a trip is an arrival only. */
    private val calls: Map<Station, List<Pair<Int, Int>>> by lazy {
        val out = HashMap<Station, MutableList<Pair<Int, Int>>>()
        trips.forEachIndexed { t, trip ->
            val stops = patterns.getOrNull(trip.pattern)?.stops ?: return@forEachIndexed
            for (i in 0 until minOf(stops.size, trip.secs.size) - 1) {
                val station = Station.of(stops[i]) ?: continue
                out.getOrPut(station) { ArrayList() }.add(t to i)
            }
        }
        out
    }

    /** A day with no exceptions in any service: an ordinary weekday, Saturday or Sunday, not a holiday. */
    private fun ordinary(date: LocalDate): Boolean {
        val d = PathTimetable.ymd(date)
        return services.values.none { d in it.added || d in it.removed } && services.values.any { it.runsOn(date) }
    }

    /**
     * For a [day] after the timetable has run out: the latest ordinary day in it on the same
     * weekday, whose trains stand in for that day's. Null on a holiday (PATH runs a different
     * service then, which no ordinary day can stand for) or once the copy is too old to trust.
     */
    fun standIn(day: LocalDate): LocalDate? {
        val last = lastDay ?: return null
        if (!day.isAfter(last)) return null
        if (java.time.temporal.ChronoUnit.DAYS.between(last, day) > PathTimetable.ESTIMATE_DAYS) return null
        if (PathTimetable.holiday(day)) return null
        var d = last.minusDays(((last.dayOfWeek.value - day.dayOfWeek.value + 7) % 7).toLong())
        repeat(5) {
            if (ordinary(d)) return d
            d = d.minusWeeks(1)
        }
        return null
    }

    /** True while the timetable has run out but its last weeks can still stand in for the days after it. */
    fun estimating(nowMs: Long): Boolean = !current(nowMs) && standIn(Instant.ofEpochMilli(nowMs).atZone(zoneId).toLocalDate()) != null

    /**
     * Trains planned to leave [station] between [fromMs] and [untilMs], soonest first, in the live
     * feed's shape. With [estimate], days past the end of the timetable take the trains of the same
     * weekday in its last weeks (see [standIn]).
     */
    fun departures(station: Station, fromMs: Long, untilMs: Long, estimate: Boolean = false): List<Arrival> {
        val events = calls[station] ?: return emptyList()
        val zone = zoneId
        // A train after midnight belongs to the day before (its time reads 24:30), so start a day early.
        var day = Instant.ofEpochMilli(fromMs).atZone(zone).toLocalDate().minusDays(1)
        val lastQueried = Instant.ofEpochMilli(untilMs).atZone(zone).toLocalDate()
        val out = ArrayList<Arrival>()
        while (!day.isAfter(lastQueried)) {
            val source = if (estimate) standIn(day) ?: day else day
            val running = services.filterValues { it.runsOn(source) }.keys
            if (running.isNotEmpty()) {
                // GTFS counts a service day's seconds from "noon minus 12 hours", which is midnight except on the two days the clocks change.
                val base = ZonedDateTime.of(day, LocalTime.NOON, zone).minusHours(12).toInstant().toEpochMilli()
                for ((t, i) in events) {
                    val trip = trips[t]
                    if (trip.service !in running) continue
                    val at = base + trip.secs[i] * 1000L
                    if (at < fromMs || at > untilMs) continue
                    val pattern = patterns[trip.pattern]
                    val target = Station.of(pattern.stops.last()) ?: continue
                    out += Arrival(
                        station = station,
                        direction = if (target.side == Side.NY) Direction.TO_NY else Direction.TO_NJ,
                        target = target,
                        headsign = pattern.headsign,
                        atMs = at,
                        colors = pattern.colors,
                    )
                }
            }
            day = day.plusDays(1)
        }
        return out.sortedBy { it.atMs }
    }
}

/**
 * Reads PATH's GTFS schedule (stops, routes, trips, stop_times, calendar, calendar_dates and,
 * if present, frequencies) into a [Timetable]. PATH republishes it every few weeks and its
 * address has moved twice in 2026, so [URL] is the one place to change. An old address keeps
 * answering with its last, expired file, so a timetable that stays expired means: look for a new
 * address (Transitland's feeds/panynj.gov.dmfr.json lists the current one).
 */
object PathTimetable {
    const val URL = "https://www.panynj.gov/content/dam/path/gtfs/PATH_GTFS.zip"
    val NEW_YORK: ZoneId = ZoneId.of("America/New_York")

    /**
     * How long after PATH's timetable runs out its last weeks stand in for the days after it.
     * PATH has been late to post the next timetable before (the Nov 14, 2026 one was still the
     * latest weeks later); past this, the copy is too old to lean on and nothing is guessed.
     */
    const val ESTIMATE_DAYS = 42L

    /**
     * The days PATH runs a holiday service, which an ordinary day cannot stand in for: New Year's
     * Day, Memorial Day, Independence Day, Labor Day, Thanksgiving and Christmas, with the fixed
     * dates also on the weekday they are observed (Friday for a Saturday, Monday for a Sunday).
     */
    fun holiday(d: LocalDate): Boolean {
        fun fixed(month: Int, day: Int): Boolean {
            val h = LocalDate.of(d.year, month, day)
            val observed = when (h.dayOfWeek) {
                java.time.DayOfWeek.SATURDAY -> h.minusDays(1)
                java.time.DayOfWeek.SUNDAY -> h.plusDays(1)
                else -> h
            }
            return d == h || d == observed
        }
        // New Year's Day on a Saturday is observed on the last Friday of the year before.
        if (d.monthValue == 12 && d.dayOfMonth == 31 && d.dayOfWeek == java.time.DayOfWeek.FRIDAY) return true
        val nth = (d.dayOfMonth - 1) / 7 + 1
        val lastOfMonth = d.plusWeeks(1).monthValue != d.monthValue
        return fixed(1, 1) || fixed(7, 4) || fixed(12, 25) ||
            (d.monthValue == 5 && d.dayOfWeek == java.time.DayOfWeek.MONDAY && lastOfMonth) ||
            (d.monthValue == 9 && d.dayOfWeek == java.time.DayOfWeek.MONDAY && nth == 1) ||
            (d.monthValue == 11 && d.dayOfWeek == java.time.DayOfWeek.THURSDAY && nth == 4)
    }

    private const val DAY_MS = 24 * 3_600_000L

    /**
     * Whether [have] (null: nothing yet) should be downloaded again at [nowMs]: weekly while it is
     * good, daily from two days before it runs out, and at once when it came from an old address.
     */
    fun due(have: Timetable?, nowMs: Long): Boolean {
        if (have == null || have.source != URL) return true
        val age = nowMs - have.fetchedAtMs
        val runningOut = !have.current(nowMs + 2 * DAY_MS)
        return age > 7 * DAY_MS || (runningOut && age > DAY_MS)
    }

    /**
     * Which copy to keep after downloading [fresh]. One that has run out, or that only begins on a
     * later day, never replaces a copy that is still good today.
     */
    fun choose(have: Timetable?, fresh: Timetable, nowMs: Long): Timetable =
        (if (have != null && have.covers(nowMs) && !fresh.covers(nowMs)) have.copy(fetchedAtMs = nowMs) else fresh).copy(source = URL)

    /** Larger than any real PATH timetable (about 1.3 MB unzipped in Nov 2026), small enough that a wrong file cannot fill the phone. */
    private const val MAX_FILE_BYTES = 40L * 1024 * 1024

    private val json = Json { ignoreUnknownKeys = true }

    fun encode(t: Timetable): String = json.encodeToString(Timetable.serializer(), t)
    fun decode(raw: String): Timetable = json.decodeFromString(Timetable.serializer(), raw)

    fun ymd(date: LocalDate): Int = date.year * 10_000 + date.monthValue * 100 + date.dayOfMonth
    fun fromYmd(v: Int): LocalDate? = runCatching { LocalDate.of(v / 10_000, v / 100 % 100, v % 100) }.getOrNull()

    /** The .txt files in a zip, by lower-case file name ("stop_times.txt"). */
    fun unzip(bytes: ByteArray): Map<String, String> {
        val out = HashMap<String, String>()
        ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val entry = zip.nextEntry ?: break
                val name = entry.name.substringAfterLast('/').lowercase()
                if (entry.isDirectory || !name.endsWith(".txt")) continue
                val sink = ByteArrayOutputStream()
                while (true) {
                    val n = zip.read(buffer)
                    if (n < 0) break
                    sink.write(buffer, 0, n)
                    require(sink.size() <= MAX_FILE_BYTES) { "$name is too large to be PATH's timetable" }
                }
                out[name] = sink.toString(Charsets.UTF_8.name())
            }
        }
        return out
    }

    /** Rows of a GTFS CSV file as column → value. Handles quotes, a byte-order mark and CRLF. */
    fun csv(text: String?): List<Map<String, String>> {
        if (text.isNullOrBlank()) return emptyList()
        val records = ArrayList<List<String>>()
        var field = StringBuilder()
        var record = ArrayList<String>()
        var quoted = false
        var i = if (text.startsWith('﻿')) 1 else 0
        while (i < text.length) {
            val c = text[i]
            when {
                quoted && c == '"' && i + 1 < text.length && text[i + 1] == '"' -> { field.append('"'); i++ }
                c == '"' -> quoted = !quoted
                !quoted && c == ',' -> { record.add(field.toString()); field = StringBuilder() }
                !quoted && (c == '\n' || c == '\r') -> {
                    if (c == '\r' && i + 1 < text.length && text[i + 1] == '\n') i++
                    record.add(field.toString()); field = StringBuilder()
                    if (record.any { it.isNotBlank() }) records.add(record)
                    record = ArrayList()
                }
                else -> field.append(c)
            }
            i++
        }
        record.add(field.toString())
        if (record.any { it.isNotBlank() }) records.add(record)
        val header = records.firstOrNull()?.map { it.trim().lowercase() } ?: return emptyList()
        return records.drop(1).map { row -> header.indices.associate { header[it] to (row.getOrNull(it)?.trim() ?: "") } }
    }

    /** "25:04:30" → seconds after the service day starts; null when blank or unreadable. */
    fun seconds(raw: String?): Int? {
        val parts = raw?.trim()?.split(':') ?: return null
        if (parts.size != 3) return null
        val (h, m, s) = parts.map { it.toIntOrNull() ?: return null }
        return h * 3600 + m * 60 + s
    }

    private fun normalise(name: String): String = name.lowercase()
        .replace("street", "st").replace("square", "sq").replace("place", "pl")
        .replace("station", "").replace("path", "")
        .filter { it.isLetterOrDigit() }

    /**
     * Which of the 13 stations a GTFS stop is. A platform is resolved through its parent station.
     * Position decides first (the app's coordinates are PATH's own parent stations), then the
     * station's code or name, then a looser position match when one station is clearly closest.
     */
    private class StopMatcher(private val stops: Map<String, Map<String, String>>) {
        private val memo = HashMap<String, Station?>()

        fun station(id: String, depth: Int = 0): Station? = memo.getOrPut(id) {
            val row = stops[id] ?: return@getOrPut null
            val parent = row["parent_station"].orEmpty()
            (if (parent.isNotEmpty() && parent != id && depth < 3) station(parent, depth + 1) else null) ?: match(row)
        }

        private fun match(row: Map<String, String>): Station? {
            val lat = row["stop_lat"]?.toDoubleOrNull()
            val lon = row["stop_lon"]?.toDoubleOrNull()
            val byDistance = if (lat != null && lon != null) Station.entries.map { it to Geo.metres(lat, lon, it) }.sortedBy { it.second } else emptyList()
            byDistance.firstOrNull()?.takeIf { it.second <= 150 }?.let { return it.first }
            listOf(row["stop_code"], row["stop_id"]).firstNotNullOfOrNull { Station.of(it) }?.let { return it }
            val name = normalise(row["stop_name"].orEmpty())
            if (name.isNotEmpty()) {
                Station.entries.firstOrNull { normalise(it.title) == name || normalise(it.short) == name }?.let { return it }
            }
            val (first, second) = byDistance.getOrNull(0) to byDistance.getOrNull(1)
            if (first != null && first.second <= 400 && (second == null || second.second >= first.second * 2)) return first.first
            return null
        }
    }

    /** Builds the [Timetable] from the zip's files. Throws when they are not a usable PATH timetable, so a bad download never replaces a good one. */
    fun parse(files: Map<String, String>, fetchedAtMs: Long): Timetable {
        val stopRows = csv(files["stops.txt"]).associateBy { it["stop_id"].orEmpty() }
        val tripRows = csv(files["trips.txt"])
        val timeRows = csv(files["stop_times.txt"])
        require(stopRows.isNotEmpty() && tripRows.isNotEmpty() && timeRows.isNotEmpty()) { "Not a GTFS timetable: stops, trips or stop_times is missing" }

        val zone = csv(files["agency.txt"]).firstNotNullOfOrNull { row -> row["agency_timezone"]?.takeIf { runCatching { ZoneId.of(it) }.isSuccess } }
            ?: NEW_YORK.id
        val matcher = StopMatcher(stopRows)
        val routeColors = csv(files["routes.txt"]).associate { it["route_id"].orEmpty() to LineColors.parse(it["route_color"]) }

        // Services: weekly patterns, then the dates added or removed (holidays, closures).
        val services = HashMap<String, Timetable.Service>()
        for (row in csv(files["calendar.txt"])) {
            val id = row["service_id"].orEmpty()
            val days = listOf("monday", "tuesday", "wednesday", "thursday", "friday", "saturday", "sunday")
                .foldIndexed(0) { i, acc, day -> if (row[day] == "1") acc or (1 shl i) else acc }
            services[id] = Timetable.Service(days, row["start_date"]?.toIntOrNull() ?: 0, row["end_date"]?.toIntOrNull() ?: 0)
        }
        for ((id, rows) in csv(files["calendar_dates.txt"]).groupBy { it["service_id"].orEmpty() }) {
            val base = services[id] ?: Timetable.Service()
            val added = rows.filter { it["exception_type"] == "1" }.mapNotNull { it["date"]?.toIntOrNull() }
            val removed = rows.filter { it["exception_type"] == "2" }.mapNotNull { it["date"]?.toIntOrNull() }
            services[id] = base.copy(added = (base.added + added).distinct().sorted(), removed = (base.removed + removed).distinct().sorted())
        }

        // Each trip's calls at the 13 stations, in order.
        data class Call(val seq: Int, val station: Station?, val secs: Int?, val stops: Boolean)
        val callsByTrip = HashMap<String, MutableList<Call>>()
        for (row in timeRows) {
            val trip = row["trip_id"].orEmpty()
            val secs = seconds(row["departure_time"]?.takeIf { it.isNotBlank() } ?: row["arrival_time"])
            callsByTrip.getOrPut(trip) { ArrayList() }
                .add(Call(row["stop_sequence"]?.toIntOrNull() ?: 0, matcher.station(row["stop_id"].orEmpty()), secs, stops = row["pickup_type"] != "1" || row["drop_off_type"] != "1"))
        }

        val frequencies = csv(files["frequencies.txt"]).groupBy { it["trip_id"].orEmpty() }
        val patternIndex = HashMap<Timetable.Pattern, Int>()
        val patterns = ArrayList<Timetable.Pattern>()
        val trips = ArrayList<Timetable.Trip>()
        for (row in tripRows) {
            val id = row["trip_id"].orEmpty()
            val calls = callsByTrip[id]?.sortedBy { it.seq } ?: continue
            // A train that ends somewhere the app does not know cannot be given a destination.
            val terminal = calls.lastOrNull()?.station ?: continue
            val kept = ArrayList<Pair<Station, Int>>()
            for (c in calls) {
                // Listed with nobody getting on or off: the train runs through a station that is closed or skipped.
                if (c.station == null || c.secs == null || !c.stops) continue
                // Two platform rows for one station in a row: keep the later, the time it leaves.
                if (kept.lastOrNull()?.first == c.station) kept[kept.size - 1] = c.station to c.secs else kept += c.station to c.secs
            }
            if (kept.size < 2 || kept.last().first != terminal) continue
            val stations = kept.map { it.first }
            // The overnight train, Journal Square to 33rd Street by way of Hoboken: the live feed gives it both lines' colours.
            val viaHoboken = Station.HOBOKEN in stations.drop(1).dropLast(1)
            val colors = if (viaHoboken) listOf(Line.HOB_33.color, Line.JSQ_33.color) else routeColors[row["route_id"]].orEmpty().ifEmpty {
                Line.entries.firstOrNull { line -> line.stations.containsAll(stations) }?.let { listOf(it.color) }.orEmpty()
            }
            // Not trip_headsign: PATH puts the route's name there, the same both ways ("Newark - World Trade Center").
            val headsign = if (viaHoboken) "${terminal.title} via Hoboken" else terminal.title
            val pattern = Timetable.Pattern(stations.map { it.code }, headsign, colors)
            val index = patternIndex.getOrPut(pattern) { patterns.add(pattern); patterns.size - 1 }
            val service = row["service_id"].orEmpty()
            val secs = kept.map { it.second }
            val repeats = frequencies[id]
            if (repeats.isNullOrEmpty()) {
                trips += Timetable.Trip(service, index, secs)
            } else {
                // A frequency-based trip is a template: one train every headway from start to end.
                for (f in repeats) {
                    val start = seconds(f["start_time"]) ?: continue
                    val end = seconds(f["end_time"]) ?: continue
                    val headway = f["headway_secs"]?.toIntOrNull()?.takeIf { it > 0 } ?: continue
                    var t = start
                    while (t < end) {
                        val shift = t - secs.first()
                        trips += Timetable.Trip(service, index, secs.map { it + shift })
                        t += headway
                    }
                }
            }
        }
        require(trips.isNotEmpty()) { "The timetable has no trains at PATH stations" }
        val used = trips.map { it.service }.toSet()
        return Timetable(zone, services.filterKeys { it in used }, patterns, trips, fetchedAtMs)
    }

    /** Unzips and parses a downloaded GTFS zip. */
    fun read(zip: ByteArray, fetchedAtMs: Long): Timetable = parse(unzip(zip), fetchedAtMs)
}
