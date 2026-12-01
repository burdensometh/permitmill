"""Process and HTTP helpers shared by the runnable local fixtures."""
from __future__ import annotations

import contextlib
import hashlib
import json
import pathlib
import re
import subprocess
import tempfile
import time
import urllib.error
import urllib.parse
import urllib.request

TEST_TOKENS = {
    "admin": "fixture_admin_Only_20261126",
    "alpha": "fixture_alpha_Only_20261126",
    "beta": "fixture_beta_Only_20261126",
}
READY = re.compile(r"^READY port=(\d+) format=v(\d+)$", re.M)


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def write_json(path, value):
    path.write_text(json.dumps(value, indent=2, sort_keys=True) + "\n", encoding="utf-8")


def eventually(read, verdict, timeout=12):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        result = read()
        if verdict(result):
            return result
        time.sleep(0.025)
    raise AssertionError(f"fixture condition did not become true: {result!r}")


class Fixture:
    def __init__(self, jar, output):
        self.jar = pathlib.Path(jar).resolve(strict=True)
        self.output = pathlib.Path(output).resolve()
        self.output.mkdir(parents=True, exist_ok=True)
        self.journal = self.output / "journal.pmj"
        self.scratch = None

    def __enter__(self):
        self.scratch = tempfile.TemporaryDirectory(prefix="permitmill-fixture-")
        self.auth = pathlib.Path(self.scratch.name) / "identities.txt"
        identities = []
        for role, token in TEST_TOKENS.items():
            credential = pathlib.Path(self.scratch.name) / f"{role}.token"
            credential.write_text(token + "\n", encoding="ascii")
            credential.chmod(0o600)
            identities.append(f"{'admin' if role == 'admin' else 'tenant'} {role} {token}")
        self.auth.write_text("\n".join(identities) + "\n", encoding="ascii")
        self.auth.chmod(0o600)
        return self

    def __exit__(self, *unused):
        self.scratch.cleanup()

    @contextlib.contextmanager
    def open(self, label, *, clock=100, delay=0, fault=None, offer_ms=500, journal=None):
        journal_path = self.journal if journal is None else pathlib.Path(journal)
        command = ["java", "-jar", str(self.jar), "serve", "--journal", str(journal_path),
                   "--identities", str(self.auth), "--port", "0", "--offer-ms", str(offer_ms)]
        if clock is not None:
            command.extend(("--fixture-clock", str(clock)))
        if delay:
            command.extend(("--fixture-worker-delay", str(delay)))
        if fault:
            command.extend(("--fixture-fault", fault))
        write_json(self.output / f"{label}.command.json", command)
        try:
            with (self.output / f"{label}.stdout").open("wb") as out, (self.output / f"{label}.stderr").open("wb") as err:
                process = subprocess.Popen(command, stdout=out, stderr=err)
                try:
                    port = self.wait_ready(process, self.output / f"{label}.stdout")
                    yield Running(self, process, port)
                finally:
                    if process.poll() is None:
                        process.terminate()
                    try:
                        process.wait(timeout=8)
                    except subprocess.TimeoutExpired:
                        process.kill()
                        process.wait(timeout=5)
        finally:
            if "process" in locals():
                (self.output / f"{label}.exit").write_text(str(process.returncode) + "\n", encoding="ascii")

    @staticmethod
    def wait_ready(process, stdout):
        def probe():
            found = READY.search(stdout.read_text(encoding="utf-8"))
            if found:
                return int(found.group(1))
            if process.poll() is not None:
                raise RuntimeError(f"server exited before readiness (status {process.returncode})")
            return None

        return eventually(probe, lambda port: port is not None)

    def verify(self, label, expected=0, journal=None):
        journal_path = self.journal if journal is None else pathlib.Path(journal)
        command = ["java", "-jar", str(self.jar), "verify", "--journal", str(journal_path)]
        write_json(self.output / f"{label}.command.json", command)
        proc = subprocess.run(command, capture_output=True, check=False, timeout=15)
        (self.output / f"{label}.stdout").write_bytes(proc.stdout)
        (self.output / f"{label}.stderr").write_bytes(proc.stderr)
        (self.output / f"{label}.exit").write_text(str(proc.returncode) + "\n", encoding="ascii")
        if proc.returncode != expected:
            raise AssertionError(f"verify returned {proc.returncode}: {proc.stderr.decode()}")
        return json.loads(proc.stdout) if proc.stdout else None

    def write_mapping(self, label, rows):
        path = self.output / f"{label}.mapping.txt"
        path.write_text("\n".join(rows) + "\n", encoding="ascii")
        return path

    def migrate(self, label, mapping_path, target, expected=0):
        command = ["java", "-jar", str(self.jar), "migrate", "--journal", str(self.journal),
                   "--output", str(target), "--mapping", str(mapping_path)]
        write_json(self.output / f"{label}.command.json", command)
        proc = subprocess.run(command, capture_output=True, check=False, timeout=15)
        (self.output / f"{label}.stdout").write_bytes(proc.stdout)
        (self.output / f"{label}.stderr").write_bytes(proc.stderr)
        (self.output / f"{label}.exit").write_text(str(proc.returncode) + "\n", encoding="ascii")
        if proc.returncode != expected:
            raise AssertionError(f"migrate returned {proc.returncode}: {proc.stderr.decode()}")
        return json.loads(proc.stdout) if proc.stdout else None


