"""
Download ALL collected data for one or more participants to your computer.

Setup (once, same as the other tools):
  python3 -m venv ~/.venvs/hdc && source ~/.venvs/hdc/bin/activate && pip install firebase-admin

Run:
  python tools/export_data.py --key ~/keys/hdc-service-account.json --pids 10,19,22,24,25,13,26 --csv

Output (default folder data_export/):
  data_export/P10/location.jsonl.gz        one record per line, every field as uploaded (+ batch info)
  data_export/P10/location.csv             with --csv: one row per record, the values ("d") as columns
  data_export/manifest.json                per participant: batches, records per stream, first/last time

Options:
  --pids all                  every participant in Firestore
  --streams location,battery_state       only these streams (names as in Firestore; default all)
  --exclude gyroscope_raw,accelerometer_raw   skip big streams
  --since 2026-11-20 --until 2026-11-27  only records in this local-date range (still reads every batch)
  --out data_export           output folder
  --csv                       also write CSV files (after the download)

Re-running continues where the last run stopped (data_export/.progress.json); use --fresh to start over.
Raw accelerometer/gyroscope at 1 Hz are large (tens of MB per participant-day, gzipped).
The data is personal research data: keep the folder private and out of git.
"""
import argparse, csv, datetime as dt, glob, gzip, json, os, sys, time
from collections import Counter

PAGE = 100
LOCAL = dt.datetime.now().astimezone().tzinfo


def connect(key):
    import firebase_admin
    from firebase_admin import credentials, firestore
    firebase_admin.initialize_app(credentials.Certificate(key))
    return firestore.client()


def iter_all_batches(db, pid, after_id=None):
    """Every batch of the participant, ordered by document id (also finds old batches without uploadedAt)."""
    from google.api_core import exceptions as gexc
    from google.cloud.firestore_v1.field_path import FieldPath
    col = db.collection("participants").document(pid).collection("batches")
    query = col.order_by(FieldPath.document_id())
    last = after_id or None   # resume: document id of the last exported batch
    while True:
        page = query.limit(PAGE)
        if last is not None:
            page = page.start_after(last) if not isinstance(last, str) else page.start_after({FieldPath.document_id(): last})
        for attempt in range(5):
            try:
                docs = list(page.stream())
                break
            except (gexc.ServiceUnavailable, gexc.DeadlineExceeded, gexc.InternalServerError):
                if attempt == 4:
                    raise
                time.sleep(2 * (attempt + 1))
        yield from docs
        if len(docs) < PAGE:
            return
        last = docs[-1]


def to_json(v):
    """Firestore values → JSON (timestamps as ISO text)."""
    if hasattr(v, "isoformat"):
        return v.isoformat()
    if isinstance(v, dict):
        return {k: to_json(x) for k, x in v.items()}
    if isinstance(v, list):
        return [to_json(x) for x in v]
    return v


def day_ms(text, end=False):
    d = dt.datetime.strptime(text, "%Y-%m-%d").replace(tzinfo=LOCAL)
    return int(((d + dt.timedelta(days=1)) if end else d).timestamp() * 1000)


def export_pid(db, pid, a, progress, manifest):
    folder = os.path.join(a.out, f"P{pid}")
    os.makedirs(folder, exist_ok=True)
    keep = set(a.streams.split(",")) if a.streams else None
    skip = set(a.exclude.split(",")) if a.exclude else set()
    lo = day_ms(a.since) if a.since else None
    hi = day_ms(a.until, end=True) if a.until else None
    files = {}
    info = manifest.setdefault(pid, {"batches": 0, "records": {}, "first": None, "last": None, "phones": {}, "app_versions": {}})
    counts = Counter(info["records"])
    after = progress.get(pid)
    n = 0
    try:
        for doc in iter_all_batches(db, pid, after):
            b = doc.to_dict()
            dev = b.get("device") or {}
            up = b.get("uploadedAt")
            base = {"pid": pid, "batchId": doc.id, "sessionId": b.get("sessionId"),
                    "uploadedAt": up.isoformat() if up is not None else None,
                    "appVersion": dev.get("appVersionName"), "phone": f"{dev.get('manufacturer', '')} {dev.get('model', '')}".strip() or None}
            if base["phone"]:
                info["phones"][base["phone"]] = info["phones"].get(base["phone"], 0) + 1
            if base["appVersion"]:
                info["app_versions"][base["appVersion"]] = info["app_versions"].get(base["appVersion"], 0) + 1
            for x in b.get("samples", []):
                s, t = x.get("s"), x.get("t")
                if (keep and s not in keep) or s in skip:
                    continue
                if t is not None and ((lo and t < lo) or (hi and t >= hi)):
                    continue
                f = files.get(s)
                if f is None:
                    f = files[s] = gzip.open(os.path.join(folder, f"{s}.jsonl.gz"), "at", encoding="utf-8")
                f.write(json.dumps({**base, **to_json(x)}, ensure_ascii=False) + "\n")
                counts[s] += 1
                if t:
                    info["first"] = t if info["first"] is None else min(info["first"], t)
                    info["last"] = t if info["last"] is None else max(info["last"], t)
            n += 1
            info["batches"] += 1
            progress[pid] = doc.id
            if n % 200 == 0:
                print(f"  P{pid}: {n} batches, {sum(counts.values()):,} records…", file=sys.stderr)
                save_json(os.path.join(a.out, ".progress.json"), progress)
    finally:
        for f in files.values():
            f.close()
        info["records"] = dict(counts)
        # Progress and manifest always match what is on disk, even after a timeout or Ctrl+C.
        save_json(os.path.join(a.out, ".progress.json"), progress)
        save_json(os.path.join(a.out, "manifest.json"), manifest)
    return n, sum(counts.values())


