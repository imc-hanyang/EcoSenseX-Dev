"""
Compare phone health and data collection BEFORE vs AFTER the AgentSense agent started acting
(SHADOW -> FULL), for one participant.

Setup (once, same as the other tools):
  python3 -m venv ~/.venvs/hdc && source ~/.venvs/hdc/bin/activate && pip install firebase-admin

Run:
  python tools/compare_agent.py --key ~/keys/hdc-service-account.json --pid 10
Options:
  --split "2026-11-24 08:22"   switch time (local). Default: the last SHADOW->FULL agent record found.
  --days 1                     length of each period on either side of the switch (default 1 day)
  --lookback 3                 days searched for the switch when --split is not given (default 3)
  --csv compare.csv            also save the table

Caveat: a before/after comparison is confounded (charging habits, day of week, phone use, the app
update itself). Treat differences as hints; the fair test is randomising the agent on/off.
Downloads every batch uploaded in the two periods (~100 MB per participant-day).
"""
import argparse, csv, datetime as dt, statistics, sys, time
from collections import Counter, defaultdict

WINDOW_MS = 15 * 60_000
PAGE = 100
LOCAL = dt.datetime.now().astimezone().tzinfo


# ------------------------------------------------------------------ Firestore

def connect(key):
    import firebase_admin
    from firebase_admin import credentials, firestore
    firebase_admin.initialize_app(credentials.Certificate(key))
    return firestore.client()


def iter_batches(db, pid, start, end):
    """Batches uploaded between start and end (+6 h for late uploads), page by page with retries."""
    from google.api_core import exceptions as gexc
    try:
        from google.cloud.firestore_v1 import FieldFilter
    except ImportError:
        from google.cloud.firestore_v1.base_query import FieldFilter
    col = db.collection("participants").document(pid).collection("batches")
    query = (col.where(filter=FieldFilter("uploadedAt", ">=", start))
                .where(filter=FieldFilter("uploadedAt", "<=", end + dt.timedelta(hours=6)))
                .order_by("uploadedAt"))
    last = None
    while True:
        page = query.limit(PAGE)
        if last is not None:
            page = page.start_after(last)
        for attempt in range(4):
            try:
                docs = list(page.stream())
                break
            except (gexc.ServiceUnavailable, gexc.DeadlineExceeded, gexc.InternalServerError):
                if attempt == 3:
                    raise
                time.sleep(2 * (attempt + 1))
        yield from docs
        if len(docs) < PAGE:
            return
        last = docs[-1]


# ------------------------------------------------------------------ collection

