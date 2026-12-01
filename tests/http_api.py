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


def time_gate(jar, directory):
    with Fixture(jar, directory) as fixture:
        with fixture.open("gate", clock=100, offer_ms=500) as service:
            service.capacity("cpu", 1)
            # A high-priority ticket whose earliest-grant moment is still in the future.
            gated = service.request("alpha", "/v1/requests", {
                "key": "timed", "units": "cpu=1", "duration": 100,
                "priority": 50, "notBefore": 400,
            })
            assert gated["stage"] == "WAITING" and gated["notBefore"] == 400
            # The closed gate must not block a feasible, lower-priority small ticket.
            small = service.submit("beta", "small", "cpu=1", priority=-1)
            assert small["stage"] == "OFFERED"
            assert service.audit()["waiting"] == [gated["id"]]
            # Retrying the identical request is idempotent and keeps the original ticket and gate.
            retry = service.request("alpha", "/v1/requests", {
                "key": "timed", "units": "cpu=1", "duration": 100,
                "priority": 50, "notBefore": 400,
            })
            assert retry["id"] == gated["id"] and retry["notBefore"] == 400
            # A different gate on the same key conflicts.
            service.request("alpha", "/v1/requests", {
                "key": "timed", "units": "cpu=1", "duration": 100,
                "priority": 50, "notBefore": 401,
            }, expected=409)
            # A malformed gate is rejected at the boundary.
            service.request("alpha", "/v1/requests", {
                "key": "bad-gate", "units": "cpu=1", "duration": 100, "notBefore": -1,
            }, expected=400)
            # Free the slot, then move only the clock: no stock change, yet the gate opens.
            lease = service.claim("beta", small["id"])
            service.release("beta", lease["term"], "free")
            service.clock(399)
            assert service.view("alpha", gated["id"])["stage"] == "WAITING"
            service.clock(400)
            opened = service.view("alpha", gated["id"])
            assert opened["stage"] == "OFFERED" and opened["offer"]["offeredAt"] == 400
            assert service.audit()["inventory"]["cpu"]["occupied"] == 1
            granted_lease = service.claim("alpha", gated["id"])
            assert service.view("alpha", gated["id"])["stage"] == "CLAIMED"
            assert granted_lease["request"] == gated["id"]
        # Reopening the durable journal preserves the gate-derived grant.
        with fixture.open("gate-reopen", clock=400) as service:
            recovered = service.view("alpha", gated["id"])
            assert recovered["stage"] == "CLAIMED" and recovered["notBefore"] == 400
    print("PASS earliest-grant time gate over HTTP: bypass, idempotent retry, clock-driven grant, reopen")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--jar", required=True)
    args = parser.parse_args()
    with tempfile.TemporaryDirectory(prefix="permitmill-http-") as directory:
        scenarios(args.jar, directory)
        time_gate(args.jar, tempfile.mkdtemp(prefix="permitmill-gate-"))


if __name__ == "__main__":
    main()
