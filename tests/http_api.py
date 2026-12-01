"""Native HTTP and CLI integration around the packaged authority."""
import argparse
import hashlib
import pathlib
import sys
import tempfile

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[1] / "scripts"))
from fixture_runtime import Fixture, eventually


def scenarios(jar, directory):
    with Fixture(jar, directory) as fixture:
        with fixture.open("http", clock=500, delay=250) as service:
            assert service.cli(None, "/health") == {"status": "ready", "format": 1}
            assert service.request(None, "/v1/admin/audit", expected=401)["error"] == "unauthenticated"
            assert service.request("beta", "/v1/admin/audit", expected=403)["error"] == "forbidden"
            service.request("admin", "/v1/requests", expected=403)
            service.request("alpha", "/v1/requests", expected=405)
            for raw in (b"key=one&key=two", b"key=%QQ", b"bad=one"):
                service.request("alpha", "/v1/requests", raw=raw, expected=400)
            service.request("alpha", "/v1/requests", raw=b"key=" + b"a" * 8200, expected=413)
            service.request("admin", "/v1/admin/quota", {"tenant": "absent", "resource": "cpu", "limit": 1}, expected=400)
            service.capacity("cpu", 1)
            service.capacity("io", 1)
            a = service.submit("alpha", "shared", "cpu=1,io=1")
            b = service.submit("beta", "shared", "io=1")
            assert (a["stage"], b["stage"]) == ("OFFERED", "WAITING")
            service.request("beta", f"/v1/requests/{a['id']}/claim", method="POST", expected=404)
            lease = service.claim("alpha", a["id"])
            assert service.claim("alpha", a["id"]) == lease
            assert service.cli("alpha", f"/v1/leases/{lease['term']}") == lease
            occupied = service.request("alpha", f"/v1/leases/{lease['term']}/proof")
            assert occupied["heldUnits"] == {"cpu": 1, "io": 1} and occupied["journalSequence"] > 0
            service.request("beta", f"/v1/leases/{lease['term']}/proof", expected=404)
            service.request("beta", f"/v1/leases/{lease['term']}", expected=404)
            service.request("beta", f"/v1/leases/{lease['term']}/work", {"payload": "forbidden"}, expected=404)
            first = service.launch("alpha", lease["term"], "fixed payload")
            assert first["outcome"] == "RUNNING"
            assert service.launch("alpha", lease["term"], "fixed payload")["id"] == first["id"]
            done = eventually(lambda: service.action("alpha", first["id"]),
                              lambda result: result["outcome"] != "RUNNING")
            proof = hashlib.sha256(f"{first['id']}\nfixed payload".encode()).hexdigest()
            assert done["outcome"] == "SUCCEEDED" and done["proof"] == proof
            assert service.view("beta", b["id"])["stage"] == "OFFERED"
            assert service.audit()["inventory"]["cpu"]["occupied"] == 0
            b_lease = service.claim("beta", b["id"])
            fenced = service.launch("beta", b_lease["term"], "expires")
            snapshot = service.clock(b_lease["expiresAt"])
            assert snapshot["leases"][-1]["outcome"] == "EXPIRED"
            assert service.action("beta", fenced["id"])["outcome"] == "FENCED"
            assert snapshot["inventory"]["io"]["occupied"] == 0
            capped = service.submit("beta", "revocation", "cpu=1")
            to_revoke = service.claim("beta", capped["id"])
            attempt = service.launch("beta", to_revoke["term"], "will be revoked")
            revocation = {"term": to_revoke["term"], "key": "admin-r", "reason": "withdraw stock"}
            service.request("beta", "/v1/admin/revoke", revocation, expected=403)
            revoked = service.request("admin", "/v1/admin/revoke", revocation)
            assert revoked["outcome"] == "REVOKED"
            assert service.request("admin", "/v1/admin/revoke", revocation) == revoked
            service.request("admin", "/v1/admin/revoke", {**revocation, "reason": "different"}, expected=409)
            proof = service.request("beta", f"/v1/leases/{to_revoke['term']}/proof")
            assert proof["heldUnits"] == {} and proof["lease"]["outcome"] == "REVOKED"
            assert service.action("beta", attempt["id"])["outcome"] == "FENCED"
        assert fixture.verify("http-replay")["attempts"][-1]["outcome"] == "FENCED"
        with fixture.open("http-reopen", clock=600) as service:
            assert service.request("admin", "/v1/admin/revoke", revocation) == revoked
        batch_http(fixture)
    print("PASS HTTP methods, validation, tenant isolation, CLI, real action result, expiry, revocation and audited occupancy")