class Period:
    def __init__(self, name, start_ms, end_ms):
        self.name, self.start, self.end = name, start_ms, end_ms
        self.battery, self.screen, self.health, self.runtime, self.agent = [], [], [], [], []
        self.windows = defaultdict(set)          # stream -> 15-min window keys with data
        self.delays = []                         # upload delay in minutes
        self.first, self.last = None, None

    def hours(self):
        if self.first is None:
            return 0.0
        return max((self.last - self.first) / 3_600_000, 1e-9)

    def add(self, s, uploaded_ms):
        t = s.get("t")
        if t is None or not (self.start <= t < self.end):
            return
        self.first = t if self.first is None else min(self.first, t)
        self.last = t if self.last is None else max(self.last, t)
        stream, d = s.get("s"), s.get("d") or {}
        self.windows[stream].add(t // WINDOW_MS)
        saved = s.get("savedTimeUtcMillis")
        if uploaded_ms and saved:
            self.delays.append((uploaded_ms - saved) / 60_000)
        if stream == "battery_state":
            self.battery.append((t, d))
        elif stream == "screen_state":
            self.screen.append((t, d))
        elif stream == "device_health":
            self.health.append((t, d))
        elif stream == "app_runtime":
            self.runtime.append((t, d))
        elif stream == "agent_decision":
            self.agent.append((t, d))


KEEP = {"battery_state", "screen_state", "device_health", "app_runtime", "agent_decision"}


def load(db, pid, start_ms, end_ms):
    """One pass over the batches uploaded in [start, end]: values only for the streams the metrics
    need, timestamps for the rest (enough for coverage)."""
    start = dt.datetime.fromtimestamp(start_ms / 1000, dt.timezone.utc)
    end = dt.datetime.fromtimestamp(end_ms / 1000, dt.timezone.utc)
    samples, n = [], 0
    for doc in iter_batches(db, pid, start, end):
        n += 1
        if n % 500 == 0:
            print(f"  {n} batches…", file=sys.stderr)
        b = doc.to_dict()
        up = b.get("uploadedAt")
        up_ms = int(up.timestamp() * 1000) if up is not None else None
        for x in b.get("samples", []):
            stream = x.get("s")
            samples.append(({"s": stream, "t": x.get("t"), "savedTimeUtcMillis": x.get("savedTimeUtcMillis"),
                             "d": x.get("d") if stream in KEEP else None}, up_ms))
    return samples, n


def find_split(samples):
    """Latest agent SHADOW->FULL record."""
    ts = [s["t"] for s, _ in samples if s["s"] == "agent_decision" and (s["d"] or {}).get("type") == "mode"
          and (s["d"] or {}).get("to") == "FULL"]
    return max(ts) if ts else None


def fill(periods, samples):
    for s, up in samples:
        for p in periods:
            p.add(s, up)
    for p in periods:
        for lst in (p.battery, p.screen, p.health, p.runtime, p.agent):
            lst.sort(key=lambda x: x[0])


# ------------------------------------------------------------------ metrics

def mean(xs):
    xs = [x for x in xs if x is not None]
    return statistics.fmean(xs) if xs else None


def pctl(xs, q):
    xs = sorted(x for x in xs if x is not None)
    if not xs:
        return None
    return xs[min(len(xs) - 1, int(round(q * (len(xs) - 1))))]


def share(xs):
    xs = [x for x in xs if x is not None]
    return 100.0 * sum(1 for x in xs if x) / len(xs) if xs else None


def screen_on_at(screen, t):
    """Last known screen state at time t (binary search over the sorted list)."""
    lo, hi = 0, len(screen)
    while lo < hi:
        mid = (lo + hi) // 2
        if screen[mid][0] <= t:
            lo = mid + 1
        else:
            hi = mid
    return bool(screen[lo - 1][1].get("inUse")) if lo else None


def battery_metrics(p):
    out = {}
    drop = {"all": 0.0, "on": 0.0, "off": 0.0}
    hours = {"all": 0.0, "on": 0.0, "off": 0.0}
    low_h = charge_h = covered_h = 0.0
    for (t0, a), (t1, b) in zip(p.battery, p.battery[1:]):
        dh = (t1 - t0) / 3_600_000
        if dh <= 0 or dh > 0.5:          # ignore gaps over 30 min (app stopped or killed)
            continue
        covered_h += dh
        if a.get("charging"):
            charge_h += dh
            continue
        if a.get("lowBattery"):
            low_h += dh
        la, lb = a.get("levelPercent"), b.get("levelPercent")
        if la is None or lb is None or la < 0 or lb < 0 or b.get("charging"):
            continue
        d = max(0.0, la - lb)
        on = screen_on_at(p.screen, t0)
        for k in ("all", "on" if on else "off"):
            drop[k] += d
            hours[k] += dh
    rate = {k: (drop[k] / hours[k] if hours[k] > 0.25 else None) for k in drop}
    days = covered_h / 24 if covered_h else None
    out["Battery drain, unplugged (%/h)"] = rate["all"]
    out["  screen on (%/h)"] = rate["on"]
    out["  screen off (%/h)"] = rate["off"]
    out["Hours from 100% to 20% at this drain"] = 80 / rate["all"] if rate["all"] else None
    out["Low battery (<20%, unplugged), h/day"] = low_h / days if days else None
    out["Time on charger (%)"] = 100 * charge_h / covered_h if covered_h else None
    return out


def heat_metrics(p):
    temps = [d.get("batteryTemperatureCelsius") for _, d in p.health]
    status = [d.get("thermalStatus") for _, d in p.health if d.get("thermalStatus", -1) >= 0]
    head = [d.get("thermalHeadroom") for _, d in p.health if d.get("thermalHeadroom") is not None]
    minutes_hot = 0.0
    for (t0, a), (t1, _) in zip(p.health, p.health[1:]):
        dm = min((t1 - t0) / 60_000, 5.0)      # samples every 3 min; cap gaps at 5 min
        if (a.get("batteryTemperatureCelsius") or 0) > 40:
            minutes_hot += dm
    days = p.hours() / 24 if p.hours() else None
    return {
        "Battery temperature, mean (°C)": mean(temps),
        "Battery temperature, 95th pct (°C)": pctl(temps, 0.95),
        "Minutes above 40 °C per day": minutes_hot / days if days else None,
        "Thermal status ≥ moderate (% of samples)": share([s >= 2 for s in status]) if status else None,
        "Overheating ≥ severe (% of samples)": share([d.get("overheating") for _, d in p.health]),
        "Thermal headroom, mean (1.0 = throttling)": mean(head),
        "Headroom ≥ 0.8 (% of samples)": share([h >= 0.8 for h in head]) if head else None,
    }


def lag_metrics(p):
    cpu = [d.get("appCpuPercentOfDevice") for _, d in p.health]
    free = [d.get("deviceFreeBytes") for _, d in p.health if d.get("deviceFreeBytes")]
    app = [d.get("appTotalBytes") for _, d in p.health if d.get("appTotalBytes")]
    exits = Counter()
    starts = 0
    doze, rare = [], []
    for _, d in p.runtime:
        if d.get("processStart"):
            starts += 1
            ex = d.get("previousProcessExit") or {}
            if ex.get("reasonLabel"):
                exits[ex["reasonLabel"]] += 1
        doze.append(d.get("dozeDeep"))
        b = d.get("standbyBucket")
        if b is not None and b >= 0:
            rare.append(b >= 40)
    days = p.hours() / 24 if p.hours() else None
    per_day = (lambda n: n / days) if days else (lambda n: None)
    return {
        "App CPU, mean (% of phone)": mean(cpu),
        "App CPU, 95th pct (% of phone)": pctl(cpu, 0.95),
        "App process starts per day": per_day(starts),
        "  of which after ANR (freeze)": per_day(exits["anr"]),
        "  of which after low-memory kill": per_day(exits["low_memory"]),
        "  of which after crash": per_day(exits["crash"] + exits["crash_native"]),
        "Deep Doze (% of runtime samples)": share(doze),
        "Standby bucket rare/restricted (%)": share(rare),
        "Free storage, minimum (GB)": min(free) / 1e9 if free else None,
        "App storage, last (MB)": app[-1] / 1e6 if app else None,
    }


def data_metrics(p):
    if p.first is None:
        return {}
    first_w, last_w = p.first // WINDOW_MS, p.last // WINDOW_MS
    total = max(1, last_w - first_w + 1)
    any_w = set().union(*p.windows.values()) if p.windows else set()

    def cov(stream):
        return 100 * len(p.windows.get(stream, ())) / total if stream in p.windows else None
    return {
        "15-min windows with any data (%)": 100 * len(any_w) / total,
        "  with location (%)": cov("location"),
        "  with activity (%)": cov("activity_recognition"),
        "  with accelerometer (%)": cov("accelerometer_raw"),
        "  with battery (%)": cov("battery_state"),
        "Upload delay, median (min)": pctl(p.delays, 0.5),
        "Upload delay, 95th pct (min)": pctl(p.delays, 0.95),
    }


def agent_metrics(p):
    windows = [d for _, d in p.agent if d.get("type") == "window"]
    executed = Counter(d.get("chosen") for d in windows if d.get("executed"))
    requests = sum(1 for _, d in p.agent if d.get("type") == "request" and d.get("status") == "delivered")
    days = p.hours() / 24 if p.hours() else None
    out = {"Participant notifications per day": requests / days if days else None,
           "Agent actions executed per day": sum(executed.values()) / days if days else None}
    for action in sorted(executed):
        out[f"  {action} per day"] = executed[action] / days if days else None
    return out


SECTIONS = [("Battery", battery_metrics), ("Heat", heat_metrics), ("Lag / system (proxies)", lag_metrics),
            ("Data collection", data_metrics), ("Agent", agent_metrics)]


# ------------------------------------------------------------------ report

def fmt(v):
    if v is None:
        return "-"
    return f"{v:,.2f}" if abs(v) < 1000 else f"{v:,.0f}"


def change(a, b):
    if a is None or b is None:
        return ""
    diff = b - a
    rel = f" ({100 * diff / abs(a):+.0f}%)" if a not in (0, None) and abs(a) > 1e-9 else ""
    return f"{diff:+,.2f}{rel}"


def main(argv=None):
    ap = argparse.ArgumentParser()
    ap.add_argument("--key", required=True)
    ap.add_argument("--pid", required=True)
    ap.add_argument("--split", help='local time, e.g. "2026-11-24 08:22"')
    ap.add_argument("--days", type=float, default=1.0)
    ap.add_argument("--lookback", type=float, default=3.0, help="days searched for the switch when --split is not given")
    ap.add_argument("--csv")
    a = ap.parse_args(argv)

    db = connect(a.key)
    now_ms = int(time.time() * 1000)
    span = int(a.days * 86_400_000)
    if a.split:
        split_ms = int(dt.datetime.strptime(a.split, "%Y-%m-%d %H:%M").replace(tzinfo=LOCAL).timestamp() * 1000)
        lo, hi = split_ms - span, min(split_ms + span, now_ms)
    else:
        lo, hi = now_ms - int(a.lookback * 86_400_000), now_ms
    print("Downloading batches…", file=sys.stderr)
    samples, n = load(db, a.pid, lo, hi)
    if not a.split:
        split_ms = find_split(samples)
        if split_ms is None:
            sys.exit(f"No SHADOW→FULL agent record in the last {a.lookback:g} days; "
                     f"pass --split \"YYYY-MM-DD HH:MM\" or a larger --lookback.")
    before = Period("before", split_ms - span, split_ms)
    after = Period("after", split_ms, min(split_ms + span, now_ms))
    fill([before, after], samples)
    split_txt = dt.datetime.fromtimestamp(split_ms / 1000, LOCAL).strftime("%Y-%m-%d %H:%M")

    print(f"\nParticipant {a.pid}: {n} batches. Switch (SHADOW→FULL) at {split_txt}.")
    print(f"Before: {before.hours():.1f} h of data · After: {after.hours():.1f} h of data\n")
    rows = []
    w = 44
    print(f"{'metric':{w}}  {'before':>10}  {'after':>10}  change")
    for title, fn in SECTIONS:
        mb, ma = fn(before), fn(after)
        keys = list(dict.fromkeys(list(mb) + list(ma)))
        if not keys:
            continue
        print(f"\n{title}")
        for k in keys:
            vb, va = mb.get(k), ma.get(k)
            print(f"{k:{w}}  {fmt(vb):>10}  {fmt(va):>10}  {change(vb, va)}")
            rows.append({"section": title, "metric": k.strip(), "before": vb, "after": va})
    print("\nBefore/after is confounded (phone use, charging, the app update). "
          "Treat differences as hints, not proof.")
    if a.csv:
        with open(a.csv, "w", newline="", encoding="utf-8") as fh:
            wtr = csv.DictWriter(fh, fieldnames=["section", "metric", "before", "after"])
            wtr.writeheader()
            wtr.writerows(rows)
        print(f"Saved {len(rows)} rows to {a.csv}")


if __name__ == "__main__":
    main()
