"""Native HTTP and CLI integration around the packaged authority."""
import argparse
import hashlib
import pathlib
import shutil
import sys
import tempfile

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[1] / "scripts"))
from fixture_runtime import Fixture, digest, eventually


def migration(jar, directory):
    directory = pathlib.Path(directory)
    with Fixture(jar, directory) as fixture:
        with fixture.open("migrate-v1", clock=500) as service:
            assert service.cli(None, "/health") == {"status": "ready", "format": 1}
            service.capacity("cpu", 4)
            service.capacity("io", 2)
            service.quota("alpha", "cpu", 3)
            held = service.submit("alpha", "joint", "cpu=2,io=1", duration=400)
            service.claim("alpha", held["id"])
            waiting = service.submit("beta", "queued", "cpu=1", duration=400)
            assert waiting["stage"] == "OFFERED"
        source_before = digest(fixture.journal)
        mapping = fixture.write_mapping("migrate", ["cpu cores 1000", "io iops 10"])
        v2_target = directory / "journal-v2.pmj"
        summary = fixture.migrate("migrate", mapping, v2_target)
        assert summary["format"] == 2 and summary["frames"] > 0
        assert digest(fixture.journal) == source_before  # original v1 is byte-stable and readable
        offline = fixture.verify("migrate-v2-verify", journal=v2_target)
        assert offline["journal"]["format"] == 2
        assert offline["journal"]["unitMapping"] == [
            {"resource": "cpu", "standardResource": "cores", "multiplier": 1000},
            {"resource": "io", "standardResource": "iops", "multiplier": 10},
        ]
        assert offline["inventory"]["cores"] == {
            "capacity": 4000, "occupied": 3000, "available": 1000, "debt": 0}
        assert offline["inventory"]["iops"] == {
            "capacity": 20, "occupied": 10, "available": 10, "debt": 0}
        assert offline["quotas"]["alpha"]["cores"]["limit"] == 3000
        lease = offline["leases"][0]
        assert lease["term"] == held["id"] and lease["units"] == {"cores": 2000, "iops": 10}
        assert lease["expiresAt"] == 900  # original deadline is preserved, only units rescale

        # A missing mapping must abort without publishing a target and leave v1 readable.
        bad_mapping = fixture.write_mapping("migrate-missing", ["cpu cores 1000"])
        fixture.migrate("migrate-missing", bad_mapping, directory / "must-not-exist.pmj", expected=2)
        assert not (directory / "must-not-exist.pmj").exists()
        assert digest(fixture.journal) == source_before

        with fixture.open("migrate-v2", clock=600, journal=v2_target) as service:
            assert service.cli(None, "/health") == {"status": "ready", "format": 2}
            shrink = service.capacity("cores", 1000)
            assert shrink["inventory"]["cores"]["debt"] == 2000
            receipt = service.renew("alpha", lease["term"], "extend", 200)
            assert receipt["expiresAt"] == 1100 and receipt["term"] == lease["term"]
            service.release("alpha", lease["term"], "return")
            audit = service.audit()
            assert audit["inventory"]["cores"]["debt"] == 0
            # beta's rescaled offer still occupies cores=1000 after alpha returned.
            assert audit["inventory"]["cores"]["occupied"] == 1000
        reopened = fixture.verify("migrate-v2-reopen", journal=v2_target)
        assert reopened["inventory"]["cores"]["available"] == 0
        assert reopened["leases"][0]["outcome"] == "RELEASED"
    print("PASS v1 to v2 unit migration, abort safety and standard-unit shrink, renew and release")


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


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--jar", required=True)
    args = parser.parse_args()
    with tempfile.TemporaryDirectory(prefix="permitmill-http-") as directory:
        scenarios(args.jar, directory)
        migration(args.jar, tempfile.mkdtemp(prefix="permitmill-migrate-"))


if __name__ == "__main__":
    main()