def save_json(path, obj):
    tmp = path + ".tmp"
    with open(tmp, "w", encoding="utf-8") as fh:
        json.dump(obj, fh, indent=2, ensure_ascii=False)
    os.replace(tmp, path)


def flat(v):
    return json.dumps(v, ensure_ascii=False) if isinstance(v, (dict, list)) else v


def to_csv(path_gz):
    """jsonl.gz → csv: one row per record (duplicates by observationId dropped), values of "d" as columns."""
    cols, seen = [], set()
    head = ["pid", "s", "t", "time_local", "savedTimeUtcMillis", "uploadedAt", "appVersion", "phone", "observationId"]
    with gzip.open(path_gz, "rt", encoding="utf-8") as fh:
        for line in fh:
            d = json.loads(line).get("d") or {}
            for k in d:
                if k not in seen:
                    seen.add(k)
                    cols.append(k)
    out = path_gz[:-len(".jsonl.gz")] + ".csv"
    ids, rows = set(), 0
    with gzip.open(path_gz, "rt", encoding="utf-8") as fh, open(out, "w", newline="", encoding="utf-8") as oh:
        w = csv.writer(oh)
        w.writerow(head + cols)
        for line in fh:
            r = json.loads(line)
            oid = r.get("observationId")
            if oid:
                if oid in ids:
                    continue
                ids.add(oid)
            t = r.get("t")
            tl = dt.datetime.fromtimestamp(t / 1000, LOCAL).isoformat(timespec="seconds") if t else None
            d = r.get("d") or {}
            w.writerow([r.get("pid"), r.get("s"), t, tl, r.get("savedTimeUtcMillis"), r.get("uploadedAt"),
                        r.get("appVersion"), r.get("phone"), oid] + [flat(d.get(k)) for k in cols])
            rows += 1
    return out, rows


def main(argv=None):
    ap = argparse.ArgumentParser()
    ap.add_argument("--key", required=True)
    ap.add_argument("--pids", required=True, help='e.g. "10,19,22" or "all"')
    ap.add_argument("--out", default="data_export")
    ap.add_argument("--streams")
    ap.add_argument("--exclude")
    ap.add_argument("--since")
    ap.add_argument("--until")
    ap.add_argument("--csv", action="store_true")
    ap.add_argument("--fresh", action="store_true", help="ignore earlier progress and start over")
    a = ap.parse_args(argv)

    db = connect(a.key)
    os.makedirs(a.out, exist_ok=True)
    pids = sorted(d.id for d in db.collection("participants").list_documents()) if a.pids.strip() == "all" \
        else [p.strip() for p in a.pids.split(",") if p.strip()]
    prog_path, man_path = os.path.join(a.out, ".progress.json"), os.path.join(a.out, "manifest.json")
    if a.fresh:
        for p in pids:
            for f in glob.glob(os.path.join(a.out, f"P{p}", "*")):
                os.remove(f)
    progress = {} if a.fresh or not os.path.exists(prog_path) else json.load(open(prog_path, encoding="utf-8"))
    manifest = {} if a.fresh or not os.path.exists(man_path) else json.load(open(man_path, encoding="utf-8"))
    if a.fresh:
        for p in pids:
            progress.pop(p, None)
            manifest.pop(p, None)

    for pid in pids:
        print(f"Participant {pid}{' (continuing)' if progress.get(pid) else ''}…", file=sys.stderr)
        n, r = export_pid(db, pid, a, progress, manifest)
        save_json(man_path, manifest)
        print(f"  P{pid}: {n} new batches, {r:,} records in total", file=sys.stderr)

    when = lambda ms: dt.datetime.fromtimestamp(ms / 1000, LOCAL).strftime("%Y-%m-%d %H:%M") if ms else "-"
    print(f"\nSaved to {os.path.abspath(a.out)}")
    for pid in pids:
        m = manifest.get(pid, {})
        top = sorted(m.get("records", {}).items(), key=lambda kv: -kv[1])
        print(f"  P{pid}: {when(m.get('first'))} – {when(m.get('last'))} · {sum(v for _, v in top):,} records · "
              + ", ".join(f"{k} {v:,}" for k, v in top[:6]) + (" …" if len(top) > 6 else ""))

    if a.csv:
        print("\nWriting CSV files…", file=sys.stderr)
        for pid in pids:
            for gz in sorted(glob.glob(os.path.join(a.out, f"P{pid}", "*.jsonl.gz"))):
                out, rows = to_csv(gz)
                print(f"  {os.path.relpath(out, a.out)}: {rows:,} rows", file=sys.stderr)


if __name__ == "__main__":
    main()
