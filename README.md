# Hudson — unofficial PATH train times

An Android app and home-screen widget for PATH departures and alerts. Independent: not made by,
affiliated with or endorsed by the Port Authority of New York and New Jersey.

- **Favorites**: your saved stations, the next train as one giant number.
- **Stations**: all 13 stations as a list (next train each way) or on a live line map; optional
  "stations near you", which lists every station that could be the closest given how sure the
  phone is of its position, and says plainly when location is off, refused or unavailable.
- **Later trains**: under the live trains (the feed lists only the next two or three each way), the list carries on from PATH's published timetable,
  marked *Scheduled* and drawn more quietly (outlined line bar, lighter time), under hour headings
  that stay pinned while you scroll; more appear as you scroll, into tomorrow morning. On a
  station's board they sit behind *Later trains*. A planned train the live feed should already
  show but does not is left out. When PATH's timetable has run out and no newer one is posted, the same
  weekday from its last weeks stands in for up to six weeks, headed *Estimated* (never on holidays); after
  that the app says, in one line, that there is no timetable.
- **Alerts**: PATH's own alert feed, shown on the stations and lines each alert touches rather
  than on a screen of its own.
- **Widget** and **lock-screen tracking**, as below.

Data: `ridepath.json` (arrivals) and `alerts?agency=PATH&hours=24` (alerts) on www.panynj.gov, and
PATH's GTFS timetable `PATH_GTFS.zip`, also on www.panynj.gov (`data/feed/PathTimetable.kt`; Transitland's
`feeds/panynj.gov.dmfr.json` lists the current address if it moves again).
Trains are fetched in the background only while a widget is on the home screen or a train is being tracked.
Twice a day the sideloaded app also looks for a new version and, once a day, sends its log.

**Publishing on Google Play:** see [docs/play/PUBLISHING.md](docs/play/PUBLISHING.md) and
[docs/play/listing.md](docs/play/listing.md). The privacy policy is [docs/privacy.html](docs/privacy.html).

## What it does

- **Widget** (plain RemoteViews, painted at the exact size the launcher gives; the next station is preloaded so a tap only turns the page): one-row strip, square, wide poster, and later trains listed underneath when it is tall.
  The next train is a big countdown drawn by a system `Chronometer`, so it ticks every second
  without waking the app; later trains are clock times, which never go stale.
- **Colors**: Settings → Colors switches the app and widget between the PATH line colors and your
  phone's Material You colors (from the wallpaper, light and dark); the line then shows as an edge bar.
- **Favorites**: default *Exchange Pl → NY* and *WTC → NJ*. Add any station, direction and
  optional terminals in the app. Tap the widget to step through them (each widget
  remembers its own); tap the station name, top-left by the small arrow, to open the app on that station.
- **Commute Live Update**: start from the widget's live button or the app. Up to three trains
  as countdowns (MetricStyle on Android 17), promoted to a Live Update, which One UI shows in the
  Now Bar on the lock screen. Ends by itself after 30 min (adjustable), on Stop, or when dismissed.
- Dynamic colour from the wallpaper throughout; PATH line colours as small dots.

## Data

`https://www.panynj.gov/bin/portauthority/ridepath.json`, the feed behind PATH's own schedule
pages: per station, per direction (ToNY/ToNJ), each train's `secondsToArrival` relative to its
`lastUpdated` stamp. Arrival = stamp + seconds. Unofficial, undocumented: if PANYNJ changes it,
`data/feed/RidePathFeed.kt` is the one file to update.

## Refresh

- Widgets: WorkManager every 15 min (its minimum), plus a one-off fetch ~20 s after the first
  listed train leaves, plus on every tap.
- Live Update: every ~45 s while running (no foreground service).
- App: every 30 s while open.
- Timetable: when the app opens, at most weekly; daily once the copy is within two days of running out.

## Updates and the log

The sideloaded app updates itself from this repository's GitHub releases (Settings → Updates). To release:
raise `versionCode` and `versionName`, put what changed in the first line of `release-notes.txt`, and merge to
`main`; once the build and the update test on an emulator are green, CI publishes it. The Google Play build has none of this.

The app keeps a small log of what loaded, failed or crashed (`log/Log.kt`), without location or saved stations,
and sends it once a day unless that is switched off. How it is read: [docs/health-check.md](docs/health-check.md).

## Lock screen on One UI 9

One UI only lists Samsung widgets on the lock screen. Options:
1. **Live Update (recommended)** — appears in the Now Bar automatically. If it stays in the shade,
   open the app → Commute Live Update → More → *Allow Live Updates*.
2. **Widget via Good Lock → LockStar** → edit lock screen → Add widget → *PATH trains*.

## Build

CI only (GitHub Actions): unit tests + a Robolectric screenshot walkthrough (published to the
`ci-screenshots` branch), then a signed release APK (`hudson-apk` artifact). Install the release
APK. `tools/check-local.sh` runs the pure-Kotlin tests in seconds without the Android SDK.

The keystore in `app/` is a personal sideload key — never use it for a Play Store release.
