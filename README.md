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
| POST | `/v1/releases` | repeated `term`, `key` pairs | Per-item receipts or errors in one frame |
| POST | `/v1/leases/{term}/work` | `payload` | Controlled child attempt |
| GET | `/v1/attempts/{id}` | | Attempt result and proof |
| POST | `/v1/admin/capacity` | `resource`, `quantity` | Updated audited stock |
| POST | `/v1/admin/quota` | `tenant`, `resource`, `limit` | Updated audited stock and quotas |
| POST | `/v1/admin/revoke` | `term`, `key`, `reason` | Durable administrator revocation receipt |
| GET | `/v1/admin/audit` | | Stock, waiting order, offers, leases and attempts |

A vector such as `cpu=2,io=1` is reserved in full. The scheduler considers higher priority before lower priority, then earlier tickets first. It may pass over an unsatisfiable ticket. An offer holds the exact vector until claim or the offer deadline. Shrinking stock or a quota may create debt and retains already reserved units. A quota limit of `-1` removes the limit. Configured quantities can be zero.

Deadlines use milliseconds as exclusive upper bounds. Renewal adds the extension to the prior deadline and the remaining horizon is limited to one hour. The same mutation key and arguments replay the stored receipt. A request key is unique within its tenant. The authority serializes transitions for one journal and uses an exclusive writer lock.

`POST /v1/releases` settles several distinct lease terms in one call. Encode the batch as repeated, positionally paired form fields, for example `term=7&key=a&term=9&key=b`, with at most 64 pairs. Every accepted item is closed and re-offered inside a single journal frame that is forced once, so a batch of `n` releases costs one flush rather than `n`. An item that references an unknown or foreign term, an inactive lease, or a key already used with another release fails independently with the same status and error shape as the single-release route; other items still commit. Item order is the request order, and the resulting capacity changes and new offers are equivalent to running those releases serially. Each item keeps its own `(term, key)` idempotency: reconnecting and resending the same batch replays the stored receipts for committed items without writing another frame, while items that never committed are retried safely. Because the whole batch is one frame, a crash before the frame is forced discards every item atomically on reopen; a crash after the force leaves the receipts recoverable with their original keys.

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
