"""
Show a participant's AgentSense agent logs (decisions, 6-hour forecasts, requests) as a timeline.

Setup (once, same as check_device_health.py):
  python3 -m venv ~/.venvs/hdc && source ~/.venvs/hdc/bin/activate && pip install firebase-admin
  Firebase console -> Project settings -> Service accounts -> Generate new private key (keep it private)

Run:
  python tools/check_agent.py --key ~/keys/hdc-service-account.json --pid 01
Options:
  --hours 24          only records from the last N hours (default 24; 0 = everything, slower;
                      needed for batches from app versions before uploadedAt was added)
  --type decision     one event type: decision, action, action_outcome, mode_change, carry_start, carry_end,
                      bin_summary, forecast, forecast_label, battery, thermal, shield_block, contract_report, ...
  --actions-only      hide the frequent rows (decision, battery, perf, learning, shield)
  --last 60           show at most N timeline rows (default 60)
  --csv agent.csv     also save every matching record (flattened) to a CSV file
"""
import argparse, csv, datetime as dt, json, sys
from collections import Counter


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


def fetch(key, pid, hours):
    import firebase_admin
    from firebase_admin import credentials, firestore
    firebase_admin.initialize_app(credentials.Certificate(key))
    db = firestore.client()
    out, batches = [], 0
    for doc in iter_batches(db, pid, hours):
        batches += 1
        for s in doc.to_dict().get("samples", []):
            if s.get("s") == "agent_decision":
                out.append(s)
    return out, batches


def when(ms):
    return dt.datetime.fromtimestamp(ms / 1000).strftime("%m-%d %H:%M")


def pct(p):
    return "-" if p is None else f"{100 * p:.1f}%"


def short(text, n):
    text = str(text or "")
    return text if len(text) <= n else text[: n - 1] + "…"


