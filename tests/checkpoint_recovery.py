"""Checkpoint shortcut recovery against real process reopenings of one v1 journal."""
import argparse
import pathlib
import shutil
import sys

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[1] / "scripts"))
from fixture_runtime import Fixture, digest, write_json


COMPARED = ("inventory", "quotas", "waiting", "offers", "leases", "attempts", "receipts")


def state_of(audit):
    return {field: audit[field] for field in COMPARED}


def build_workload(service):
    service.capacity("cpu", 3)
    service.capacity("io", 2)
    service.quota("alpha", "cpu", 2)
    first = service.submit("alpha", "joint", "cpu=1,io=1", 1000)
    term = service.claim("alpha", first["id"])["term"]
    service.renew("alpha", term, "extend", 20)
    service.submit("beta", "waiting", "cpu=1,io=1", 1000)
    service.submit("alpha", "blocked", "cpu=2", 1000)
    action = service.launch("alpha", term, "checkpoint payload")
    return term, action["id"]


def offline_shortcut(jar, root):
    with Fixture(jar, root / "offline") as fixture:
        with fixture.open("original", clock=100, delay=250) as service:
            term, attempt = build_workload(service)
        # A normal full reopen durably interrupts the dangling work and is the equivalence baseline.
        with fixture.open("baseline", clock=100) as service:
            baseline = service.audit()
        full = fixture.verify("full-replay")
        assert full["journal"]["sequence"] == baseline["journal"]["sequence"]
        assert not fixture.checkpoint.exists()
        published = fixture.run_checkpoint("publish")
        assert fixture.checkpoint.exists()
        assert published["sequence"] == full["journal"]["sequence"]
        assert published["offset"] == full["journal"]["validBytes"]
        assert published["skippedTransactions"] == full["journal"]["sequence"]
        prefix_length = published["offset"]
        prefix_bytes = fixture.journal.read_bytes()[:prefix_length]
        with fixture.open("shortcut", clock=100) as service:
            audit = service.audit()
            assert state_of(audit) == state_of(baseline)
            assert audit["journal"]["checkpointSequence"] == published["sequence"]
            assert audit["journal"]["checkpointOffset"] == published["offset"]
            assert audit["journal"]["skippedTransactions"] == published["sequence"]
            assert audit["journal"]["sessionFlushes"] == 0
            assert service.action("alpha", attempt)["outcome"] == "INTERRUPTED"
            receipt = service.release("alpha", term, "after-checkpoint")
            assert service.release("alpha", term, "after-checkpoint") == receipt
            service.view("beta", 2)
        # Reopening through the checkpoint never rewrites the already-committed log prefix.
        assert fixture.journal.read_bytes()[:prefix_length] == prefix_bytes
        final = fixture.verify("verify-final")
        assert final["journal"]["sequence"] > full["journal"]["sequence"]
    return {"scenario": "offline checkpoint shortcut", "sequence": published["sequence"],
            "skipped": published["skippedTransactions"]}


def automatic_interval(jar, root):
    with Fixture(jar, root / "automatic") as fixture:
        with fixture.open("writer", clock=10, checkpoint_every=3) as service:
            service.capacity("cpu", 4)
            for index in range(4):
                service.submit("alpha", f"t{index}", "cpu=1", 100)
        assert fixture.checkpoint.exists()
        full = fixture.verify("full-replay")
        with fixture.open("reader", clock=10, checkpoint_every=3) as service:
            audit = service.audit()
            assert state_of(audit) == state_of(full)
            assert audit["journal"]["skippedTransactions"] > 0
            skipped = audit["journal"]["skippedTransactions"]
            assert audit["journal"]["checkpointSequence"] == skipped
        with fixture.open("again", clock=10, checkpoint_every=3) as service:
            assert service.audit()["journal"]["skippedTransactions"] == skipped
    return {"scenario": "automatic checkpoint interval", "skipped": skipped}


def torn_and_foreign(jar, root):
    with Fixture(jar, root / "rejected") as fixture:
        with fixture.open("original", clock=50) as service:
            service.capacity("cpu", 1)
            ticket = service.submit("alpha", "mine", "cpu=1", 100)
            service.claim("alpha", ticket["id"])
        full = fixture.verify("full-replay")
        fixture.run_checkpoint("publish")
        good = fixture.checkpoint.read_bytes()

        # Half-written checkpoint: fall back to a complete replay of this journal.
        fixture.checkpoint.write_bytes(good[: len(good) // 2])
        with fixture.open("torn", clock=50) as service:
            audit = service.audit()
            assert state_of(audit) == state_of(full)
            assert audit["journal"]["skippedTransactions"] == 0

        # Checkpoint from a different journal: binding digest must not match.
        fixture.checkpoint.write_bytes(good)
        with Fixture(jar, root / "foreign") as foreign:
            with foreign.open("other", clock=50) as service:
                service.capacity("io", 2)
                service.submit("beta", "alien", "io=1", 100)
            foreign.run_checkpoint("publish")
            shutil.copyfile(foreign.checkpoint, fixture.checkpoint)
        with fixture.open("foreign-rejected", clock=50) as service:
            audit = service.audit()
            assert state_of(audit) == state_of(full)
            assert audit["journal"]["skippedTransactions"] == 0
            assert service.request("alpha", "/v1/leases/1")["outcome"] == "ACTIVE"

        # Corrupt complete checkpoint: rejected as well, journal is untouched.
        fixture.checkpoint.write_bytes(good)
        damaged = bytearray(good)
        damaged[-1] ^= 0xFF
        fixture.checkpoint.write_bytes(damaged)
        journal_digest = digest(fixture.journal)
        with fixture.open("corrupt-rejected", clock=50) as service:
            audit = service.audit()
            assert state_of(audit) == state_of(full)
            assert audit["journal"]["skippedTransactions"] == 0
        assert digest(fixture.journal) == journal_digest

        # A fresh, valid checkpoint shortcuts again.
        fixture.checkpoint.write_bytes(good)
        with fixture.open("restored-shortcut", clock=50) as service:
            audit = service.audit()
            assert state_of(audit) == state_of(full)
            assert audit["journal"]["skippedTransactions"] == full["journal"]["sequence"]
    return {"scenario": "torn, foreign and corrupt checkpoints rejected",
            "sequence": full["journal"]["sequence"]}


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--jar", required=True)
    parser.add_argument("--output", type=pathlib.Path, required=True)
    args = parser.parse_args()
    root = args.output.resolve()
    root.mkdir(parents=True, exist_ok=False)
    results = [
        offline_shortcut(args.jar, root),
        automatic_interval(args.jar, root),
        torn_and_foreign(args.jar, root),
    ]
    write_json(root / "summary.json", results)
    for result in results:
        print(f"PASS {result}")


if __name__ == "__main__":
    main()
