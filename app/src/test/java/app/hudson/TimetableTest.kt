package app.hudson

import app.hudson.core.Direction
import app.hudson.core.Station
import app.hudson.data.feed.PathTimetable
import app.hudson.data.feed.RidePathFeed
import app.hudson.domain.Boards
import app.hudson.domain.Favorite
import app.hudson.domain.LaterRow
import app.hudson.domain.Lookahead
import app.hudson.domain.TimetableState
import java.io.ByteArrayOutputStream
import java.time.LocalDate
import java.time.ZonedDateTime
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * A small GTFS timetable in PATH's shape: parent stations with platforms under them, one stop
 * matched only by name, Newark–WTC both ways on weekdays, a train after midnight, a weekend
 * service run by frequency, and Thanksgiving (26 Nov 2026) taken out of the weekday service.
 */
object GtfsFixture {
    val files = mapOf(
        "agency.txt" to "agency_id,agency_name,agency_url,agency_timezone\r\nPATH,\"Port Authority Trans-Hudson\",https://www.panynj.gov,America/New_York\r\n",
        "stops.txt" to "﻿stop_id,stop_name,stop_lat,stop_lon,location_type,parent_station\n" +
            "26733,Newark,40.73454,-74.16375,1,\n" +
            "781719,Newark Platform A,40.73460,-74.16380,0,26733\n" +
            "26729,Harrison,40.73942,-74.15587,1,\n" +
            "26731,Journal Square,40.73301,-74.06289,1,\n" +
            "26728,Grove Street,40.71966,-74.04245,1,\n" +
            "26727,Exchange Place,,,1,\n" +
            "781741,Exchange Pl Track 1,,,0,26727\n" +
            "26734,World Trade Center,40.71271,-74.01193,1,\n",
        "routes.txt" to "route_id,route_short_name,route_long_name,route_type,route_color\n862,NWK-WTC,\"Newark - World Trade Center\",1,D93A30\n",
        "trips.txt" to "route_id,service_id,trip_id,trip_headsign\n" +
            "862,WKDY,t1,World Trade Center\n" +
            "862,WKDY,t2,Newark\n" +
            "862,WKDY,late,World Trade Center\n" +
            "862,WKND,f1,World Trade Center\n" +
            "862,WKDY,lost,Somewhere\n",
        "stop_times.txt" to "trip_id,arrival_time,departure_time,stop_id,stop_sequence\n" +
            // Listed out of order on purpose: stop_sequence decides.
            "t1,08:20:00,08:20:00,26734,6\n" +
            "t1,08:00:00,08:00:00,781719,1\n" +
            "t1,08:03:00,08:03:00,26729,2\n" +
            "t1,08:10:00,08:10:00,26731,3\n" +
            "t1,08:13:00,08:13:00,26728,4\n" +
            "t1,08:16:00,08:16:00,781741,5\n" +
            "t2,09:00:00,09:00:00,26734,1\n" +
            "t2,09:04:00,09:04:00,781741,2\n" +
            "t2,09:20:00,09:20:00,26733,3\n" +
            "late,24:30:00,24:30:00,26731,1\n" +
            "late,24:40:00,24:40:00,26734,2\n" +
            "f1,10:00:00,10:00:00,26731,1\n" +
            "f1,10:06:00,10:06:00,781741,2\n" +
            "f1,10:10:00,10:10:00,26734,3\n" +
            "lost,08:00:00,08:00:00,26731,1\n" +
            "lost,08:30:00,08:30:00,nowhere,2\n",
        "calendar.txt" to "service_id,monday,tuesday,wednesday,thursday,friday,saturday,sunday,start_date,end_date\n" +
            "WKDY,1,1,1,1,1,0,0,20261101,20261130\n" +
            "WKND,0,0,0,0,0,1,1,20261101,20261130\n",
        "calendar_dates.txt" to "service_id,date,exception_type\nWKDY,20261126,2\nWKND,20261126,1\n",
        "frequencies.txt" to "trip_id,start_time,end_time,headway_secs\nf1,10:00:00,11:00:00,1200\n",
    )

    val zone = java.time.ZoneId.of("America/New_York")
    fun at(y: Int, mo: Int, d: Int, h: Int, mi: Int = 0): Long = ZonedDateTime.of(y, mo, d, h, mi, 0, 0, zone).toInstant().toEpochMilli()

    fun zip(): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { z ->
            for ((name, text) in files) {
                z.putNextEntry(ZipEntry("PATHGTFS/$name"))
                z.write(text.toByteArray())
                z.closeEntry()
            }
            z.putNextEntry(ZipEntry("readme.pdf")); z.write(byteArrayOf(1, 2, 3)); z.closeEntry()
        }
        return out.toByteArray()
    }
}

class TimetableTest {
    private val tt = PathTimetable.read(GtfsFixture.zip(), 0)
    private val tuesday = GtfsFixture.at(2026, 11, 24, 7, 0)

