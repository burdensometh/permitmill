"""Small end-to-end queue growth benchmark, with independent grant-order checks."""
import argparse
import json
import pathlib
import statistics
import sys
import time

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[1] / "scripts"))
from fixture_runtime import Fixture, write_json


def timed(operation):
    start = time.perf_counter_ns()
    result = operation()
    return result, (time.perf_counter_ns() - start) / 1_000_000


def rounded(value):
    return round(value, 3)


def sample(jar, folder, size):
    with Fixture(jar, folder) as fixture:
        with fixture.open("load", clock=200) as service:
            service.capacity("cpu", 0)
            service.capacity("io", 0)
            timings = []
            expected = []
            for index in range(size):
                role = "alpha" if index % 2 == 0 else "beta"
                priority = index % 5
                possible = index % 13 == 0
                vector = "cpu=1" if possible else "cpu=1,io=1"
                ticket, duration = timed(lambda: service.submit(role, f"q{index}", vector, 1000, priority))
                assert ticket["stage"] == "WAITING"
                timings.append(duration)
                if possible:
                    expected.append((priority, ticket["id"], role))
            expected.sort(key=lambda item: (-item[0], item[1]))
            slots = min(6, len(expected))
            resized, resize_time = timed(lambda: service.capacity("cpu", slots))
            assert [offer["request"] for offer in resized["offers"]] == [entry[1] for entry in expected[:slots]]
            for _, ident, role in expected[:slots]:
                service.claim(role, ident)
            snapshot = service.audit()
            assert snapshot["inventory"]["cpu"]["occupied"] == slots
            assert snapshot["inventory"]["io"]["occupied"] == 0
        verify, inspect_time = timed(lambda: fixture.verify("inspect"))
        assert verify["leases"] == snapshot["leases"] and verify["waiting"] == snapshot["waiting"]
    ordered = sorted(timings)
    return {"waiting_tickets": size, "offered": slots, "submit_median_ms": rounded(statistics.median(ordered)),
            "submit_p95_ms": rounded(ordered[(95 * len(ordered) + 99) // 100 - 1]),
            "resize_and_audit_ms": rounded(resize_time), "offline_replay_with_jvm_ms": rounded(inspect_time),
            "journal_bytes": (folder / "journal.pmj").stat().st_size,
            "journal_frames": verify["journal"]["sequence"]}


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--jar", required=True)
    parser.add_argument("--output", type=pathlib.Path, required=True)
    args = parser.parse_args()
    output = args.output.resolve()
    output.mkdir(parents=True, exist_ok=False)
    results = [sample(args.jar, output / f"queue-{size}", size) for size in (32, 128, 384)]
    write_json(output / "results.json", results)
    print(json.dumps(results, indent=2))


if __name__ == "__main__":
    main()
