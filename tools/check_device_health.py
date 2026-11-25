"""
Show the latest device_health samples (overheating, CPU, storage) for one participant.

Setup (once):
  pip install firebase-admin
  Firebase console -> Project settings -> Service accounts -> Generate new private key
  Save the JSON somewhere private (never commit it).

Run:
  python tools/check_device_health.py --key path/to/service-account.json --pid 0001 [--last 20] [--hours 6]
"""
import argparse, datetime as dt
import firebase_admin
from firebase_admin import credentials, firestore

ap = argparse.ArgumentParser()
ap.add_argument("--key", required=True)
ap.add_argument("--pid", required=True)
ap.add_argument("--last", type=int, default=20, help="number of samples to show")
ap.add_argument("--hours", type=float, default=6, help="only batches whose samples are this recent")
a = ap.parse_args()

PAGE = 100  # batches per request; small pages avoid Firestore query timeouts on large documents


def iter_batches(db, pid, hours):
    """Yields the participant's batch documents page by page.
    With hours > 0, only batches uploaded in that period (uses the uploadedAt field, app 1.5+).
    With hours = 0, every batch, paged by document id."""
    import time
    from google.api_core import exceptions as gexc
    from google.cloud.firestore_v1.field_path import FieldPath
    try:
        from google.cloud.firestore_v1 import FieldFilter
    except ImportError:
        from google.cloud.firestore_v1.base_query import FieldFilter
    col = db.collection("participants").document(pid).collection("batches")
    if hours > 0:
        # +1 h margin: a record can be uploaded up to ~10 min (or longer offline) after it was saved.
        since = dt.datetime.now(dt.timezone.utc) - dt.timedelta(hours=hours + 1)
        query = col.where(filter=FieldFilter("uploadedAt", ">=", since)).order_by("uploadedAt")
    else:
        query = col.order_by(FieldPath.document_id())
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


firebase_admin.initialize_app(credentials.Certificate(a.key))
db = firestore.client()
cutoff = 0 if a.hours <= 0 else (dt.datetime.now(dt.timezone.utc) - dt.timedelta(hours=a.hours)).timestamp() * 1000

rows, batches, streams = [], 0, {}
for doc in iter_batches(db, a.pid, a.hours):
    batches += 1
    for s in doc.to_dict().get("samples", []):
        name = s.get("s"); streams[name] = streams.get(name, 0) + 1
        if name == "device_health" and s.get("t", 0) >= cutoff:
            rows.append(s)

rows.sort(key=lambda s: s["t"])
print(f"{batches} batches read. Samples per stream: {dict(sorted(streams.items()))}\n")
if not rows:
    print(f"No device_health samples in the last {a.hours} h."); raise SystemExit
mib = lambda b: f"{b/1048576:.1f}" if isinstance(b, (int, float)) else "-"
fmt = lambda v, f: (f % v) if isinstance(v, (int, float)) else "-"
print(f"{'time (local)':19}  {'thermal':9} {'hot?':5} {'batt°C':6} {'headroom':8} {'CPU %':6} {'app MiB':7} {'unsent MiB':10} {'free GiB':8}")
for s in rows[-a.last:]:
    d = s.get("d", {})
    t = dt.datetime.fromtimestamp(s["t"] / 1000).strftime("%Y-%m-%d %H:%M:%S")
    print(f"{t:19}  {d.get('thermalStatusLabel','-'):9} {str(d.get('overheating','-')):5} "
          f"{fmt(d.get('batteryTemperatureCelsius'),'%.1f'):6} {fmt(d.get('thermalHeadroom'),'%.2f'):8} "
          f"{fmt(d.get('appCpuPercentOfDevice'),'%.2f'):6} {mib(d.get('appTotalBytes')):7} "
          f"{mib(d.get('unsentCollectionBytes')):10} {fmt((d.get('deviceFreeBytes') or 0)/2**30,'%.1f'):8}")
