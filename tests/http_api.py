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
            service.capacity("cpu", 2)
            lane1 = service.request("alpha", "/v1/requests",
                                    {"key": "lane-1", "units": "cpu=1", "duration": 100, "lane": "fast"})
            assert lane1["lane"] == "FAST" and lane1["stage"] == "OFFERED"
            same = service.request("alpha", "/v1/requests",
                                   {"key": "lane-1", "units": "cpu=1", "duration": 100, "lane": "fast"})
            assert same["id"] == lane1["id"]
            service.request("alpha", "/v1/requests", {"key": "lane-1", "units": "cpu=1", "duration": 100}, expected=409)
            service.request("alpha", "/v1/requests",
                            {"key": "lane-bad", "units": "cpu=1", "duration": 100, "lane": "turbo"}, expected=400)
            lane2 = service.request("alpha", "/v1/requests",
                                    {"key": "lane-2", "units": "cpu=1", "duration": 100, "lane": "fast"})
            assert lane2["stage"] == "WAITING"
            peer = service.request("beta", "/v1/requests",
                                   {"key": "lane-3", "units": "cpu=1", "duration": 100, "lane": "fast"})
            assert peer["stage"] == "OFFERED"
            lane_lease = service.claim("alpha", lane1["id"])
            assert service.view("alpha", lane2["id"])["stage"] == "WAITING"
            service.release("alpha", lane_lease["term"], "lane-done")
            assert service.view("alpha", lane2["id"])["stage"] == "OFFERED"
        assert fixture.verify("http-replay")["attempts"][-1]["outcome"] == "FENCED"
        with fixture.open("http-reopen", clock=600) as service:
            assert service.request("admin", "/v1/admin/revoke", revocation) == revoked
    print("PASS HTTP methods, validation, tenant isolation, CLI, real action result, expiry, revocation, audited occupancy and fast-lane quota")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--jar", required=True)
    args = parser.parse_args()
    with tempfile.TemporaryDirectory(prefix="permitmill-http-") as directory:
        scenarios(args.jar, directory)


if __name__ == "__main__":
    main()
