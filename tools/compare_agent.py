"""
Compare phone health and data collection BEFORE vs AFTER an EcoSenseX switch, for one participant.
Switch used (choose with --switch):
  install  (default) EcoSenseX v2 / app 2.x started on the phone: before vs after the agent
  setting  test setting changed on the debug screen (e.g. 1 -> 5)
  v1       v1 agent SHADOW -> FULL
  any      the latest of the above

Setup (once, same as the other tools):
  python3 -m venv ~/.venvs/hdc && source ~/.venvs/hdc/bin/activate && pip install firebase-admin

Run:
  python tools/compare_agent.py --key ~/keys/hdc-service-account.json --pid 10
Same phone, new account after installing v2 (participant id changed, e.g. 03 -> 25):
  python tools/compare_agent.py --key ~/keys/hdc-service-account.json --pid-before 03 --pid-after 25
  (before = the last --days of 03's data, after = the first --days of 25's data; or pass --split)
Options:
  --split "2026-11-24 08:22"   switch time (local). Default: the latest switch found (see above).
  --switch install|setting|v1|any  which kind of switch to look for (default: install)
  --days 1                     length of each period on either side of the switch (default 1 day)
  --lookback 3                 days searched for the switch when --split is not given (default 3)
  --csv compare.csv            also save the table
  --full                       all metric groups (heat, lag, coverage, agent); default is the focus set:
                               battery temperature / state of charge, CPU, Wi-Fi / mobile data usage

All participants at once (only those with data on both sides of a switch), averaged, with a report:
  python tools/compare_agent.py --key ~/keys/hdc-service-account.json --all --pairs 03:25 --pdf agent_report.pdf
  --pairs 03:25,04:26          re-enrolled phones (old:new participant id), compared as one participant
  --only 09,10,25              limit to these participant ids
  --report agent_report.md     Markdown report (always written with --all); --pdf needs: pip install reportlab

Caveat: a before/after comparison is confounded (charging habits, day of week, phone use, the app
update itself). Treat differences as hints; the fair test is randomising the agent on/off.
Downloads every batch uploaded in the two periods (~100 MB per participant-day).
"""
import argparse, csv, datetime as dt, json, statistics, sys, time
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
        self.network, self.uploads = [], []      # network_state samples; (upload time, batch bytes)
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
        if s.get("s") == "_upload":               # one pseudo-record per uploaded batch (see load)
            self.uploads.append((t, (s.get("d") or {}).get("bytes", 0)))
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
        elif stream == "network_state":
            self.network.append((t, d))


KEEP = {"battery_state", "screen_state", "device_health", "app_runtime", "agent_decision", "network_state"}


def load(db, pid, start_ms, end_ms):
    """One pass over the batches uploaded in [start, end]: values only for the streams the metrics
    need, timestamps for the rest (enough for coverage)."""
    start = dt.datetime.fromtimestamp(start_ms / 1000, dt.timezone.utc)
    end = dt.datetime.fromtimestamp(end_ms / 1000, dt.timezone.utc)
    samples, n = [], 0
    load.models = Counter()
    load.versions = {}          # app version -> [first sample t, last sample t, batches]
    for doc in iter_batches(db, pid, start, end):
        n += 1
        if n % 500 == 0:
            print(f"  {n} batches…", file=sys.stderr)
        b = doc.to_dict()
        dev = b.get("device") or {}
        if dev.get("model"):
            load.models[f"{dev.get('manufacturer', '')} {dev.get('model')}".strip()] += 1
        ts = [x.get("t") for x in b.get("samples", []) if x.get("t")]
        if ts:
            v = load.versions.setdefault(str(dev.get("appVersionName") or "?"), [min(ts), max(ts), 0])
            v[0], v[1], v[2] = min(v[0], min(ts)), max(v[1], max(ts)), v[2] + 1
        up = b.get("uploadedAt")
        up_ms = int(up.timestamp() * 1000) if up is not None else None
        if up_ms is not None:
            # Size of what the app sent for this batch (JSON; Firestore's own overhead not included).
            samples.append(({"s": "_upload", "t": up_ms, "savedTimeUtcMillis": None,
                             "d": {"bytes": len(json.dumps(b, default=str).encode("utf-8"))}}, up_ms))
        for x in b.get("samples", []):
            stream = x.get("s")
            samples.append(({"s": stream, "t": x.get("t"), "savedTimeUtcMillis": x.get("savedTimeUtcMillis"),
                             "d": x.get("d") if stream in KEEP else None}, up_ms))
    return samples, n


