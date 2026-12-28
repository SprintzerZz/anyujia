"""Reconcile boxbench single-terminal private sends and WebSocket deliveries."""

import argparse
import json
from collections import Counter, defaultdict
from pathlib import Path


def message_key(event):
    key = tuple(event[field] for field in ("messageId", "sender", "recipient", "terminal"))
    if any(not str(value).isdigit() or int(value) <= 0 for value in key[:3]):
        raise ValueError(f"invalid delivery identity: {key}")
    return key


def reconcile(trace, summary):
    accepted, received = Counter(), Counter()
    local_ids = set()
    previous_sequence = defaultdict(int)
    out_of_order = 0
    for line in trace:
        event = json.loads(line)
        kind = event["event"]
        key = message_key(event)
        if kind == "accepted":
            accepted[key] += 1
            local_id = event["localId"]
            if not local_id:
                raise ValueError("accepted event is missing localId")
            local_ids.add((key[1], local_id))
        elif kind == "received":
            received[key] += 1
            if received[key] == 1:
                sequence = int(event["sequence"] or 0)
                direction = key[1:]
                if 0 < sequence < previous_sequence[direction]:
                    out_of_order += 1
                previous_sequence[direction] = max(sequence, previous_sequence[direction])
        else:
            raise ValueError(f"unrecognized event: {kind}")

    sent_count = accepted.total()
    received_count = received.total()
    matching = accepted.keys() & received.keys()
    return {
        "accepted": sent_count,
        "received": received_count,
        "matched_unique": len(matching),
        "distinct_sender_local_ids": len(local_ids),
        "duplicate_acceptances": sent_count - len(accepted),
        "missing": len(accepted.keys() - received.keys()),
        "unexpected_unique_receipts": len(received.keys() - accepted.keys()),
        "duplicate_receipts": received_count - len(received),
        "out_of_order_unique_receipts": out_of_order,
        "summary_matches_trace": (
            sent_count == summary["send_ok"] and received_count == summary["recv_private"]
        ),
    }


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("trace", type=Path)
    parser.add_argument("summary", type=Path)
    args = parser.parse_args()
    with args.summary.open(encoding="utf-8") as summary_file:
        summary = json.loads(summary_file.readline())
    with args.trace.open(encoding="utf-8") as trace_file:
        result = reconcile(trace_file, summary)
    print(json.dumps(result, indent=2))
    discrepancies = (
        "missing", "unexpected_unique_receipts", "duplicate_receipts", "duplicate_acceptances"
    )
    return int(
        not result["accepted"]
        or not result["summary_matches_trace"]
        or result["distinct_sender_local_ids"] != result["accepted"]
        or any(result[field] for field in discrepancies)
    )


if __name__ == "__main__":
    raise SystemExit(main())
