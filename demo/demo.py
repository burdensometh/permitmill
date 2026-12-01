"""Two-client lifecycle, v1 original write and native reopen demo."""
import argparse
import hashlib
import pathlib
import shutil
import sys

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[1] / "scripts"))
from fixture_runtime import Fixture, digest, eventually, write_json


def run(jar, output):
    assert not (output / "journal.pmj").exists(), "choose a fresh output directory"
    trace = []
    with Fixture(jar, output) as fixture:
        with fixture.open("demo-original", clock=1000, delay=450) as service:
            assert service.cli(None, "/health")["status"] == "ready"
            service.capacity("cpu", 2)
            service.capacity("io", 1)
            first = service.submit("alpha", "joint", "io=1,cpu=2", 40)
            held = service.claim("alpha", first["id"])
            waiting = service.submit("beta", "handoff", "cpu=1,io=1", 50, 9)
            assert first["stage"] == "OFFERED" and waiting["stage"] == "WAITING"
            debt = service.capacity("cpu", 1)["inventory"]["cpu"]
            assert debt == {"capacity": 1, "occupied": 2, "available": 0, "debt": 1}
            trace.append({"event": "joint claim and shrink", "alpha": held, "beta": waiting, "cpu": debt})
            service.clock(1039)
            receipt = service.renew("alpha", held["term"], "pre-deadline", 20)
            assert receipt["expiresAt"] == 1060
            assert service.renew("alpha", held["term"], "pre-deadline", 20) == receipt
            action = service.launch("alpha", held["term"], "demo action")
            assert action["outcome"] == "RUNNING"
            work = eventually(lambda: service.action("alpha", action["id"]), lambda item: item["outcome"] != "RUNNING")
            assert work["outcome"] == "SUCCEEDED"
            assert work["proof"] == hashlib.sha256(f"{action['id']}\ndemo action".encode()).hexdigest()
            beta = service.claim("beta", waiting["id"])
            assert beta["term"] != held["term"]
            trace.append({"event": "near expiry renewal and subprocess settlement", "receipt": receipt,
                          "attempt": work, "beta": beta})
            replacement = service.submit("alpha", "replacement", "cpu=1", 500)
            assert replacement["stage"] == "WAITING"
            snapshot = service.clock(beta["expiresAt"])
            assert snapshot["leases"][-1]["outcome"] == "EXPIRED"
            current = service.claim("alpha", replacement["id"])
            blocked = service.submit("beta", "larger", "cpu=2", 500)
            assert blocked["stage"] == "WAITING"
            raw_state = service.audit()
            trace.append({"event": "exact deadline handoff", "alpha": current, "blocked": blocked["id"]})
        original = output / "v1-written.pmj"
        shutil.copyfile(fixture.journal, original)
        before = digest(fixture.journal)
        assert fixture.journal.read_bytes()[:8] == b"PMJ\x01\x00\x00\x00\x00"
        offline = fixture.verify("demo-v1-verify")
        assert digest(fixture.journal) == before
        assert offline["inventory"] == raw_state["inventory"] and offline["leases"] == raw_state["leases"]
        with fixture.open("demo-reopen", clock=beta["expiresAt"]) as service:
            reopened = service.audit()
            for field in ("inventory", "waiting", "leases", "attempts", "receipts"):
                assert reopened[field] == raw_state[field]
            assert reopened["journal"]["sessionFlushes"] == 0
            assert service.view("beta", blocked["id"])["stage"] == "WAITING"
            assert service.view("alpha", replacement["id"])["lease"] == current
            released = service.release("alpha", current["term"], "done")
            assert service.release("alpha", current["term"], "done") == released
            assert service.audit()["inventory"]["cpu"]["available"] == 1
            burst = service.increment("burst", "cpu", 1, 60)
            boosted = service.audit()["stock"]["cpu"]
            assert boosted["resident"] == 1 and boosted["increments"] == 1 and boosted["capacity"] == 2
            # The new units immediately satisfy the waiting joint request.
            assert service.view("beta", blocked["id"])["stage"] == "OFFERED"
            assert boosted["occupied"] == 2 and boosted["available"] == 0
            assert service.increment("burst", "cpu", 1, 60) == burst
        final = fixture.verify("demo-final-verify")
        assert final["increments"][0]["status"] == "ACTIVE" and final["stock"]["cpu"]["capacity"] == 2
        trace.append({"event": "original v1 read and reopen", "v1_sha256": before, "original_sequence":
                      offline["journal"]["sequence"], "released": released, "increment": burst,
                      "final_sequence": final["journal"]["sequence"]})
    write_json(output / "trace.json", trace)
    print(f"PASS original v1 header, verify and reopen: {before}")
    print("PASS joint grant, renewal, shrink debt, real child proof, exact-deadline handoff, durable idempotent release and keyed temporary increment")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--jar", required=True)
    parser.add_argument("--output", type=pathlib.Path, required=True)
    args = parser.parse_args()
    run(args.jar, args.output.resolve())


if __name__ == "__main__":
    main()