def edge_upload_ms(db, pid, latest):
    """Upload time of the participant's last (latest=True) or first batch, or None."""
    from google.cloud import firestore as gfs
    col = db.collection("participants").document(pid).collection("batches")
    docs = list(col.order_by("uploadedAt", direction=gfs.Query.DESCENDING if latest else gfs.Query.ASCENDING).limit(1).stream())
    up = docs[0].to_dict().get("uploadedAt") if docs else None
    return int(up.timestamp() * 1000) if up is not None else None


def find_split(samples, kind="any"):
    """Latest switch of the requested kind: (time_ms, label) or (None, what was seen)."""
    agent = [(s["t"], s["d"] or {}) for s, _ in samples if s["s"] == "agent_decision" and s["t"]]
    agent.sort(key=lambda x: x[0])
    cands = []
    if kind in ("any", "v1"):
        cands += [(t, "v1 agent SHADOW→FULL") for t, d in agent if d.get("type") == "mode" and d.get("to") == "FULL"]
    if kind in ("any", "setting"):
        cands += [(t, f"test setting {d.get('from')}→{d.get('to')}") for t, d in agent if d.get("type") == "setting"]
    if kind in ("any", "install"):
        first_v2 = next((t for t, d in agent if "setting" in d and "rule_pack_version" in d), None)
        earliest = min((s["t"] for s, _ in samples if s["t"]), default=None)
        # Only a switch if the phone was already collecting before v2 started.
        if first_v2 is not None and earliest is not None and first_v2 - earliest >= 3_600_000:
            cands.append((first_v2, "EcoSenseX v2 installed"))
        # Fallback: the app version in the uploads changed to 2.x (works even if the agent wrote nothing).
        vers = getattr(load, "versions", {})
        major = lambda v: int(v.split(".")[0]) if v.split(".")[0].isdigit() else 0
        old = [r[0] for v, r in vers.items() if 0 < major(v) < 2]
        new = [r[0] for v, r in vers.items() if major(v) >= 2]
        if old and new and min(new) > min(old):
            cands.append((min(new), "app 2.x installed (from uploads)"))
    if cands:
        return max(cands)
    kinds = Counter("v2" if "setting" in d else "v1" for _, d in agent)
    seen = ", ".join(f"{k} {v}" for k, v in kinds.items()) or "none"
    return None, f"agent records seen: {seen}"


def describe_versions():
    """App versions found in the uploads, for the 'no switch' message."""
    when = lambda ms: dt.datetime.fromtimestamp(ms / 1000, LOCAL).strftime("%m-%d %H:%M")
    rows = sorted(getattr(load, "versions", {}).items(), key=lambda kv: kv[1][0])
    return "\n".join(f"  app {v}: {when(r[0])} – {when(r[1])} ({r[2]} batches)" for v, r in rows) or "  (no app version in the uploads)"


def fill(periods, samples):
    for s, up in samples:
        for p in periods:
            p.add(s, up)
    for p in periods:
        for lst in (p.battery, p.screen, p.health, p.runtime, p.agent, p.network, p.uploads):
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

    def cov(*streams):
        # v2 renamed accelerometer_raw → accelerometer_summary (1-min summaries); count either.
        hit = set().union(*(p.windows[s] for s in streams if s in p.windows)) if any(s in p.windows for s in streams) else None
        return 100 * len(hit) / total if hit is not None else None
    return {
        "15-min windows with any data (%)": 100 * len(any_w) / total,
        "  with location (%)": cov("location"),
        "  with activity (%)": cov("activity_recognition"),
        "  with accelerometer (%)": cov("accelerometer_raw", "accelerometer_summary"),
        "  with gyroscope (%)": cov("gyroscope_raw"),
        "  with battery (%)": cov("battery_state"),
        "Upload delay, median (min)": pctl(p.delays, 0.5),
        "Upload delay, 95th pct (min)": pctl(p.delays, 0.95),
    }


def agent_metrics(p):
    days = p.hours() / 24 if p.hours() else None
    per_day = lambda n: n / days if days else None
    ds = [d for _, d in p.agent]
    if any("setting" in d for d in ds):                      # v2 events
        acts = [d for d in ds if d.get("type") == "action" and d.get("executed", True)]
        executed = Counter(d.get("action") for d in acts)
        out = {"Participant notifications per day": per_day(sum(1 for d in acts if d.get("user_facing"))),
               "Agent actions executed per day": per_day(len(acts)),
               "Actions blocked by the contract per day": per_day(sum(1 for d in ds if d.get("type") == "shield_block"))}
        mins = Counter()
        for d in ds:
            if d.get("type") == "mode_change":
                mins[d.get("from")] += d.get("prev_minutes") or 0
        total = sum(mins.values())
        for m in ("full", "idle", "sleep"):
            if total:
                out[f"  time in {m} mode (%)"] = 100 * mins[m] / total
        ends = [d for d in ds if d.get("type") == "carry_end"]
        real = sum(d.get("real_samples", 0) for d in ends)
        if real:
            out["Carry-forward wrong skips (%)"] = 100 * sum(d.get("changed_samples", 0) for d in ends) / real
        for action in sorted(executed):
            out[f"  {action} per day"] = per_day(executed[action])
        return out
    windows = [d for d in ds if d.get("type") == "window"]  # v1 records
    executed = Counter(d.get("chosen") for d in windows if d.get("executed"))
    requests = sum(1 for d in ds if d.get("type") == "request" and d.get("status") == "delivered")
    out = {"Participant notifications per day": per_day(requests),
           "Agent actions executed per day": per_day(sum(executed.values()))}
    for action in sorted(executed):
        out[f"  {action} per day"] = per_day(executed[action])
    return out