class Running:
    def __init__(self, fixture, process, port):
        self.fixture = fixture
        self.process = process
        self.origin = f"http://127.0.0.1:{port}"
        self.opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))

    def request(self, role, path, form=None, *, method=None, expected=200, raw=None):
        headers = {}
        if role:
            headers["Authorization"] = f"Bearer {TEST_TOKENS[role]}"
        body = raw
        if form is not None:
            body = urllib.parse.urlencode(form).encode("ascii")
        if body is not None:
            headers["Content-Type"] = "application/x-www-form-urlencoded"
        request = urllib.request.Request(self.origin + path, data=body, headers=headers, method=method)
        try:
            response = self.opener.open(request, timeout=6)
        except urllib.error.HTTPError as rejected:
            response = rejected
        with response:
            data = json.load(response)
            if response.status != expected:
                raise AssertionError(f"{request.method} {path}: HTTP {response.status}, expected {expected}, body {data}")
            return data

    def cli(self, role, path):
        jar = str(self.fixture.jar)
        command = ["java", "-jar", jar, "client", "--url", self.origin + path]
        if role:
            token_path = pathlib.Path(self.fixture.scratch.name) / f"{role}.token"
            command.extend(("--token-file", str(token_path)))
        output = subprocess.run(command, capture_output=True, check=True, timeout=12)
        return json.loads(output.stdout)

    def capacity(self, resource, quantity):
        return self.request("admin", "/v1/admin/capacity", {"resource": resource, "quantity": quantity})

    def quota(self, tenant, resource, limit):
        return self.request("admin", "/v1/admin/quota", {"tenant": tenant, "resource": resource, "limit": limit})

    def submit(self, role, key, units, duration=100, priority=0):
        return self.request(role, "/v1/requests",
                            {"key": key, "units": units, "duration": duration, "priority": priority})

    def view(self, role, request):
        return self.request(role, f"/v1/requests/{request}")

    def claim(self, role, request):
        return self.request(role, f"/v1/requests/{request}/claim", method="POST")["lease"]

    def renew(self, role, term, key, extension):
        return self.request(role, f"/v1/leases/{term}/renew", {"key": key, "extension": extension})

    def release(self, role, term, key):
        return self.request(role, f"/v1/leases/{term}/release", {"key": key})

    def launch(self, role, term, payload):
        return self.request(role, f"/v1/leases/{term}/work", {"payload": payload}, expected=202)

    def action(self, role, attempt):
        return self.request(role, f"/v1/attempts/{attempt}")

    def clock(self, millis):
        return self.request("admin", "/v1/admin/clock", {"millis": millis})

    def audit(self):
        return self.request("admin", "/v1/admin/audit")
