# PermitMill

PermitMill is a Java 21 authority for simultaneously reserving several kinds of capacity, claiming the reservation as a timed lease, and settling controlled work against the lease term. The authority writes a durable version 1 journal and can migrate it, via fixed integer unit mappings, to a version 2 standard-unit journal. A private stock ledger accounts for offered and active units. A held unit can represent a CPU slot, an I/O slot, or another integer-valued resource on the same authority.

## Build and run

Use Linux with Java 21 (JDK) and Bash. Python 3 is used for the HTTP integration checks and the runnable fixtures. The product uses the JDK alone.

```sh
bash build.sh
bash test.sh
java -jar build/permitmill.jar help
```

Create an identities file with mode 0600 using the entries `admin NAME TOKEN` and `tenant NAME TOKEN`. Exactly one administrator and at least one tenant are required. Use distinct random tokens of 16–96 characters from letters, digits, underscore and hyphen. Create the journal's parent directory before running the authority.

```sh
java -jar build/permitmill.jar serve \
  --journal ./local/journal.pmj --identities ./local/identities.txt --port 8080
java -jar build/permitmill.jar client --url http://127.0.0.1:8080/health
```

The service listens on loopback. The Java client accepts `--token-file` with a single token, `--method POST` and an encoded `--form` for mutation routes. Standard HTTP clients can send an Authorization Bearer header and use the same routes.

## HTTP routes

Mutation bodies use `application/x-www-form-urlencoded`. The claim route uses an empty body. Responses are JSON. IDs, terms, deadlines and quantities are integer fields. Tenant routes look up only their owner's requests, terms and attempts.

| Method | Route | Form | Result |
| --- | --- | --- | --- |
| GET | `/health` | | Readiness and journal version |
| POST | `/v1/requests` | `key`, `units`, `duration`, optional `priority` | Request and any current offer |
| GET | `/v1/requests/{id}` | | Current request, offer, lease and attempt |
| POST | `/v1/requests/{id}/claim` | | Issued term, or the same term on retry |
| GET | `/v1/leases/{term}` | | Lease and terminal outcome |
| GET | `/v1/leases/{term}/proof` | | Ledger-verified held units, term and observed journal sequence |
| POST | `/v1/leases/{term}/renew` | `key`, `extension` | Durable renewal receipt |
| POST | `/v1/leases/{term}/release` | `key` | Durable release receipt |
| POST | `/v1/leases/{term}/work` | `payload` | Controlled child attempt |
| GET | `/v1/attempts/{id}` | | Attempt result and proof |
| POST | `/v1/admin/capacity` | `resource`, `quantity` | Updated audited stock |
| POST | `/v1/admin/quota` | `tenant`, `resource`, `limit` | Updated audited stock and quotas |
| POST | `/v1/admin/revoke` | `term`, `key`, `reason` | Durable administrator revocation receipt |
| GET | `/v1/admin/audit` | | Stock, waiting order, offers, leases and attempts |

A vector such as `cpu=2,io=1` is reserved in full. The scheduler considers higher priority before lower priority, then earlier tickets first. It may pass over an unsatisfiable ticket. An offer holds the exact vector until claim or the offer deadline. Shrinking stock or a quota may create debt and retains already reserved units. A quota limit of `-1` removes the limit. Configured quantities can be zero.

Deadlines use milliseconds as exclusive upper bounds. Renewal adds the extension to the prior deadline and the remaining horizon is limited to one hour. The same mutation key and arguments replay the stored receipt. A request key is unique within its tenant. The authority serializes transitions for one journal and uses an exclusive writer lock.

The only worker action is a fixed Java subprocess that returns the SHA-256 digest of the attempt identifier and input. An accepted result settles the lease and frees the capacity in the same durable transaction. An expired, released or administratively revoked term fences its pending work. Reopening marks previously started but unsettled work interrupted if its lease is still active. That lease may be released explicitly or expire. The authority keeps bounded in-memory ticket and action history over one v1 journal.

## v1 log and fixtures

```sh
java -jar build/permitmill.jar verify --journal ./local/journal.pmj
python3 demo/demo.py --jar build/permitmill.jar --output ./demo-output/demo
python3 tests/fault_process.py --jar build/permitmill.jar --output ./demo-output/fault
python3 bench/benchmark.py --jar build/permitmill.jar --output ./demo-output/bench
```

Use fresh output directories. The demo creates two local tenants, exercises contention, shrink, renewal and settlement, writes an original v1 file via the normal service and reopens it. The benchmark checks the expected grant order at three queue sizes. The process fixtures use fake time and can deliberately stop the fixture authority before append, mid-frame, or after force. Fixture controls are startup options. The fake-clock endpoint exists only if a fixture clock was selected.

The journal starts with `50 4d 4a 01 00 00 00 00`. Each frame has a big-endian length and CRC32C, followed by sequence, effective time, operation, event count and typed events. The writer forces a complete frame before making the new state visible. The verifier locks and reads the file without altering it. Serving truncates an incomplete final frame to the verified prefix. An invalid complete frame prevents startup.

## Standard-unit migration (v1 to v2)

When a resource is metered under a new name and standard unit, the legacy quantities are rescaled by fixed integer multipliers. The offline `migrate` command converts a complete v1 journal into a version 2 journal without ever modifying the source file: the target is built in a sibling temporary file and published with an atomic move, so a failed switch leaves the original v1 journal byte-for-byte readable.

The mapping file holds one `legacy standard multiplier` rule per line; blank lines and `#` comments are ignored, names follow the resource-name rules and the multiplier is a positive integer not exceeding `1,000,000,000`. The mapping must be injective (two legacy names cannot share one standard name) and cover **every** legacy resource that appears in the journal.

```sh
java -jar build/permitmill.jar migrate \
  --journal ./local/journal-v1.pmj --output ./local/journal-v2.pmj --mapping ./local/units.txt
# units.txt:
# cpu cores 1000
# io  iops  10
```

The conversion rescales, under one consistent unit, the configured **capacity**, every tenant **quota** (the unlimited `-1` sentinel is preserved), and every reservation vector — unclaimed offers, waiting tickets and claimed leases alike. Ticket ids, lease terms, offer/lease deadlines, journal sequence numbers and effective times are untouched, so the v2 ledger stays directly reconcilable against v1 records. A missing mapping, a non-injective mapping, an overflow, or any converted quantity above `1,000,000,000` aborts the switch and publishes no target; an incomplete final frame is also rejected (reopen the journal under v1 first to truncate it).

A v2 journal keeps the same frame encoding but begins with `50 4d 4a 02 00 00 00 00`, followed by a self-describing block that records the applied mapping for later reconciliation. Serving a v2 journal appends v2 frames and reports `"format": 2` on `/health` and in the audit journal block; all subsequent capacity shrinks, renewals and releases operate in standard units, and after a reopen the available capacity and capacity debt match the rescaled reservations. New journals created by `serve` still use the v1 header until explicitly migrated. The `verify` command reads either format without changing the file.