# ------------------------------------------------------------------ focus report (default)

def focus_battery(p):
    temps = [d.get("batteryTemperatureCelsius") for _, d in p.health if d.get("batteryTemperatureCelsius") is not None]
    if not temps:
        temps = [d.get("temperatureCelsius") for _, d in p.battery if d.get("temperatureCelsius") is not None]
    levels = [d.get("levelPercent") for _, d in p.battery if (d.get("levelPercent") or -1) >= 0]
    full = battery_metrics(p)
    return {
        "Temperature, mean (°C)": mean(temps),
        "Temperature, 95th pct (°C)": pctl(temps, 0.95),
        "Temperature, max (°C)": max(temps) if temps else None,
        "State of charge, mean (%)": mean(levels),
        "State of charge, min (%)": min(levels) if levels else None,
        "Drain while unplugged (%/h)": full["Battery drain, unplugged (%/h)"],
        "  screen on (%/h)": full["  screen on (%/h)"],
        "  screen off (%/h)": full["  screen off (%/h)"],
        "Time below 20% (h/day)": full["Low battery (<20%, unplugged), h/day"],
        "Time on charger (%)": full["Time on charger (%)"],
    }


def focus_cpu(p):
    cpu = [d.get("appCpuPercentOfDevice") for _, d in p.health if d.get("appCpuPercentOfDevice") is not None]
    return {
        "App CPU, mean (% of phone)": mean(cpu),
        "App CPU, 95th pct (% of phone)": pctl(cpu, 0.95),
        "App CPU, max (% of phone)": max(cpu) if cpu else None,
    }


def network_at(network, t):
    """'wifi', 'mobile', 'offline' or None: the last network sample at or before t (within 30 min)."""
    lo, hi, best = 0, len(network) - 1, None
    while lo <= hi:
        mid = (lo + hi) // 2
        if network[mid][0] <= t:
            best, lo = mid, mid + 1
        else:
            hi = mid - 1
    if best is None or t - network[best][0] > 30 * 60_000:
        return None
    d = network[best][1]
    return "wifi" if d.get("wifi") else "mobile" if d.get("mobileData") else "offline" if d.get("offline") else None


def focus_data(p):
    days = p.hours() / 24 if p.hours() else None
    if not days or not p.uploads:
        return {}
    by = Counter()
    for t, b in p.uploads:
        by[network_at(p.network, t) or "unknown"] += b
    total = sum(by.values())
    mb = lambda x: x / 1e6 / days
    return {
        "Uploaded, total (MB/day)": mb(total),
        "  over Wi-Fi (MB/day)": mb(by["wifi"]),
        "  over mobile data (MB/day)": mb(by["mobile"]),
        "  network unknown (MB/day)": mb(by["unknown"] + by["offline"]),
        "Share over mobile data (%)": 100 * by["mobile"] / total if total else None,
        "Uploads (batches/day)": len(p.uploads) / days,
    }


FOCUS_SECTIONS = [("Battery", focus_battery), ("CPU", focus_cpu),
                  ("Data usage", focus_data)]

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


class Skip(Exception):
    """A participant that cannot be compared (no switch, no data); the message says why."""


def when(ms):
    return dt.datetime.fromtimestamp(ms / 1000, LOCAL).strftime("%Y-%m-%d %H:%M")


def parse_local(text):
    return int(dt.datetime.strptime(text, "%Y-%m-%d %H:%M").replace(tzinfo=LOCAL).timestamp() * 1000)


ACTIVE_SECTIONS = None   # set in main(): FOCUS_SECTIONS (default) or SECTIONS (--full)


def metric_rows(before, after):
    rows = []
    for title, fn in (ACTIVE_SECTIONS or FOCUS_SECTIONS):
        mb, ma = fn(before), fn(after)
        for k in dict.fromkeys(list(mb) + list(ma)):
            rows.append({"section": title, "metric": k, "before": mb.get(k), "after": ma.get(k)})
    return rows