def row(s):
    """One readable line per record: (time, type, what, detail). Handles v2 events and v1 window records."""
    d, t = s.get("d", {}), s.get("t", 0)
    kind = d.get("type", "?")
    if kind == "decision":
        cands = d.get("candidates", [])
        blocked = ", ".join(f"{c['action']}:{c['blocked']}" for c in cands if c.get("blocked"))
        what = d.get("chosen", "wait") + (f" ({d['target']})" if d.get("target") else "")
        fc = d.get("forecast") or {}
        detail = (f"risk {pct(fc.get('probability'))}{' ALERT' if fc.get('alert') else ''} | " if fc else "") + \
                 f"issues: {','.join(d.get('issues', [])) or '-'}" + (f" | floors at risk: {','.join(d['floors_at_risk'])}" if d.get("floors_at_risk") else "") + \
                 (f" | blocked: {blocked}" if blocked else "") + f" | {short(d.get('reason'), 60)}"
        return when(t), "decision", what, detail
    if kind == "action":
        return when(t), "action", f"{d.get('action')}" + (f" ({d['target']})" if d.get("target") else "") + \
               ("" if d.get("executed", True) else " [not shown]"), f"rules {','.join(d.get('rule_ids', []))} | consent {d.get('consent_key')}" + \
               (" | user-facing" if d.get("user_facing") else "")
    if kind == "action_outcome":
        return when(t), "outcome", f"{d.get('action')} → {'ok' if d.get('resumed') else 'fail'}", \
               f"{d.get('minutes_to_resume')} min" if d.get("resumed") else ""
    if kind == "mode_change":
        return when(t), "mode", f"{d.get('from')} → {d.get('to')}", f"trigger {d.get('trigger')} | previous {d.get('prev_minutes')} min"
    if kind in ("carry_start", "carry_end"):
        extra = f"ended by {d.get('ended_by')} | real {d.get('real_samples')} changed {d.get('changed_samples')}" if kind == "carry_end" \
            else f"mode {d.get('mode')} | confirmed by {d.get('confirmed_by')}"
        return when(t), kind.replace("_", " "), d.get("stream", ""), extra
    if kind == "bin_summary":
        mm = d.get("mode_minutes") or {}
        return when(t), "bin", f"{str(d.get('bin_start', ''))[5:16]} real {d.get('count_real')} carried {d.get('count_carried')}", \
               f"streams {d.get('active_streams')}/{d.get('n_streams')} | " + " ".join(f"{k} {v}m" for k, v in mm.items())
    if kind == "forecast" and "probability" in d:
        return when(t), "forecast", f"next 6h from {str(d.get('bin_start', ''))[11:16]}: {pct(d['probability'])}" + \
               (" ALERT" if d.get("alert") else "") + (" (silent control)" if d.get("held_out") else ""), short(" ".join(d.get("reasons", [])), 80)
    if kind == "forecast_label":
        return when(t), "label", f"block {str(d.get('bin_start', ''))[5:16]}: {'GAP' if d.get('gap') else 'data'}", \
               f"forecast {pct(d.get('probability'))}{' alert' if d.get('alert') else ''} | acted {d.get('agent_acted')}"
    if kind == "battery":
        return when(t), "battery", f"{d.get('level')}%{' charging' if d.get('charging') else ''}", \
               f"{d.get('temp_c')} °C | {d.get('charge_counter_uah')} µAh | mode {d.get('mode')}{' | low battery' if d.get('low_battery') else ''}"
    if kind == "thermal":
        return when(t), "thermal", f"{d.get('event')} {d.get('detail', '')}", f"{d.get('status')} {d.get('temp_c')} °C wait {d.get('wait_min')} min"
    if kind == "shield_block":
        return when(t), "shield", f"{d.get('action')} blocked: {d.get('reason')}", short(d.get("detail"), 80)
    if kind == "holdback":
        return when(t), "holdback", d.get("action", ""), ""
    if kind == "low_battery":
        return when(t), "low batt", "on" if d.get("on") else "off", ",".join(d.get("reasons", []))
    if kind in ("learned_param", "night_window"):
        return when(t), "learned", d.get("rule_id", "night window"), short(json.dumps(d.get("new", d.get("window"))), 90)
    if kind in ("contract_check", "contract_report"):
        return when(t), kind.replace("contract_", "contract "), "", short(json.dumps({k: v for k, v in d.items() if k in
               ("floors_met", "budgets_used", "battery_pct_per_day", "violations", "invalid_field", "mode_share")}), 110)
    if kind in ("mark", "setting", "health", "rule_pack", "contract_loaded", "perf", "perf_loop", "posterior_update", "cost_update"):
        return when(t), kind, "", short(json.dumps({k: v for k, v in d.items() if k not in COMMON}), 100)
    if kind == "window":   # v1 agent
        return when(t), "window(v1)", d.get("decision", "-"), short(d.get("reason"), 70)
    return when(t), kind, "", short(json.dumps({k: v for k, v in d.items() if k not in COMMON}), 100)


COMMON = {"type", "ts", "device_model", "device_tier", "app_version", "model_version", "contract_version", "setting",
          "rule_pack_version", "agent", "agentSchemaVersion", "loggedUtc"}

NOISY = {"decision", "battery", "perf", "posterior_update", "cost_update", "shield_block"}


def flatten(d, prefix=""):
    out = {}
    for k, v in d.items():
        key = f"{prefix}{k}"
        if isinstance(v, dict):
            out.update(flatten(v, key + "."))
        elif isinstance(v, list):
            out[key] = json.dumps(v, ensure_ascii=False)
        else:
            out[key] = v
    return out