    @Test fun readsTheZipAndSkipsTrainsToUnknownStations() {
        // t1, t2, late, three trains made from the frequency template; "lost" ends nowhere the app knows.
        assertEquals(6, tt.trips.size)
        assertEquals("America/New_York", tt.zone)
        assertEquals(LocalDate.of(2026, 11, 30), tt.lastDay)
    }

    @Test fun platformsResolveToTheirStationAndNamesWorkWithoutCoordinates() {
        val t1 = tt.patterns[tt.trips.first().pattern]
        assertEquals(listOf("NWK", "HAR", "JSQ", "GRV", "EXP", "WTC"), t1.stops)
        assertEquals(listOf(0xFFD93A30L), t1.colors)
    }

    @Test fun departuresInTheFeedShapeWithDirectionFromTheTerminal() {
        val exp = tt.departures(Station.EXCHANGE_PLACE, tuesday, tuesday + 4 * 3_600_000L)
        assertEquals(listOf(GtfsFixture.at(2026, 11, 24, 8, 16), GtfsFixture.at(2026, 11, 24, 9, 4)), exp.map { it.atMs })
        assertEquals(listOf(Direction.TO_NY, Direction.TO_NJ), exp.map { it.direction })
        assertEquals(listOf(Station.WTC, Station.NEWARK), exp.map { it.target })
        // A terminal is where trains end: nothing leaves WTC on t1.
        assertTrue(tt.departures(Station.WTC, tuesday, tuesday + 90 * 60_000L).isEmpty())
    }

    @Test fun trainsAfterMidnightBelongToTheDayBefore() {
        val jsq = tt.departures(Station.JOURNAL_SQUARE, GtfsFixture.at(2026, 11, 24, 23, 0), GtfsFixture.at(2026, 11, 25, 2, 0))
        assertEquals(listOf(GtfsFixture.at(2026, 11, 25, 0, 30)), jsq.map { it.atMs })
    }

    @Test fun holidaysAndWeekendsFollowTheCalendar() {
        val thanksgiving = GtfsFixture.at(2026, 11, 26, 7, 0)
        val jsq = tt.departures(Station.JOURNAL_SQUARE, thanksgiving, thanksgiving + 5 * 3_600_000L)
        // The weekday train is cancelled; the weekend service runs every 20 minutes from 10.
        assertEquals(listOf(600L, 620L, 640L), jsq.map { (it.atMs - GtfsFixture.at(2026, 11, 26, 0)) / 60_000 })
    }

    @Test fun anExpiredTimetableListsNothingUnlessAskedToEstimate() {
        val december = GtfsFixture.at(2026, 12, 3, 7, 0)
        assertTrue(tt.departures(Station.JOURNAL_SQUARE, december, december + 24 * 3_600_000L).isEmpty())
        assertEquals(TimetableState.ESTIMATED, Lookahead.state(tt, december))
        assertEquals(TimetableState.CURRENT, Lookahead.state(tt, tuesday))
        assertEquals(TimetableState.NONE, Lookahead.state(null, tuesday))
        assertTrue(Lookahead.expiredNote(tt).contains("Nov 30"))
        assertTrue(Lookahead.estimatedNote(tt).contains("Nov 30"))
    }

    @Test fun pastItsEndTheSameWeekdayFromTheLastOrdinaryWeekStandsIn() {
        // Thursday Dec 3: Thanksgiving (Nov 26) is not ordinary, so Thursday Nov 19 stands in.
        assertEquals(LocalDate.of(2026, 11, 19), tt.standIn(LocalDate.of(2026, 12, 3)))
        assertEquals(LocalDate.of(2026, 11, 30), tt.standIn(LocalDate.of(2026, 12, 7)))
        assertEquals(LocalDate.of(2026, 11, 29), tt.standIn(LocalDate.of(2026, 12, 6)))
        val december = GtfsFixture.at(2026, 12, 3, 7, 0)
        val exp = tt.departures(Station.EXCHANGE_PLACE, december, december + 4 * 3_600_000L, estimate = true)
        assertEquals(listOf(GtfsFixture.at(2026, 12, 3, 8, 16), GtfsFixture.at(2026, 12, 3, 9, 4)), exp.map { it.atMs })
        // Asked only for estimates, days the timetable still covers come from the timetable itself.
        assertEquals(
            tt.departures(Station.EXCHANGE_PLACE, tuesday, tuesday + 4 * 3_600_000L),
            tt.departures(Station.EXCHANGE_PLACE, tuesday, tuesday + 4 * 3_600_000L, estimate = true),
        )
    }

    @Test fun holidaysAndOldCopiesAreNotGuessed() {
        assertEquals(null, tt.standIn(LocalDate.of(2026, 12, 25)))
        assertEquals(null, tt.standIn(LocalDate.of(2027, 1, 1)))
        val christmas = GtfsFixture.at(2026, 12, 25, 7, 0)
        assertTrue(tt.departures(Station.EXCHANGE_PLACE, christmas, christmas + 4 * 3_600_000L, estimate = true).isEmpty())
        assertEquals(TimetableState.EXPIRED, Lookahead.state(tt, christmas))
        // Six weeks after it ran out, nothing more is estimated.
        val february = GtfsFixture.at(2027, 2, 2, 7, 0)
        assertEquals(TimetableState.EXPIRED, Lookahead.state(tt, february))
    }