def top_model(models):
    return models.most_common(1)[0][0] if models else None


MAX_LOOKBACK_DAYS = 21


def v2_from_start(samples):
    """True when the v2 agent is already running at the start of the loaded data (install is earlier)."""
    ts = [x["t"] for x, _ in samples if x["t"]]
    v2 = [x["t"] for x, _ in samples if x["s"] == "agent_decision" and x["t"] and "setting" in (x["d"] or {})]
    vers = getattr(load, "versions", {})
    new = [r[0] for v, r in vers.items() if v[:1].isdigit() and int(v.split(".")[0]) >= 2]
    old = [r[0] for v, r in vers.items() if v[:1].isdigit() and 0 < int(v.split(".")[0]) < 2]
    first_v2 = min(v2 + new) if (v2 or new) else None
    return bool(ts) and first_v2 is not None and first_v2 - min(ts) < 3_600_000 and not (old and min(old) < first_v2)


def compare_single(db, pid, a, now_ms, span):
    """One participant whose own data contains the switch."""
    if a.split:
        split_ms = parse_local(a.split)
        lo, hi = split_ms - span, min(split_ms + span, now_ms)
    else:
        lo, hi = now_ms - int(a.lookback * 86_400_000), now_ms
    print(f"Downloading {pid}…", file=sys.stderr)
    samples, n = load(db, pid, lo, hi)
    models, versions = load.models, dict(load.versions)

    def merge_versions(more):
        for v, r in more.items():
            if v in versions:
                o = versions[v]
                versions[v] = [min(o[0], r[0]), max(o[1], r[1]), o[2] + r[2]]
            else:
                versions[v] = list(r)
        load.versions = versions

    if not samples:
        raise Skip(f"no data in the last {a.lookback:g} days")
    label = "given time"
    if not a.split:
        # v2 already running when the window starts: the install was earlier, so search further back
        # (3 days at a time, up to MAX_LOOKBACK_DAYS) instead of splitting at the window edge.
        while a.switch in ("install", "any") and v2_from_start(samples) and now_ms - lo < MAX_LOOKBACK_DAYS * 86_400_000:
            step = 3 * 86_400_000
            print(f"Downloading {pid} (searching further back for the install)…", file=sys.stderr)
            extra, n2 = load(db, pid, lo - step, lo)
            merge_versions(load.versions)
            if not extra:
                break
            samples = extra + samples
            n += n2
            lo -= step
        load.versions = versions
        split_ms, label = find_split(samples, a.switch)
        if split_ms is None:
            vers = versions
            hint = ""
            if v2_from_start(samples):
                hint = "\nThe agent was already running in the oldest data searched: this phone has no data from before v2."
            elif any(v.startswith("2") for v in vers) and "v2" not in label:
                hint = ("\nThe phone uploads app 2.x but no v2 agent records: the agent is not running. "
                        "Open the app: the EcoSenseX card shows why (e.g. 'EcoSenseX could not start'), "
                        "and recording must be on (Start).")
            elif vers and not any(v.startswith("2") for v in vers):
                hint = "\nNo upload from app 2.x yet: the phone still runs the old version, or 2.x data is not uploaded yet (Sync now)."
            raise Skip(f"no agent switch ({a.switch}) in the data searched ({label}).\n"
                       f"App versions in the uploads:\n{describe_versions()}{hint}")
    # The switch can sit near the start of the searched window: fetch the rest of the before period.
    if split_ms - span < lo:
        print(f"Downloading {pid} (earlier data for the before period)…", file=sys.stderr)
        extra, n2 = load(db, pid, split_ms - span - 6 * 3_600_000, lo)
        samples = extra + samples
        n += n2
    before = Period("before", split_ms - span, split_ms)
    after = Period("after", split_ms, min(split_ms + span, now_ms))
    fill([before, after], samples)
    if before.first is None or after.first is None:
        raise Skip(f"switch at {when(split_ms)} but no data on one side of it")
    return {"id": pid, "label": label, "batches": n, "phone": top_model(models), "warnings": period_warnings(before, after),
            "before_range": (before.start, before.end), "after_range": (after.start, after.end),
            "before_h": before.hours(), "after_h": after.hours(), "rows": metric_rows(before, after)}


