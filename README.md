# PermitMill

PermitMill is a Java 21 authority for simultaneously reserving several kinds of capacity, claiming the reservation as a timed lease, and settling controlled work against the lease term. The authority writes a durable version 1 journal. A private stock ledger accounts for offered and active units. A held unit can represent a CPU slot, an I/O slot, or another integer-valued resource on the same authority.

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
| POST | `/v1/admin/increment` | `key`, `resource`, `quantity`, `duration` | Durable temporary capacity increment |
| POST | `/v1/admin/quota` | `tenant`, `resource`, `limit` | Updated audited stock and quotas |
| POST | `/v1/admin/revoke` | `term`, `key`, `reason` | Durable administrator revocation receipt |
| GET | `/v1/admin/audit` | | Stock, increments, waiting order, offers, leases and attempts |

A vector such as `cpu=2,io=1` is reserved in full. The scheduler considers higher priority before lower priority, then earlier tickets first. It may pass over an unsatisfiable ticket. An offer holds the exact vector until claim or the offer deadline. Shrinking stock or a quota may create debt and retains already reserved units. A quota limit of `-1` removes the limit. Configured quantities can be zero.

An administrator can register a temporary capacity increment with `POST /v1/admin/increment`: `key` names it, `quantity` is added to the resource's available stock immediately, and `duration` fixes its own exclusive deadline. Registration is a durable operation, so the same `key` with the same `resource`, `quantity` and `duration` replays the stored record and never adds units twice; reusing the key with different arguments conflicts. A resident `POST /v1/admin/capacity` update changes only the resident amount and never overwrites a live increment, so total capacity is the resident amount plus the live increments. Each increment ends at its own deadline: it stops granting new reservations but does not revoke units already offered or leased, so debt can appear when occupied work outlives the increment. The journal replays every increment with the deadline recorded at registration, so a reopen (or an offline `verify`) still settles it against its original deadline even when the clock has moved past it.

Deadlines use milliseconds as exclusive upper bounds. Renewal adds the extension to the prior deadline and the remaining horizon is limited to one hour. The same mutation key and arguments replay the stored receipt. A request key is unique within its tenant. The authority serializes transitions for one journal and uses an exclusive writer lock.

The audit response reports each resource under `inventory` as the effective `capacity` (resident plus live increments), `occupied`, `available` and `debt`. The parallel `stock` map splits that into `resident` capacity, remaining `increments`, and the combined `capacity`, `occupied`, `available` and `debt`, so the resident amount, the increment total and the resulting debt can be reconciled. The `increments` list shows every registered key with its `resource`, `quantity`, `registeredAt`, `expiresAt` and a `status` of `ACTIVE` or `EXPIRED` evaluated at the audit time.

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
