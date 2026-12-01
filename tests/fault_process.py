"""Deliberate halts against only the per-case loopback authority and journal."""
import argparse
import http.client
import pathlib
import shutil
import sys
import urllib.error

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[1] / "scripts"))
from fixture_runtime import Fixture, digest, write_json


def closed(operation, process, expected):
    try:
        operation()
    except (http.client.RemoteDisconnected, ConnectionError, urllib.error.URLError):
        pass
    else:
        raise AssertionError("fixture expected response loss")
    assert process.wait(timeout=10) == expected


def setup(service):
    service.capacity("cpu", 1)
    a = service.submit("alpha", "a", "cpu=1", 1000)
    b = service.submit("beta", "b", "cpu=1", 1000)
    assert a["stage"] == "OFFERED" and b["stage"] == "WAITING"
    return a["id"], b["id"]


def partial(jar, root):
    with Fixture(jar, root) as fixture:
        with fixture.open("failed", fault="RELEASE:MID_FRAME") as service:
            a, b = setup(service)
            term = service.claim("alpha", a)["term"]
            closed(lambda: service.release("alpha", term, "finish"), service.process, 81)
        raw = root / "torn-original.pmj"
        shutil.copyfile(fixture.journal, raw)
        before = digest(raw)
        inspected = fixture.verify("inspect-incomplete")
        assert inspected["journal"]["discardedTailBytes"] > 8
        assert inspected["leases"][0]["outcome"] == "ACTIVE"
        assert digest(fixture.journal) == before
        with fixture.open("reopen") as service:
            assert service.audit()["journal"]["discardedTailBytes"] == inspected["journal"]["discardedTailBytes"]
            assert service.view("beta", b)["stage"] == "WAITING"
            assert service.view("alpha", a)["lease"]["outcome"] == "ACTIVE"
            receipt = service.release("alpha", term, "finish")
            sequence = service.audit()["journal"]["sequence"]
            assert service.release("alpha", term, "finish") == receipt
            assert service.view("beta", b)["stage"] == "OFFERED"
            assert service.audit()["journal"]["sequence"] == sequence
        final = fixture.verify("inspect-final")
    return {"scenario": "torn RELEASE", "exit": 81, "raw_sha256": before,
            "discarded_tail": inspected["journal"]["discardedTailBytes"], "final_sequence": final["journal"]["sequence"]}


def claim(jar, root):
    with Fixture(jar, root) as fixture:
        with fixture.open("failed", fault="CLAIM:AFTER_FORCE") as service:
            a, b = setup(service)
            closed(lambda: service.claim("alpha", a), service.process, 82)
        before = digest(fixture.journal)
        saved = fixture.verify("inspect-forced")
        assert saved["leases"][0]["term"] == 1 and saved["journal"]["discardedTailBytes"] == 0
        with fixture.open("reopen") as service:
            assert service.claim("alpha", a) == saved["leases"][0]
            assert service.view("beta", b)["stage"] == "WAITING"
            assert service.audit()["journal"]["sequence"] == saved["journal"]["sequence"]
        assert digest(fixture.journal) == before
    return {"scenario": "forced CLAIM without reply", "exit": 82, "raw_sha256": before,
            "term": saved["leases"][0]["term"], "sequence": saved["journal"]["sequence"]}


def worker(jar, root, boundary, expected, outcome):
    with Fixture(jar, root) as fixture:
        with fixture.open("failed", delay=300, fault=f"FINISH_WORK:{boundary}") as service:
            a, b = setup(service)
            term = service.claim("alpha", a)["term"]
            attempt = service.launch("alpha", term, "fault fixture")
            assert service.process.wait(timeout=10) == expected
        persisted = fixture.verify("inspect-post-halt")
        if expected == 80:
            assert persisted["attempts"][0]["outcome"] == "RUNNING"
        else:
            assert persisted["attempts"][0]["outcome"] == "SUCCEEDED"
        with fixture.open("reopen") as service:
            restarted = service.action("alpha", attempt["id"])
            assert restarted["outcome"] == outcome
            assert service.launch("alpha", term, "fault fixture") == restarted
            if outcome == "INTERRUPTED":
                assert service.view("beta", b)["stage"] == "WAITING"
                assert service.audit()["inventory"]["cpu"]["occupied"] == 1
                service.release("alpha", term, "end-interrupted")
            else:
                assert restarted["proof"] and service.view("alpha", a)["lease"]["outcome"] == "WORK_SUCCEEDED"
            assert service.view("beta", b)["stage"] == "OFFERED"
            assert len(service.audit()["attempts"]) == 1
        final = fixture.verify("inspect-final")
    return {"scenario": f"worker {boundary}", "exit": expected, "attempt": outcome,
            "final_sequence": final["journal"]["sequence"], "next_ticket": b}


def increment(jar, root):
    with Fixture(jar, root) as fixture:
        with fixture.open("failed", fault="INCREMENT:AFTER_FORCE") as service:
            service.capacity("cpu", 0)
            closed(lambda: service.increment("burst", "cpu", 2, 50), service.process, 82)
        before = digest(fixture.journal)
        saved = fixture.verify("inspect-forced")
        assert saved["increments"][0]["status"] == "ACTIVE" and saved["stock"]["cpu"]["capacity"] == 2
        with fixture.open("reopen", clock=100) as service:
            # The forced registration is durable: the retry replays it without doubling the units.
            assert service.increment("burst", "cpu", 2, 50) == saved["increments"][0]
            assert service.audit()["stock"]["cpu"]["increments"] == 2
            assert service.audit()["journal"]["sequence"] == saved["journal"]["sequence"]
        assert digest(fixture.journal) == before
    return {"scenario": "forced INCREMENT without reply", "exit": 82, "raw_sha256": before,
            "capacity": saved["stock"]["cpu"]["capacity"]}


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--jar", required=True)
    parser.add_argument("--output", type=pathlib.Path, required=True)
    args = parser.parse_args()
    root = args.output.resolve()
    root.mkdir(parents=True, exist_ok=False)
    results = [
        partial(args.jar, root / "torn-release"),
        claim(args.jar, root / "forced-claim"),
        increment(args.jar, root / "forced-increment"),
        worker(args.jar, root / "worker-before", "BEFORE_APPEND", 80, "INTERRUPTED"),
        worker(args.jar, root / "worker-after", "AFTER_FORCE", 82, "SUCCEEDED"),
    ]
    write_json(root / "summary.json", results)
    for result in results:
        print(f"PASS {result}")


if __name__ == "__main__":
    main()