def compare_pair(db, pid_before, pid_after, a, now_ms, span):
    """Same phone, two accounts: before = old pid, after = new pid."""
    six_h = 6 * 3_600_000
    if a.split:
        split_ms = parse_local(a.split)
        b_lo, b_hi, a_lo, a_hi = split_ms - span, split_ms, split_ms, min(split_ms + span, now_ms)
    else:
        last_b, first_a = edge_upload_ms(db, pid_before, True), edge_upload_ms(db, pid_after, False)
        if last_b is None:
            raise Skip(f"no batches for participant {pid_before}")
        if first_a is None:
            raise Skip(f"no batches for participant {pid_after}")
        b_lo, b_hi = last_b - span - six_h, last_b
        a_lo, a_hi = first_a - six_h, min(first_a + span + six_h, now_ms)
    print(f"Downloading {pid_before} (before)…", file=sys.stderr)
    sb, nb = load(db, pid_before, b_lo, b_hi)
    mb = load.models
    print(f"Downloading {pid_after} (after)…", file=sys.stderr)
    sa, na = load(db, pid_after, a_lo, a_hi)
    ma = load.models
    if not a.split:
        tb = [x["t"] for x, _ in sb if x["t"]]
        ta = [x["t"] for x, _ in sa if x["t"]]
        if not tb or not ta:
            raise Skip("not enough data in one of the two participant ids")
        b_end, a_start = max(tb) + 1, min(ta)
        b_lo, b_hi, a_lo, a_hi = b_end - span, b_end, a_start, min(a_start + span, now_ms)
    before, after = Period("before", b_lo, b_hi), Period("after", a_lo, a_hi)
    fill([before], sb)
    fill([after], sa)
    warnings = period_warnings(before, after)
    if a_lo > b_hi:
        warnings.append(f"gap of {(a_lo - b_hi) / 3_600_000:.1f} h between the two accounts")
    pb, pa = top_model(mb), top_model(ma)
    if pb and pa and pb != pa:
        warnings.append(f"different phones ({pb} vs {pa}): not like for like")
    return {"id": f"{pid_before}→{pid_after}", "label": "new account after installing v2", "batches": nb + na,
            "phone": pa or pb, "warnings": warnings,
            "before_range": (b_lo, b_hi), "after_range": (a_lo, a_hi),
            "before_h": before.hours(), "after_h": after.hours(), "rows": metric_rows(before, after)}


def period_warnings(before, after):
    """Things that make a comparison less fair: little data, or the agent not fully on afterwards."""
    w = []
    for p in (before, after):
        if p.hours() < 6:
            w.append(f"only {p.hours():.1f} h of data {p.name}")
    settings = Counter(d.get("setting") for _, d in after.agent if "setting" in d)
    other = {k: v for k, v in settings.items() if k != 5}
    if other:
        share = 100 * sum(other.values()) / sum(settings.values())
        w.append(f"after period partly on test setting {', '.join(str(k) for k in sorted(other))} "
                 f"({share:.0f}% of agent records), not the full agent (5)")
    return w


def print_result(r):
    print(f"\nParticipant {r['id']}: {r['batches']} batches. Switch ({r['label']}): "
          f"before {when(r['before_range'][0])} – {when(r['before_range'][1])}, "
          f"after {when(r['after_range'][0])} – {when(r['after_range'][1])}.")
    if r["phone"]:
        print(f"Phone: {r['phone']}")
    for wmsg in r["warnings"]:
        print(f"WARNING: {wmsg}")
    print(f"Before: {r['before_h']:.1f} h of data · After: {r['after_h']:.1f} h of data\n")
    w = 44
    print(f"{'metric':{w}}  {'before':>10}  {'after':>10}  change")
    section = None
    for row in r["rows"]:
        if row["section"] != section:
            section = row["section"]
            print(f"\n{section}")
        print(f"{row['metric']:{w}}  {fmt(row['before']):>10}  {fmt(row['after']):>10}  {change(row['before'], row['after'])}")


# ------------------------------------------------------------------ all participants

def aggregate(results):
    """Per metric: participants with both values, mean before/after, mean and median per-participant change."""
    by = {}
    for r in results:
        for row in r["rows"]:
            if row["before"] is None or row["after"] is None:
                continue
            by.setdefault((row["section"], row["metric"]), []).append((r["id"], row["before"], row["after"]))
    order = []
    for r in results:
        for row in r["rows"]:
            k = (row["section"], row["metric"])
            if k in by and k not in order:
                order.append(k)
    out = []
    for k in order:
        vals = by[k]
        bs, as_ = [v[1] for v in vals], [v[2] for v in vals]
        diffs = [v[2] - v[1] for v in vals]
        mb, ma = statistics.fmean(bs), statistics.fmean(as_)
        out.append({"section": k[0], "metric": k[1], "n": len(vals), "before": mb, "after": ma,
                    "mean_change": statistics.fmean(diffs), "median_change": statistics.median(diffs),
                    "pct": 100 * (ma - mb) / abs(mb) if abs(mb) > 1e-9 else None,
                    "up": sum(1 for d in diffs if d > 1e-9), "down": sum(1 for d in diffs if d < -1e-9)})
    return out


