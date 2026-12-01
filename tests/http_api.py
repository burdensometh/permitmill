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
    print("PASS HTTP methods, validation, tenant isolation, CLI, real action result, expiry, revocation and audited occupancy")


def temporary_increments(jar, directory):
    with Fixture(jar, directory) as fixture:
        with fixture.open("increment", clock=1000) as service:
            service.request("alpha", "/v1/admin/increment", expected=403)
            service.request("admin", "/v1/admin/increment", {"key": "burst", "resource": "absent", "quantity": 1,
                                                            "duration": 100}, expected=400)
            service.capacity("cpu", 0)
            registered = service.increment("burst", "cpu", 2, 100)
            assert registered["expiresAt"] == 1100 and registered["status"] == "ACTIVE"
            stock = service.audit()["stock"]["cpu"]
            assert stock == {"capacity": 2, "resident": 0, "increments": 2, "occupied": 0, "available": 2, "debt": 0}
            # The same key and arguments replay without adding units; different arguments conflict.
            assert service.increment("burst", "cpu", 2, 100) == registered
            service.request("admin", "/v1/admin/increment", {"key": "burst", "resource": "cpu", "quantity": 3,
                                                            "duration": 100}, expected=409)
            held = service.submit("alpha", "held", "cpu=2", duration=200)
            assert held["stage"] == "OFFERED"
            lease = service.claim("alpha", held["id"])
            # A resident capacity change never overwrites the live increment.
            assert service.capacity("cpu", 1)["stock"]["cpu"]["capacity"] == 3
        with fixture.open("increment-handoff", clock=1100) as service:
            after = service.audit()
            assert after["stock"]["cpu"]["increments"] == 0
            assert after["stock"]["cpu"]["occupied"] == 2
            assert after["stock"]["cpu"]["capacity"] == 1
            assert after["stock"]["cpu"]["debt"] == 1
            assert after["increments"][0]["status"] == "EXPIRED"
            assert service.view("alpha", held["id"])["lease"] == lease
            waiting = service.submit("beta", "waiting", "cpu=1")
            assert waiting["stage"] == "WAITING"
            service.release("alpha", lease["term"], "done")
            assert service.view("beta", waiting["id"])["stage"] == "OFFERED"
            assert service.audit()["stock"]["cpu"]["debt"] == 0
        replay = fixture.verify("increment-verify")
        assert replay["increments"][0]["status"] == "EXPIRED"
        assert replay["stock"]["cpu"]["capacity"] == 1
    print("PASS temporary keyed increments, capacity-change isolation, deadline handoff and audited reconciliation")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--jar", required=True)
    args = parser.parse_args()
    with tempfile.TemporaryDirectory(prefix="permitmill-http-") as directory:
        root = pathlib.Path(directory)
        scenarios(args.jar, root / "lifecycle")
        temporary_increments(args.jar, root / "increments")


if __name__ == "__main__":
    main()
