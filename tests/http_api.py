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
            blocker = service.submit("alpha", "blocker", "cpu=1")
            assert blocker["stage"] == "OFFERED"
            queued = service.submit("beta", "abandon", "cpu=1")
            assert queued["stage"] == "WAITING"
            cancel_path = f"/v1/requests/{queued['id']}/cancel"
            cancel_form = {"key": "give-up", "reason": "client abandoned"}
            assert service.request("alpha", cancel_path, cancel_form, expected=404)
            service.request("beta", cancel_path, method="GET", expected=405)
            cancelled = service.request("beta", cancel_path, cancel_form, method="POST")
            assert cancelled["outcome"] == "CANCELLED"
            assert service.request("beta", cancel_path, cancel_form, method="POST") == cancelled
            service.request("beta", cancel_path, {**cancel_form, "reason": "different"}, method="POST", expected=409)
            service.request("beta", f"/v1/requests/{queued['id']}/claim", method="POST", expected=409)
            assert service.view("beta", queued["id"])["stage"] == "CANCELLED"
            another = service.submit("beta", "abandon-keyonly", "cpu=1")
            assert another["stage"] == "WAITING"
            keyonly = service.request("beta", f"/v1/requests/{another['id']}/cancel", {"key": "key-only"}, method="POST")
            assert keyonly["outcome"] == "CANCELLED" and keyonly["reason"] == ""
        assert fixture.verify("http-replay")["attempts"][-1]["outcome"] == "FENCED"
        with fixture.open("http-reopen", clock=600) as service:
            assert service.request("admin", "/v1/admin/revoke", revocation) == revoked
            assert service.request("beta", cancel_path, cancel_form, method="POST") == cancelled
            assert service.view("beta", queued["id"])["stage"] == "CANCELLED"
            service.capacity("cpu", 3)
            assert service.view("beta", queued["id"])["stage"] == "CANCELLED"
            assert service.claim("alpha", blocker["id"]) is not None
    print("PASS HTTP methods, validation, tenant isolation, CLI, real action result, expiry, revocation and audited occupancy")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--jar", required=True)
    args = parser.parse_args()
    with tempfile.TemporaryDirectory(prefix="permitmill-http-") as directory:
        scenarios(args.jar, directory)


if __name__ == "__main__":
    main()