DATA_NOTE = ("Data usage = size of the batches the app uploaded (JSON), split by the network the phone was on at "
             "upload time. It is an estimate of the app's own upload traffic: Firestore compresses on the wire and "
             "small downloads (settings, help desk) are not included.")


def md_num(v):
    return fmt(v) if v is not None else "–"


def write_markdown(path, results, skipped, agg, a):
    L = []
    L.append("# EcoSenseX: before vs after the agent, all participants\n")
    L.append(f"Generated {dt.datetime.now(LOCAL).strftime('%Y-%m-%d %H:%M')} · each period {a.days:g} day(s) · "
             f"switch kind: {a.switch} · searched the last {a.lookback:g} days\n")
    L.append(f"**{len(results)} participants compared**, {len(skipped)} skipped. Averages give each participant equal "
             "weight. A before/after comparison is confounded (phone use, charging, time of day, the app update): "
             "treat differences as hints, not proof.\n")
    if ACTIVE_SECTIONS is not SECTIONS:
        L.append(f"*{DATA_NOTE}*\n")
    L.append("## Summary (average across participants)\n")
    L.append("| Section | Metric | n | Before | After | Mean change | Median change | Change % | ↑ / ↓ |")
    L.append("|---|---|---:|---:|---:|---:|---:|---:|---|")
    for g in agg:
        pct = f"{g['pct']:+.0f}%" if g["pct"] is not None else "–"
        L.append(f"| {g['section']} | {g['metric'].strip()} | {g['n']} | {md_num(g['before'])} | {md_num(g['after'])} | "
                 f"{g['mean_change']:+,.2f} | {g['median_change']:+,.2f} | {pct} | {g['up']} / {g['down']} |")
    L.append("\n↑ / ↓ = number of participants whose value went up / down.\n")
    L.append("## Participants\n")
    L.append("| Participant | Switch | Phone | Before | After | Hours before / after | Notes |")
    L.append("|---|---|---|---|---|---|---|")
    for r in results:
        L.append(f"| {r['id']} | {r['label']} | {r['phone'] or '–'} | {when(r['before_range'][0])} – {when(r['before_range'][1])} | "
                 f"{when(r['after_range'][0])} – {when(r['after_range'][1])} | {r['before_h']:.1f} / {r['after_h']:.1f} | "
                 f"{'; '.join(r['warnings']) or ''} |")
    if skipped:
        L.append("\n### Skipped\n")
        for pid, why in skipped:
            L.append(f"- **{pid}**: {why.splitlines()[0]}")
    L.append("\n## Details per participant\n")
    for r in results:
        L.append(f"### Participant {r['id']}\n")
        L.append(f"Switch: {r['label']} · phone: {r['phone'] or '–'} · {r['batches']} batches · "
                 f"{r['before_h']:.1f} h before, {r['after_h']:.1f} h after\n")
        for wmsg in r["warnings"]:
            L.append(f"> Warning: {wmsg}\n")
        L.append("| Section | Metric | Before | After | Change |")
        L.append("|---|---|---:|---:|---|")
        for row in r["rows"]:
            L.append(f"| {row['section']} | {row['metric'].strip()} | {md_num(row['before'])} | {md_num(row['after'])} | "
                     f"{change(row['before'], row['after']) or '–'} |")
        L.append("")
    with open(path, "w", encoding="utf-8") as fh:
        fh.write("\n".join(L) + "\n")


