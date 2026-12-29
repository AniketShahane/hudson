#!/usr/bin/env python3
"""What went wrong on the phone, from the logs the app sent.

    python3 -I tools/health/check.py <folder of the ci-hudson-log branch> [--days 7] [--until ISO] [--since-build N]

Every upload holds the phone's whole log, so uploads overlap: a line counts once. A finding that the
same number of days before did not have is marked new. Prints Markdown. Standard library only.
"""
import argparse, collections, datetime as dt, gzip, json, pathlib, re, zlib

UTC = dt.timezone.utc
FILE = re.compile(r"^(\d{8}T\d{6}Z)-(\d+)\.jsonl\.gz$")
ORDER = {"high": 0, "medium": 1, "low": 2}
# Trains from Hoboken to New Jersey run only late at night (core/Lines.kt).
EXPECTED_EMPTY = {"HOB:ToNJ"}
FETCHES = ("feed", "alerts", "timetable")


def load(folder):
    """(uploads as (time, build), events with their build in "build", unreadable files)"""
    uploads, events, damaged = [], {}, []
    for path in sorted(pathlib.Path(folder, "logs").glob("*.gz")):
        m = FILE.match(path.name)
        if not m or m[2] == "1":  # version 1 is the deploy check
            continue
        try:
            with gzip.open(path) as f:
                text = f.read(8 * 1024 * 1024).decode("utf-8", "replace")
        except (OSError, EOFError, zlib.error):
            damaged.append(path.name)
            continue
        uploads.append((dt.datetime.strptime(m[1], "%Y%m%dT%H%M%SZ").replace(tzinfo=UTC), int(m[2])))
        build = None
        for raw in text.splitlines():
            try:
                e = json.loads(raw)
                e["t"], e["e"] = int(e["t"]), str(e["e"])
            except (ValueError, KeyError, TypeError):
                continue
            if e["e"] == "start":
                build = e.get("version")
            # A later upload may have lost the start line that named the build: keep the one that knew.
            if events.get(raw, {}).get("build") is None:
                events[raw] = {**e, "build": build}
    return uploads, sorted(events.values(), key=lambda e: e["t"]), damaged


def where(stack):
    """The first of the app's own frames, without its line number, which moves with every build."""
    m = re.search(r"at (app\.hudson\.[\w.$]+)\(", stack or "")
    return f" at {m[1]}" if m else ""