def batch_http(fixture):
    with fixture.open("http-batch", clock=700) as service:
        service.capacity("cpu", 4)
        terms = []
        for index in range(3):
            ticket = service.submit("alpha", f"bulk-{index}", "cpu=1")
            terms.append(service.claim("alpha", ticket["id"])["term"])
        waiting = service.submit("beta", "bulk-wait", "cpu=3")
        assert waiting["stage"] == "WAITING"

        # One frame for the mixed batch; the missing term fails inside the same response.
        flushes = service.audit()["journal"]["sessionFlushes"]
        sequence = service.audit()["journal"]["sequence"]
        reply = service.release_batch("alpha", [
            (terms[0], "b0"), (9999, "absent"), (terms[1], "b1"), (terms[2], "b2"),
        ])
        statuses = [item["status"] for item in reply["results"]]
        assert statuses == [200, 404, 200, 200]
        assert reply["results"][1]["error"] == "not_found"
        assert reply["results"][0]["receipt"]["outcome"] == "RELEASED"
        audit = service.audit()
        assert audit["journal"]["sessionFlushes"] == flushes + 1
        assert audit["journal"]["sequence"] == sequence + 1
        assert service.view("beta", waiting["id"])["stage"] == "OFFERED"

        # Retrying the identical batch replays receipts without another flush.
        again = service.release_batch("alpha", [
            (terms[0], "b0"), (9999, "absent"), (terms[1], "b1"), (terms[2], "b2"),
        ])
        assert again == reply
        audit = service.audit()
        assert audit["journal"]["sessionFlushes"] == flushes + 1
        assert audit["journal"]["sequence"] == sequence + 1

        # A lease owned by another tenant is per-item 404, while a known receipt still replays for anyone;
        # no frame is written when every item fails.
        guarded = service.claim("alpha", service.submit("alpha", "bulk-guarded", "cpu=1")["id"])
        foreign = service.release_batch("beta", [(guarded["term"], "intruder"), (9999, "absent")])
        assert [item["status"] for item in foreign["results"]] == [404, 404]
        assert service.view("alpha", guarded["request"])["lease"]["outcome"] == "ACTIVE"
        foreign_seq = service.audit()["journal"]["sequence"]
        assert service.release_batch("beta", [(guarded["term"], "intruder")])["results"][0]["status"] == 404
        assert service.audit()["journal"]["sequence"] == foreign_seq
        clash = service.release_batch("alpha", [(terms[0], "different")])
        assert clash["results"][0]["status"] == 409 and clash["results"][0]["error"] == "conflict"

        # Form and routing validation.
        service.request("alpha", "/v1/releases", raw=b"term=1", expected=400)
        service.request("alpha", "/v1/releases",
                        raw=b"term=1&key=k&term=2", expected=400)
        service.request("alpha", "/v1/releases",
                        raw=b"term=1&term=2&key=a", expected=400)
        service.request("alpha", "/v1/releases", raw=b"term=0&key=k", expected=400)
        service.request("alpha", "/v1/releases", raw=b"term=1&key=" + b"k" * 65, expected=400)
        service.request("alpha", "/v1/releases", raw=b"term=1&key=k&bogus=x", expected=400)
        service.request("alpha", "/v1/releases", method="GET", expected=405)
        service.request(None, "/v1/releases", raw=b"term=1&key=k", expected=401)
    replayed = fixture.verify("http-batch-replay")
    released = [lease for lease in replayed["leases"] if lease["outcome"] == "RELEASED"]
    assert len(released) == 3
    with fixture.open("http-batch-reopen", clock=750) as service:
        retried = service.release_batch("alpha", [(terms[0], "b0"), (9999, "absent")])
        assert [item["status"] for item in retried["results"]] == [200, 404]
        assert service.audit()["journal"]["sessionFlushes"] == 0
    print("PASS batch release: single flush, mixed per-item outcomes, idempotent retry, isolation and validation")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--jar", required=True)
    args = parser.parse_args()
    with tempfile.TemporaryDirectory(prefix="permitmill-http-") as directory:
        scenarios(args.jar, directory)


if __name__ == "__main__":
    main()