def write_pdf(path, results, skipped, agg, a):
    try:
        from reportlab.lib import colors
        from reportlab.lib.pagesizes import A4, landscape
        from reportlab.lib.styles import getSampleStyleSheet
        from reportlab.lib.units import mm
        from reportlab.platypus import SimpleDocTemplate, Paragraph, Spacer, Table, TableStyle, PageBreak
    except ImportError:
        sys.exit("PDF needs reportlab: pip install reportlab   (the Markdown report was still written)")
    st = getSampleStyleSheet()
    small = st["BodyText"].clone("small", fontSize=7.5, leading=9)
    doc = SimpleDocTemplate(path, pagesize=landscape(A4), leftMargin=12 * mm, rightMargin=12 * mm,
                            topMargin=12 * mm, bottomMargin=12 * mm, title="EcoSenseX before vs after")
    # Built-in PDF fonts lack arrows and ≥: swap them for ASCII.
    ascii_ = lambda t: str(t).replace("→", "->").replace("≥", ">=").replace("↑ / ↓", "up / down")
    P = lambda t, s=small: Paragraph(ascii_(t).replace("&", "&amp;").replace("<", "&lt;"), s)

    def table(data, widths, num_from):
        t = Table([[P(c) for c in row] for row in data], colWidths=[w * mm for w in widths], repeatRows=1)
        style = [("BACKGROUND", (0, 0), (-1, 0), colors.HexColor("#E8E8EE")),
                 ("GRID", (0, 0), (-1, -1), 0.25, colors.HexColor("#BBBBBB")),
                 ("VALIGN", (0, 0), (-1, -1), "TOP")]
        style += [("ALIGN", (num_from, 1), (-1, -1), "RIGHT")]
        t.setStyle(TableStyle(style))
        return t

    flow = [Paragraph("EcoSenseX: before vs after the agent, all participants", st["Title"]),
            P(f"Generated {dt.datetime.now(LOCAL).strftime('%Y-%m-%d %H:%M')} · each period {a.days:g} day(s) · switch kind: "
              f"{a.switch} · {len(results)} participants compared, {len(skipped)} skipped. Averages give each participant "
              "equal weight. Before/after is confounded (phone use, charging, time of day, the app update): treat "
              "differences as hints, not proof." + ("" if ACTIVE_SECTIONS is SECTIONS else " " + DATA_NOTE), st["BodyText"]),
            Spacer(1, 4 * mm),
            Paragraph("Summary (average across participants)", st["Heading2"])]
    data = [["Section", "Metric", "n", "Before", "After", "Mean change", "Median change", "Change %", "↑ / ↓"]]
    for g in agg:
        data.append([g["section"], g["metric"].strip(), g["n"], md_num(g["before"]), md_num(g["after"]),
                     f"{g['mean_change']:+,.2f}", f"{g['median_change']:+,.2f}",
                     f"{g['pct']:+.0f}%" if g["pct"] is not None else "–", f"{g['up']} / {g['down']}"])
    flow.append(table(data, [32, 78, 10, 22, 22, 25, 25, 18, 16], 2))
    flow += [Spacer(1, 4 * mm), Paragraph("Participants", st["Heading2"])]
    data = [["Participant", "Switch", "Phone", "Before", "After", "Hours before / after", "Notes"]]
    for r in results:
        data.append([r["id"], r["label"], r["phone"] or "–", f"{when(r['before_range'][0])} – {when(r['before_range'][1])}",
                     f"{when(r['after_range'][0])} – {when(r['after_range'][1])}", f"{r['before_h']:.1f} / {r['after_h']:.1f}",
                     "; ".join(r["warnings"])])
    flow.append(table(data, [22, 40, 32, 45, 45, 25, 60], 99))
    if skipped:
        flow += [Spacer(1, 3 * mm), Paragraph("Skipped", st["Heading3"])]
        flow += [P(f"{pid}: {why.splitlines()[0]}") for pid, why in skipped]
    for r in results:
        flow += [PageBreak(), Paragraph(f"Participant {r['id']}", st["Heading2"]),
                 P(f"Switch: {r['label']} · phone: {r['phone'] or '–'} · {r['batches']} batches · "
                   f"{r['before_h']:.1f} h before, {r['after_h']:.1f} h after", st["BodyText"])]
        flow += [P(f"Warning: {wmsg}", st["BodyText"]) for wmsg in r["warnings"]]
        data = [["Section", "Metric", "Before", "After", "Change"]]
        for row in r["rows"]:
            data.append([row["section"], row["metric"].strip(), md_num(row["before"]), md_num(row["after"]),
                         change(row["before"], row["after"]) or "–"])
        flow.append(table(data, [40, 95, 30, 30, 50], 2))
    doc.build(flow)