def faults(events):
    """{(severity, what): [times in ms]}"""
    found = collections.defaultdict(list)
    crashes = [e["t"] for e in events if e["e"] == "crash"]
    for e in events:
        name, error = e["e"], re.sub(r"\d+", "N", str(e.get("error", "")))[:160]
        if name == "crash":
            found["high", f"Crash: {error}{where(e.get('stack'))}"].append(e["t"])
        elif name == "exit":
            # A crash the app wrote down itself needs no second mention by Android.
            if e.get("reason") == "crashed" and any(abs(e["t"] - c) < 60_000 for c in crashes):
                continue
            severity = "low" if e.get("reason") == "out of memory" else "high"
            found[severity, f"Android says the app {e.get('reason')}: {str(e.get('trace') or e.get('about') or '')[:160]}"].append(e["t"])
        elif name == "rescue":
            found["high", "The build kept crashing as it opened, until the rescue screen"].append(e["t"])
        elif name in ("feed.failed", "alerts.failed", "timetable.failed"):
            continue  # judged by how often, below
        elif name == "job.stopped":
            found["low", f"Job stopped by Android: {e.get('name')}, reason {e.get('reason')}"].append(e["t"])
        elif name in ("log.unsent", "update.check.failed"):
            found["low", f"{name}: {error}"].append(e["t"])
        elif e.get("l") in ("W", "E"):
            detail = error or " ".join(f"{k}={v}" for k, v in e.items() if k not in ("t", "l", "e", "build", "stack"))
            found["high" if name in ("update.failed", "update.refused") else "medium", f"{name}: {detail}{where(e.get('stack'))}"].append(e["t"])
    for what in FETCHES:
        bad = [e for e in events if e["e"] == f"{what}.failed"]
        # No network underground is not a fault; an answer that cannot be used is.
        ours = [e for e in bad if not re.match(r"(UnknownHost|Connect|Socket|SSL|InterruptedIO|StreamReset|ConnectionShutdown|EOF)", str(e.get("error")))]
        for e in ours:
            found["medium", f"{what}: {re.sub(r'[0-9]{4,}', 'N', str(e.get('error')))[:160]}"].append(e["t"])
        asked = len(bad) + sum(e["e"] == what for e in events)
        if len(bad) - len(ours) >= 5 and (len(bad) - len(ours)) * 4 > asked:
            found["medium", f"{what}: no answer from PATH for more than a quarter of requests"] = [e["t"] for e in bad]
    # By day every platform has trains. One that is empty most of the time is missing data.
    empty, day = collections.defaultdict(list), 0
    for e in events:
        if e["e"] == "feed" and 6 <= local(e["t"]).hour < 22:
            day += 1
            for spot in set(str(e.get("empty") or "").split()) - EXPECTED_EMPTY:
                empty[spot].append(e["t"])
    for spot, times in empty.items():
        if len(times) >= 5 and len(times) * 2 > day:
            found["medium", f"No live trains at {spot} most of the day"] = times
    stale = [e["t"] for e in events if e["e"] == "timetable" and e.get("current") is False]
    if stale:
        found["medium", "PATH's timetable has run out"] = stale
    return found


def local(ms):
    """New York time, near enough to tell day from night, with no time zone data needed."""
    at = dt.datetime.fromtimestamp(ms / 1000, UTC)
    return at - dt.timedelta(hours=4 if 3 < at.month < 11 else 5)


def report(folder, days, until, since_build=None):
    uploads, events, damaged = load(folder)
    end, span = until.timestamp() * 1000, days * 86_400_000
    now = [e for e in events if end - span <= e["t"] <= end and (since_build is None or (e["build"] or 0) >= since_build)]
    before = set(faults([e for e in events if end - 2 * span <= e["t"] < end - span]))
    out = [f"# Hudson, {days} days to {until:%Y-%m-%d %H:%M}Z", ""]
    findings = [(sev, what, times) for (sev, what), times in faults(now).items()]
    findings += [("medium", f"Unreadable log {name}", []) for name in damaged]
    if not uploads:
        findings.append(("high", "No log from the phone at all", []))
    elif until - uploads[-1][0] > dt.timedelta(hours=60):
        findings.append(("high", f"No log from the phone since {uploads[-1][0]:%Y-%m-%d %H:%M}Z", []))
    count = collections.Counter(e["e"] for e in now)
    builds = sorted({e["build"] for e in now if e["build"]})
    out.append(f"{len(uploads)} logs, {len(now)} events, builds {builds}, opened {count['open']} times, feed {count['feed']} ok and {count['feed.failed']} failed.")
    for sev, what, times in sorted(findings, key=lambda f: (ORDER[f[0]], -len(f[2]))):
        span_text = f" ({len(times)}x, last {dt.datetime.fromtimestamp(max(times) / 1000, UTC):%m-%d %H:%M}Z)" if times else ""
        out.append(f"- **{sev}**{'' if (sev, what) in before or not times else ' new'}: {what}{span_text}")
    if not findings:
        out.append("Nothing went wrong.")
    return "\n".join(out)


if __name__ == "__main__":
    p = argparse.ArgumentParser()
    p.add_argument("folder")
    p.add_argument("--days", type=int, default=7)
    p.add_argument("--until", type=lambda s: dt.datetime.fromisoformat(s).replace(tzinfo=UTC), default=dt.datetime.now(UTC))
    p.add_argument("--since-build", type=int)
    a = p.parse_args()
    print(report(a.folder, a.days, a.until, a.since_build))
