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

    /** The shape of PATH's file of 22 Dec 2026: the route's name as headsign, one colour overnight, closed stations marked. */
    @Test fun headsignsColoursAndSkippedStationsAsPathWritesThem() {
        val at = app.hudson.core.Geo::position
        val overnight = listOf(Station.JOURNAL_SQUARE, Station.GROVE, Station.NEWPORT, Station.HOBOKEN, Station.CHRISTOPHER, Station.THIRTY_THIRD)
        val real = PathTimetable.parse(
            mapOf(
                "stops.txt" to "stop_id,stop_name,stop_lat,stop_lon\n" + Station.entries.joinToString("\n") { "p${it.code},\"${it.title}\",  ${at(it).first}, ${at(it).second}" },
                "routes.txt" to "route_id,route_color\nATW,FF9900\n",
                "trips.txt" to "route_id,service_id,trip_id,trip_headsign\nATW,A,n,\"Journal Square - 33rd Street via Hoboken\"\nATW,A,j,\"Journal Square - 33rd Street via Hoboken\"\n",
                "stop_times.txt" to "trip_id,departure_time,stop_id,stop_sequence,pickup_type,drop_off_type\n" +
                    overnight.mapIndexed { i, st -> "n,01:0$i:00,p${st.code},$i," + if (st == Station.CHRISTOPHER) "1,1" else "0,0" }.joinToString("\n") + "\n" +
                    overnight.reversed().mapIndexed { i, st -> "j,02:0$i:00,p${st.code},$i,0,0" }.joinToString("\n"),
                "calendar.txt" to GtfsFixture.files.getValue("calendar.txt").replace("WKDY", "A"),
            ),
            0,
        )
        assertEquals(listOf("33rd Street via Hoboken", "Journal Square via Hoboken"), real.patterns.map { it.headsign })
        assertEquals(listOf(0xFF4D92FBL, 0xFFFF9900L), real.patterns.first().colors)
        assertTrue("CHR" !in real.patterns.first().stops && "CHR" in real.patterns.last().stops)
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

/** Which copy of the timetable to keep, and when to fetch another. */
class TimetableUpkeepTest {
    private val day = 24 * 3_600_000L
    private val now = GtfsFixture.at(2026, 11, 24, 7, 0)
    private val good = PathTimetable.parse(GtfsFixture.files, now).copy(source = PathTimetable.URL)

    private fun running(from: Int, to: Int) =
        PathTimetable.parse(GtfsFixture.files + ("calendar.txt" to GtfsFixture.files.getValue("calendar.txt").replace("20261101,20261130", "$from,$to")) - "calendar_dates.txt", now)

    @Test fun aCopyFromAnOldAddressIsFetchedAgainAtOnce() {
        // What phones hold after the update: fetched today, from the address PATH stopped updating.
        assertTrue(PathTimetable.due(good.copy(source = ""), now + 60_000))
        assertTrue(PathTimetable.due(PathTimetable.decode(PathTimetable.encode(good).replace(PathTimetable.URL, "https://old.example/x.zip")), now + 60_000))
        assertTrue(PathTimetable.due(null, now))
        assertTrue(!PathTimetable.due(good, now + day))
        assertTrue(PathTimetable.due(good, now + 7 * day + 1))
        // Within two days of running out, daily.
        assertTrue(PathTimetable.due(good.copy(fetchedAtMs = now + 4 * day), now + 5 * day + 1))
    }

    @Test fun anExpiredOrFutureTimetableNeverReplacesAGoodOne() {
        assertEquals(LocalDate.of(2026, 11, 30), PathTimetable.choose(good, running(20260801, 20261114), now).lastDay)
        assertEquals(LocalDate.of(2026, 11, 30), PathTimetable.choose(good, running(20261201, 20270326), now).lastDay)
        // The new one takes over on its first day, or at once when it already covers today.
        val december = GtfsFixture.at(2026, 12, 1, 0, 30)
        assertEquals(LocalDate.of(2027, 3, 26), PathTimetable.choose(good, running(20261201, 20270326), december).lastDay)
        assertEquals(LocalDate.of(2027, 3, 26), PathTimetable.choose(good, running(20261122, 20270326), now).lastDay)
        assertEquals(PathTimetable.URL, PathTimetable.choose(null, running(20260801, 20261114), now).source)
    }
}

/** What PATH's feed really lists: two trains each way, two per destination at terminals. */
class LiveGapsTest {
    private val now = GtfsFixture.at(2026, 12, 27, 12, 12)

    /** Every station and direction as recorded on Sunday 27 Dec 2026, 12:12: target:seconds:colour. */
    private val sunday = """
        NWK ToNY WTC:1066:D93A30 WTC:2266:D93A30
        HAR ToNJ NWK:1087:D93A30 NWK:2243:D93A30
        HAR ToNY WTC:42:D93A30 WTC:1213:D93A30
        JSQ ToNJ NWK:422:D93A30 NWK:1578:D93A30
        JSQ ToNY 33S:506:FF9900 WTC:697:D93A30 33S:1106:FF9900 WTC:1868:D93A30
        GRV ToNJ NWK:122:D93A30 JSQ:419:FF9900
        GRV ToNY 33S:108:FF9900 33S:708:FF9900
        NEW ToNJ HOB:209:65C100 JSQ:209:FF9900 JSQ:771:FF9900
        NEW ToNY 33S:378:FF9900
        EXP ToNJ NWK:0:D93A30 HOB:69:65C100
        EXP ToNY WTC:1132:D93A30 WTC:1217:65C100
        HOB ToNY 33S:171:4D92FB WTC:711:65C100 33S:771:4D92FB WTC:1911:65C100
        WTC ToNJ NWK:931:D93A30 HOB:991:65C100 NWK:2131:D93A30 HOB:2191:65C100
        CHR ToNJ JSQ:296:FF9900 HOB:493:4D92FB
        CHR ToNY 33S:139:4D92FB 33S:229:FF9900
        09S ToNJ JSQ:256:FF9900 HOB:453:4D92FB
        09S ToNY 33S:244:4D92FB 33S:334:FF9900
        14S ToNJ JSQ:166:FF9900 HOB:363:4D92FB
        14S ToNY 33S:314:4D92FB 33S:404:FF9900
        23S ToNJ JSQ:61:FF9900 HOB:258:4D92FB
        23S ToNY 33S:429:4D92FB 33S:519:FF9900
        33S ToNJ HOB:216:4D92FB JSQ:516:FF9900 HOB:816:4D92FB JSQ:1116:FF9900
    """.trimIndent().lines()

    private fun feed(lines: List<String>): app.hudson.data.feed.FeedSnapshot {
        val stamp = java.time.Instant.ofEpochMilli(now).atZone(GtfsFixture.zone).toOffsetDateTime()
        val stations = lines.map { it.split(' ') }.groupBy { it[0] }.map { (code, rows) ->
            val ways = rows.joinToString(",") { r ->
                val trains = r.drop(2).joinToString(",") { t ->
                    val (target, secs, color) = t.split(':')
                    """{"target":"$target","secondsToArrival":"$secs","lineColor":"$color","headSign":"","lastUpdated":"$stamp"}"""
                }
                """{"label":"${r[1]}","messages":[$trains]}"""
            }
            """{"consideredStation":"$code","destinations":[$ways]}"""
        }
        return RidePathFeed.parse("""{"results":[${stations.joinToString(",")}]}""", now)
    }

    /** Every line both ways, every [everyMin] minutes all day. */
    private fun timetable(everyMin: Int): app.hudson.data.feed.Timetable {
        val patterns = ArrayList<app.hudson.data.feed.Timetable.Pattern>()
        val trips = ArrayList<app.hudson.data.feed.Timetable.Trip>()
        for (line in app.hudson.core.Line.entries) for (way in listOf(line.stations, line.stations.reversed())) {
            patterns += app.hudson.data.feed.Timetable.Pattern(way.map { it.code }, way.last().title, listOf(line.color))
            for (start in 0 until 24 * 60 step everyMin) trips += app.hudson.data.feed.Timetable.Trip("ALL", patterns.lastIndex, way.indices.map { start * 60 + it * 180 })
        }
        return app.hudson.data.feed.Timetable(
            services = mapOf("ALL" to app.hudson.data.feed.Timetable.Service(days = 127, start = 20261222, end = 20270326)), patterns = patterns, trips = trips,
        )
    }

    private fun board(code: String, dir: Direction?, targets: List<Station> = emptyList()) = Favorite.create(Station.of(code)!!, dir, targets, "x")

    @Test fun everyRouteAndDirectionHasATimeWithinTheHalfHour() {
        val snapshot = feed(sunday)
        val tt = timetable(20)
        var liveMissing = 0
        for (line in app.hudson.core.Line.entries) for (way in listOf(line.stations, line.stations.reversed())) for (st in way.dropLast(1)) {
            val dir = if (way.last().side == app.hudson.core.Side.NY) Direction.TO_NY else Direction.TO_NJ
            val fav = Favorite.create(st, dir, listOf(way.last()), "x")
            val live = Boards.select(fav, snapshot.arrivals, now).filter { it.colors == listOf(line.color) }
            val planned = Lookahead.scheduled(fav, tt, snapshot, now).filter { it.colors == listOf(line.color) }
            if (live.isEmpty()) liveMissing++
            val soonest = (live + planned).minOfOrNull { it.atMs }
            assertTrue(soonest != null && soonest <= now + 35 * 60_000L, "${line.code} at ${st.code} to ${way.last().code}: nothing soon")
        }
        // The feed alone leaves routes blank: Grove St and Newport to WTC, on this Sunday.
        assertTrue(liveMissing >= 2, "$liveMissing")
    }

    @Test fun aRouteWithACloseThirdTrainIsNotHiddenBehindAnotherRoutesFarOne() {
        // Journal Square, live: 33rd St to 18 min, WTC to 31 min. The 33rd St trains in between are planned.
        val planned = Lookahead.scheduled(board("JSQ", Direction.TO_NY), timetable(10), feed(sunday), now)
        val between = planned.filter { it.atMs < now + 1868_000L }
        assertTrue(between.isNotEmpty() && between.all { it.label == "33rd St" }, "$between")
        assertTrue(between.all { it.atMs > now + 1106_000L })
    }

    @Test fun oneFarOffTrainDoesNotBlankTheStation() {
        // 14th St as recorded: the overnight train via Hoboken listed 42 minutes out.
        val snapshot = feed(listOf("14S ToNJ HOB:180:4D92FB JSQ:265:FF9900 JSQ:2512:4D92FB,FF9900"))
        val planned = Lookahead.scheduled(board("14S", Direction.TO_NJ), timetable(10), snapshot, now)
        assertTrue(planned.any { it.label == "Hoboken" && it.atMs < now + 20 * 60_000L })
        assertTrue(planned.any { it.label == "Journal Sq" && it.atMs < now + 20 * 60_000L })
    }

    @Test fun oneDirectionDoesNotHideTheOther() {
        // Exchange Place, both ways: New Jersey is known to 1 min, New York to 20.
        val planned = Lookahead.scheduled(board("EXP", null), timetable(10), feed(sunday), now)
        assertTrue(planned.any { it.label == "Newark" && it.atMs < now + 12 * 60_000L })
    }

    @Test fun trainsOfTwoLinesLeavingTogetherAreBothListed() {
        val both = Boards.select(board("CHR", Direction.TO_NY), feed(listOf("CHR ToNY 33S:120:4D92FB 33S:121:FF9900 33S:122:FF9900")).arrivals, now)
        assertEquals(2, both.size)
    }

    @Test fun anAnswerWithoutStationsIsRefused() {
        assertFailsWith<IllegalArgumentException> { RidePathFeed.parse("{}", now) }
        assertFailsWith<IllegalArgumentException> { RidePathFeed.parse("""{"results":[]}""", now) }
        // A quiet night still lists its stations.
        assertTrue(RidePathFeed.parse("""{"results":[{"consideredStation":"NWK","destinations":[]}]}""", now).arrivals.isEmpty())
    }
}

class LookaheadTest {
    private val tt = PathTimetable.parse(GtfsFixture.files, 0)
    private val now = GtfsFixture.at(2026, 11, 24, 7, 55)
    private val grove = Favorite.create(Station.GROVE, Direction.TO_NY, emptyList(), "g")

    @Test fun picksUpAfterTheLastLiveTrainAndSkipsTheOneAlreadyLive() {
        // The 8:13 is live, a minute late: it is not listed again as planned.
        val planned = Lookahead.scheduled(grove, tt, live(arrival(GtfsFixture.at(2026, 11, 24, 8, 14))), nowMs = now)
        // So the next planned train is tomorrow's: the list reaches into the next morning.
        assertEquals(listOf(GtfsFixture.at(2026, 11, 25, 8, 13)), planned.map { it.atMs })

        // With no live word at all, the timetable starts from now.
        val alone = Lookahead.scheduled(grove, tt, null, nowMs = now, horizonMs = 3_600_000L)
        assertEquals(listOf(GtfsFixture.at(2026, 11, 24, 8, 13)), alone.map { it.atMs })
        assertEquals("WTC", alone.single().label)
    }

    @Test fun aPlannedTrainInsideTheLiveWindowIsNotShown() {
        val jsq = Favorite.create(Station.JOURNAL_SQUARE, Direction.TO_NY, emptyList(), "j")
        // A live train at 8:30 means the feed could see 8:10; it is not listed, so it is not coming as planned.
        val planned = Lookahead.scheduled(jsq, tt, live(arrival(GtfsFixture.at(2026, 11, 24, 8, 30), Station.JOURNAL_SQUARE)), nowMs = now)
        assertEquals(listOf(GtfsFixture.at(2026, 11, 25, 0, 30), GtfsFixture.at(2026, 11, 25, 8, 10)), planned.map { it.atMs })
    }

    @Test fun hourHeadingsAndTomorrow() {
        val jsq = Favorite.create(Station.JOURNAL_SQUARE, Direction.TO_NY, emptyList(), "j")
        val planned = Lookahead.scheduled(jsq, tt, null, nowMs = now)
        val rows = Lookahead.rows(planned, now, GtfsFixture.zone)
        assertEquals(listOf("8 AM", "TOMORROW · 12 AM", "TOMORROW · 8 AM"), rows.filterIsInstance<LaterRow.Hour>().map { it.label })
        assertEquals(6, rows.size)
    }

    private fun live(vararg arrivals: app.hudson.data.feed.Arrival) = app.hudson.data.feed.FeedSnapshot(arrivals.toList(), now)

    private fun arrival(atMs: Long, station: Station = Station.GROVE) = app.hudson.data.feed.Arrival(
        station = station, direction = Direction.TO_NY, target = Station.WTC, headsign = "World Trade Center", atMs = atMs, colors = listOf(0xFFD93A30L),
    )
}
