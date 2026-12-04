#!/usr/bin/env python3
"""Read the gateway's private diagnostic spool from a server-side export."""
import argparse
import datetime as dt
import json
import sys
from pathlib import Path


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("directory", type=Path, help="directory with the gateway diagnostic batches")
    parser.add_argument("--since", type=dt.date.fromisoformat, required=True, help="server receipt date (YYYY-MM-DD, UTC)")
    group = parser.add_mutually_exclusive_group(required=True)
    for name in ("driver", "device", "assignment", "request", "photo", "event"):
        group.add_argument("--" + name, help=name + " GUID")
    args = parser.parse_args()
    key, value = next((name + "_id", getattr(args, name)) for name in
                      ("driver", "device", "assignment", "request", "photo", "event") if getattr(args, name))
    def records():
        for folder in sorted(args.directory.iterdir()):
            try:
                day = dt.date.fromisoformat(folder.name)
            except ValueError:
                continue
            if not folder.is_dir() or day < args.since:
                continue
            for path in folder.glob("*.json"):
                try:
                    batch = json.loads(path.read_text(encoding="utf-8"))
                    for item in batch["entries"]:
                        yield {**item, "device_id": batch["device_id"], "received_at": batch["received_at"]}
                except (OSError, KeyError, TypeError, ValueError) as error:
                    print(f"{path.name}: {error.__class__.__name__}", file=sys.stderr)

    def identifiers(item):
        return {**item.get("fields", {}), "driver_id": item.get("driver_id"), "device_id": item["device_id"]}

    matched = [item for item in records() if (identifiers(item).get(key) or "").lower() == value.lower()]
    related = set()
    for item in matched:
        for field in ("photo_id", "event_id", "request_id"):
            if item.get("fields", {}).get(field):
                related.add((item["device_id"], field, item["fields"][field]))
    selected = {(item["device_id"], item["id"]): item for item in matched}
    if related and key not in {"driver_id", "device_id"}:
        for item in records():
            if any((item["device_id"], field, val) in related for field, val in item.get("fields", {}).items()):
                selected.setdefault((item["device_id"], item["id"]), item)
    for item in sorted(selected.values(), key=lambda record: (
        dt.datetime.fromisoformat(record["time"].replace("Z", "+00:00")), record["run_id"], record["uptime_ms"]
    )):
        print(json.dumps(item, ensure_ascii=False))


if __name__ == "__main__":
    main()
