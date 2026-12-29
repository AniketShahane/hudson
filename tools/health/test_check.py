import datetime as dt, gzip, json, pathlib, sys, tempfile, unittest
sys.path.insert(0, str(pathlib.Path(__file__).parent))
import check

NOW = dt.datetime(2027, 1, 10, 18, tzinfo=dt.timezone.utc)
T = int(NOW.timestamp() * 1000)
DAY = 86_400_000


def ev(ago_ms, name, level="I", **fields):
    return {"t": T - ago_ms, "l": level, "e": name, **fields}


class Check(unittest.TestCase):
    def run_on(self, *uploads, **kw):
        with tempfile.TemporaryDirectory() as d:
            logs = pathlib.Path(d, "logs"); logs.mkdir()
            for i, (build, events) in enumerate(uploads):
                body = events if isinstance(events, bytes) else gzip.compress("\n".join(json.dumps(e) for e in events).encode())
                (logs / f"20270110T{10 + i}0000Z-{build}.jsonl.gz").write_bytes(body)
            return check.report(d, 7, NOW, **kw)

    def test_quiet_week(self):
        out = self.run_on((27, [ev(5000, "start", version=27), ev(4000, "open"), ev(3000, "feed", trains=90)]))
        self.assertIn("Nothing went wrong", out)
        self.assertIn("builds [27], opened 1 times", out)

    def test_no_log_and_damaged_log(self):
        self.assertIn("No log from the phone at all", self.run_on())
        self.assertIn("Unreadable log", self.run_on((27, b"\x1f\x8bnope")))

    def test_the_deploy_check_is_no_log(self):
        self.assertIn("No log from the phone at all", self.run_on((1, [ev(1, "deploy check")])))

    def test_a_crash_counts_once_and_is_new(self):
        crash = ev(9000, "crash", "E", error="IllegalStateException: x", stack="java\n\tat java.a.b(C.java:1)\n\tat app.hudson.ui.Home.go(Home.kt:12)")
        events = [crash, ev(8900, "exit", "E", reason="crashed")]
        out = self.run_on((27, events), (27, events))
        self.assertIn("**high** new: Crash: IllegalStateException: x at app.hudson.ui.Home.go (1x", out)
        self.assertNotIn("Android says", out)

    def test_no_signal_is_no_fault_but_a_bad_answer_is(self):
        out = self.run_on((27, [ev(9000, "feed.failed", "W", error="UnknownHostException: no"), ev(8000, "feed.failed", "W", error="IOException: PATH feed answered 503")] + [ev(i, "feed") for i in range(9)]))
        self.assertNotIn("UnknownHost", out)
        self.assertIn("feed: IOException: PATH feed answered 503", out)

    def test_an_empty_platform_by_day(self):
        out = self.run_on((27, [ev(i * 60_000, "feed", empty="GRV:ToNJ") for i in range(8)]))
        self.assertIn("No live trains at GRV:ToNJ most of the day", out)
        self.assertNotIn("No live trains", self.run_on((27, [ev(i * 60_000, "feed", empty="HOB:ToNJ") for i in range(8)])))
        night = 12 * 3_600_000
        self.assertNotIn("No live trains", self.run_on((27, [ev(night + i * 60_000, "feed", empty="GRV:ToNJ") for i in range(8)])))

    def test_only_newer_builds_when_asked(self):
        events = [ev(9000, "start", version=27), ev(8000, "widget.failed", "E", error="x"), ev(7000, "start", version=28)]
        self.assertIn("widget.failed", self.run_on((28, events)))
        self.assertNotIn("widget.failed", self.run_on((28, events), since_build=28))


if __name__ == "__main__":
    unittest.main()