def summarize(records):
    ds = [r["d"] for r in records]
    types = Counter(d.get("type", "?") for d in ds)
    chosen = Counter(d.get("chosen", "wait") for d in ds if d.get("type") == "decision")
    acts = Counter(d.get("action") for d in ds if d.get("type") == "action" and d.get("executed", True))
    outs = [d for d in ds if d.get("type") == "action_outcome"]
    ok = sum(1 for o in outs if o.get("resumed"))
    modes = Counter()
    for d in ds:
        if d.get("type") == "mode_change":
            modes[d.get("from")] += d.get("prev_minutes", 0) or 0
    shield = Counter(d.get("reason") for d in ds if d.get("type") == "shield_block")
    ends = [d for d in ds if d.get("type") == "carry_end"]
    real = sum(d.get("real_samples", 0) for d in ends); changed = sum(d.get("changed_samples", 0) for d in ends)
    fcs = [d for d in ds if d.get("type") == "forecast" and "probability" in d]
    labels = [d for d in ds if d.get("type") == "forecast_label"]
    gaps = sum(1 for d in labels if d.get("gap")); caught = sum(1 for d in labels if d.get("gap") and d.get("alert"))
    settings = sorted({d.get("setting") for d in ds if d.get("setting") is not None})
    lines = [
        "Records: " + ", ".join(f"{k} {v}" for k, v in types.most_common()),
        f"Settings seen: {settings}" if settings else "Settings seen: - (v1 agent records)",
        "Decisions: " + (", ".join(f"{k} {v}" for k, v in chosen.most_common()) or "none"),
        "Actions executed: " + (", ".join(f"{k} {v}" for k, v in acts.most_common()) or "none") +
        (f" | verified {len(outs)}, ok {ok}" if outs else ""),
        "Time per mode (closed periods): " + (", ".join(f"{k} {v} min" for k, v in modes.most_common()) or "-"),
        f"Carry-forward: {len(ends)} periods, real {real}, changed {changed}" + (f" (wrong-skip {100 * changed / real:.1f}%)" if real else ""),
        "Shield blocks: " + (", ".join(f"{k} {v}" for k, v in shield.most_common()) or "none"),
        f"6-h forecasts: {len(fcs)} ({sum(1 for f in fcs if f.get('alert'))} alerts); labelled {len(labels)}: {gaps} gaps, {caught} alerted",
    ]
    return "\n".join(lines)


def main(argv=None):
    ap = argparse.ArgumentParser()
    ap.add_argument("--key", required=True)
    ap.add_argument("--pid", required=True)
    ap.add_argument("--hours", type=float, default=24)
    ap.add_argument("--type", default="all", help="an event type (decision, action, mode_change, carry_end, bin_summary, forecast, battery, ...)")
    ap.add_argument("--actions-only", action="store_true", help="hide decision, battery, perf, learning and shield rows")
    ap.add_argument("--last", type=int, default=60)
    ap.add_argument("--csv")
    a = ap.parse_args(argv)

    records, batches = fetch(a.key, a.pid, a.hours)
    if a.hours > 0:
        cutoff = (dt.datetime.now(dt.timezone.utc) - dt.timedelta(hours=a.hours)).timestamp() * 1000
        records = [r for r in records if r.get("t", 0) >= cutoff]
    if a.type != "all":
        records = [r for r in records if r["d"].get("type") == a.type]
    records.sort(key=lambda r: r.get("t", 0))

    print(f"{batches} batches read; {len(records)} agent records"
          + (f" in the last {a.hours:g} h" if a.hours > 0 else "") + ".\n")
    if not records:
        return
    print(summarize(records) + "\n")

    shown = records
    if a.actions_only:
        shown = [r for r in records if r["d"].get("type") not in NOISY and
                 (r["d"].get("type") != "window" or r["d"].get("chosen", "wait") != "wait")]
    shown = shown[-a.last:]
    print(f"{'time':11}  {'type':8}  {'decision / forecast':42}  detail")
    for r in shown:
        t, kind, what, detail = row(r)
        print(f"{t:11}  {kind:8}  {short(what, 42):42}  {detail}")

    if a.csv:
        flat = [dict(time=when(r.get('t', 0)), **flatten(r["d"])) for r in records]
        cols = sorted({k for f in flat for k in f}, key=lambda k: (k != "time", k != "type", k))
        with open(a.csv, "w", newline="", encoding="utf-8") as fh:
            w = csv.DictWriter(fh, fieldnames=cols)
            w.writeheader()
            w.writerows(flat)
        print(f"\nSaved {len(flat)} records to {a.csv}")


if __name__ == "__main__":
    main()