    @Test fun holidayDates() {
        listOf(
            LocalDate.of(2026, 11, 26), LocalDate.of(2026, 12, 25), LocalDate.of(2027, 1, 1), LocalDate.of(2027, 5, 31),
            LocalDate.of(2027, 7, 5), LocalDate.of(2027, 9, 6), LocalDate.of(2027, 12, 24), LocalDate.of(2027, 12, 31),
        ).forEach { assertTrue(PathTimetable.holiday(it), "$it is a holiday") }
        listOf(LocalDate.of(2026, 12, 3), LocalDate.of(2026, 11, 19), LocalDate.of(2027, 5, 24), LocalDate.of(2027, 9, 13))
            .forEach { assertTrue(!PathTimetable.holiday(it), "$it is not a holiday") }
    }

    @Test fun survivesTheTripToDiskAndBack() {
        val back = PathTimetable.decode(PathTimetable.encode(tt))
        assertEquals(tt, back)
        assertEquals(
            tt.departures(Station.EXCHANGE_PLACE, tuesday, tuesday + 4 * 3_600_000L),
            back.departures(Station.EXCHANGE_PLACE, tuesday, tuesday + 4 * 3_600_000L),
        )
    }

    @Test fun refusesFilesThatAreNotATimetable() {
        assertFailsWith<IllegalArgumentException> { PathTimetable.parse(mapOf("stops.txt" to "stop_id\n1\n"), 0) }
        assertFailsWith<Exception> { PathTimetable.read("<html>Not found</html>".toByteArray(), 0) }
    }

    @Test fun csvHandlesQuotesAndBlankLines() {
        val rows = PathTimetable.csv("a,b\r\n\"x, \"\"y\"\"\",2\r\n\r\n3,\n")
        assertEquals(listOf(mapOf("a" to "x, \"y\"", "b" to "2"), mapOf("a" to "3", "b" to "")), rows)
        assertEquals(90_000, PathTimetable.seconds("25:00:00"))
        assertEquals(null, PathTimetable.seconds(""))
    }
}

class LookaheadTest {
    private val tt = PathTimetable.parse(GtfsFixture.files, 0)
    private val now = GtfsFixture.at(2026, 11, 24, 7, 55)
    private val grove = Favorite.create(Station.GROVE, Direction.TO_NY, emptyList(), "g")

    @Test fun picksUpAfterTheLastLiveTrainAndSkipsTheOneAlreadyLive() {
        // The 8:13 is live, a minute late: it is not listed again as planned.
        val live = Boards.select(grove, listOf(arrival(GtfsFixture.at(2026, 11, 24, 8, 14))), now)
        val planned = Lookahead.scheduled(grove, tt, live, liveFresh = true, nowMs = now)
        // So the next planned train is tomorrow's: the list reaches into the next morning.
        assertEquals(listOf(GtfsFixture.at(2026, 11, 25, 8, 13)), planned.map { it.atMs })

        // With no live word at all, the timetable starts from now.
        val alone = Lookahead.scheduled(grove, tt, emptyList(), liveFresh = false, nowMs = now, horizonMs = 3_600_000L)
        assertEquals(listOf(GtfsFixture.at(2026, 11, 24, 8, 13)), alone.map { it.atMs })
        assertEquals("WTC", alone.single().label)
    }

    @Test fun aPlannedTrainInsideTheLiveWindowIsNotShown() {
        val jsq = Favorite.create(Station.JOURNAL_SQUARE, Direction.TO_NY, emptyList(), "j")
        // A live train at 8:30 means the feed could see 8:10; it is not listed, so it is not coming as planned.
        val live = Boards.select(jsq, listOf(arrival(GtfsFixture.at(2026, 11, 24, 8, 30), Station.JOURNAL_SQUARE)), now)
        val planned = Lookahead.scheduled(jsq, tt, live, liveFresh = true, nowMs = now)
        assertEquals(listOf(GtfsFixture.at(2026, 11, 25, 0, 30), GtfsFixture.at(2026, 11, 25, 8, 10)), planned.map { it.atMs })
    }

    @Test fun hourHeadingsAndTomorrow() {
        val jsq = Favorite.create(Station.JOURNAL_SQUARE, Direction.TO_NY, emptyList(), "j")
        val planned = Lookahead.scheduled(jsq, tt, emptyList(), liveFresh = false, nowMs = now)
        val rows = Lookahead.rows(planned, now, GtfsFixture.zone)
        assertEquals(listOf("8 AM", "TOMORROW · 12 AM", "TOMORROW · 8 AM"), rows.filterIsInstance<LaterRow.Hour>().map { it.label })
        assertEquals(6, rows.size)
    }

    private fun arrival(atMs: Long, station: Station = Station.GROVE) = app.hudson.data.feed.Arrival(
        station = station, direction = Direction.TO_NY, target = Station.WTC, headsign = "World Trade Center", atMs = atMs, colors = listOf(0xFFD93A30L),
    )
}