def run_all(db, a, now_ms, span):
    pairs = []
    for item in (a.pairs or "").split(","):
        if item.strip():
            b, _, af = item.strip().partition(":")
            if not af:
                sys.exit(f"--pairs entries look like 03:25 (got {item!r})")
            pairs.append((b.strip(), af.strip()))
    in_pairs = {p for pair in pairs for p in pair}
    pids = sorted(d.id for d in db.collection("participants").list_documents())
    if a.only:
        wanted = {x.strip() for x in a.only.split(",")}
        pids = [p for p in pids if p in wanted]
    singles = [p for p in pids if p not in in_pairs]
    print(f"{len(singles)} participants + {len(pairs)} re-enrolled pairs to check.", file=sys.stderr)
    results, skipped = [], []
    for pid in singles:
        try:
            results.append(compare_single(db, pid, a, now_ms, span))
            print(f"  {pid}: compared", file=sys.stderr)
        except Skip as e:
            skipped.append((pid, str(e)))
            print(f"  {pid}: skipped ({str(e).splitlines()[0]})", file=sys.stderr)
    for pb, pa in pairs:
        try:
            results.append(compare_pair(db, pb, pa, a, now_ms, span))
            print(f"  {pb}→{pa}: compared", file=sys.stderr)
        except Skip as e:
            skipped.append((f"{pb}→{pa}", str(e)))
    if not results:
        sys.exit("No participant had data on both sides of a switch.\n" +
                 "\n".join(f"  {p}: {w.splitlines()[0]}" for p, w in skipped))
    agg = aggregate(results)
    w = 44
    print(f"\nAverage over {len(results)} participants (each weighted equally)\n")
    print(f"{'metric':{w}}  {'n':>3}  {'before':>10}  {'after':>10}  mean change")
    section = None
    for g in agg:
        if g["section"] != section:
            section = g["section"]
            print(f"\n{section}")
        print(f"{g['metric']:{w}}  {g['n']:>3}  {fmt(g['before']):>10}  {fmt(g['after']):>10}  {g['mean_change']:+,.2f}"
              + (f" ({g['pct']:+.0f}%)" if g["pct"] is not None else ""))
    report = a.report or "agent_report.md"
    write_markdown(report, results, skipped, agg, a)
    print(f"\nReport: {report}")
    if a.pdf:
        write_pdf(a.pdf, results, skipped, agg, a)
        print(f"PDF: {a.pdf}")
    if a.csv:
        with open(a.csv, "w", newline="", encoding="utf-8") as fh:
            wtr = csv.DictWriter(fh, fieldnames=["participant", "section", "metric", "before", "after"])
            wtr.writeheader()
            for r in results:
                for row in r["rows"]:
                    wtr.writerow({"participant": r["id"], "section": row["section"], "metric": row["metric"].strip(),
                                  "before": row["before"], "after": row["after"]})
        print(f"CSV: {a.csv}")


def main(argv=None):
    ap = argparse.ArgumentParser()
    ap.add_argument("--key", required=True)
    ap.add_argument("--pid", help="one participant; the switch is found in its own data")
    ap.add_argument("--pid-before", help="participant id used BEFORE the switch (same phone, old account)")
    ap.add_argument("--pid-after", help="participant id used AFTER the switch (same phone, new account)")
    ap.add_argument("--all", action="store_true", help="every participant with data on both sides of a switch, averaged")
    ap.add_argument("--pairs", help='with --all: re-enrolled phones, e.g. "03:25,04:26" (old:new participant id)')
    ap.add_argument("--only", help='with --all: limit to these participant ids, e.g. "09,10,25"')
    ap.add_argument("--report", help="with --all: Markdown report path (default agent_report.md)")
    ap.add_argument("--pdf", help="with --all: also write a PDF (needs: pip install reportlab)")
    ap.add_argument("--split", help='local time, e.g. "2026-11-24 08:22"')
    ap.add_argument("--days", type=float, default=1.0)
    ap.add_argument("--lookback", type=float, default=3.0, help="days searched for the switch when --split is not given")
    ap.add_argument("--switch", default="install", choices=["install", "setting", "v1", "any"])
    ap.add_argument("--full", action="store_true", help="all metric groups (heat, lag, coverage, agent) instead of "
                    "battery / CPU / data usage only")
    ap.add_argument("--csv")
    a = ap.parse_args(argv)
    global ACTIVE_SECTIONS
    ACTIVE_SECTIONS = SECTIONS if a.full else FOCUS_SECTIONS

    two = bool(a.pid_before or a.pid_after)
    if two and not (a.pid_before and a.pid_after):
        sys.exit("Give both --pid-before and --pid-after.")
    if not (two or a.pid or a.all):
        sys.exit("Give --pid, --pid-before and --pid-after, or --all.")

    db = connect(a.key)
    now_ms = int(time.time() * 1000)
    span = int(a.days * 86_400_000)
    if a.all:
        run_all(db, a, now_ms, span)
        return
    try:
        r = compare_pair(db, a.pid_before, a.pid_after, a, now_ms, span) if two else compare_single(db, a.pid, a, now_ms, span)
    except Skip as e:
        sys.exit(f"Participant {a.pid or a.pid_before}: {e}\n"
                 f"Pass --split \"YYYY-MM-DD HH:MM\" (e.g. when you installed v2.0 or changed the setting), or a larger "
                 f"--lookback. If the phone got a new participant id, use --pid-before/--pid-after.")
    print_result(r)
    print("\nBefore/after is confounded (phone use, charging, the app update). "
          "Treat differences as hints, not proof.")
    if not a.full:
        print(DATA_NOTE)
    if a.csv:
        with open(a.csv, "w", newline="", encoding="utf-8") as fh:
            wtr = csv.DictWriter(fh, fieldnames=["section", "metric", "before", "after"])
            wtr.writeheader()
            wtr.writerows({**row, "metric": row["metric"].strip()} for row in r["rows"])
        print(f"Saved {len(r['rows'])} rows to {a.csv}")


if __name__ == "__main__":
    main()
