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
| POST | `/v1/admin/quota` | `tenant`, `resource`, `limit` | Updated audited stock and quotas |
| POST | `/v1/admin/revoke` | `term`, `key`, `reason` | Durable administrator revocation receipt |
| GET | `/v1/admin/audit` | | Stock, waiting order, offers, leases and attempts |

A vector such as `cpu=2,io=1` is reserved in full. The scheduler considers higher priority before lower priority, then earlier tickets first. It may pass over an unsatisfiable ticket. An offer holds the exact vector until claim or the offer deadline. Shrinking stock or a quota may create debt and retains already reserved units. A quota limit of `-1` removes the limit. Configured quantities can be zero.

Deadlines use milliseconds as exclusive upper bounds. Renewal adds the extension to the prior deadline and the remaining horizon is limited to one hour. The same mutation key and arguments replay the stored receipt. A request key is unique within its tenant. The authority serializes transitions for one journal and uses an exclusive writer lock.

The only worker action is a fixed Java subprocess that returns the SHA-256 digest of the attempt identifier and input. An accepted result settles the lease and frees the capacity in the same durable transaction. An expired, released or administratively revoked term fences its pending work. Reopening marks previously started but unsettled work interrupted if its lease is still active. That lease may be released explicitly or expire. The authority keeps bounded in-memory ticket and action history over one v1 journal.

## v1 log, checkpoints and fixtures

```sh
java -jar build/permitmill.jar verify --journal ./local/journal.pmj
java -jar build/permitmill.jar checkpoint --journal ./local/journal.pmj [--checkpoint ./local/journal.pmjc]
python3 demo/demo.py --jar build/permitmill.jar --output ./demo-output/demo
python3 tests/fault_process.py --jar build/permitmill.jar --output ./demo-output/fault
python3 tests/checkpoint_recovery.py --jar build/permitmill.jar --output ./demo-output/checkpoint
python3 bench/benchmark.py --jar build/permitmill.jar --output ./demo-output/bench
```

Use fresh output directories. The demo creates two local tenants, exercises contention, shrink, renewal and settlement, writes an original v1 file via the normal service and reopens it. The benchmark checks the expected grant order at three queue sizes. The process fixtures use fake time and can deliberately stop the fixture authority before append, mid-frame, or after force. Fixture controls are startup options. The fake-clock endpoint exists only if a fixture clock was selected.

The journal starts with `50 4d 4a 01 00 00 00 00`. Each frame has a big-endian length and CRC32C, followed by sequence, effective time, operation, event count and typed events. The writer forces a complete frame before making the new state visible. The verifier locks and reads the file without altering it. Serving truncates an incomplete final frame to the verified prefix. An invalid complete frame prevents startup.

### Checkpoints and shortcut recovery

As the journal grows, the authority can reopen from a checkpoint of a committed sequence and then apply only the transactions after that position, instead of replaying every frame. A checkpoint is a separate file (default `journal.pmjc` next to the journal, overridable with `--checkpoint`) and never modifies the original log: the full v1 journal and its ordering stay readable for offline verification.

```sh
java -jar build/permitmill.jar serve --journal ./local/journal.pmj --identities ./local/identities.txt \
  --checkpoint-every 100
```

`--checkpoint-every N` publishes a fresh checkpoint after every N committed transactions while serving; `0` (the default) disables automatic checkpoints. The standalone `checkpoint` command replays the whole journal offline and writes one checkpoint at its last committed sequence. `checkpointNow()` exposes the same operation to embedded callers.

Each checkpoint file begins with `50 4d 4a 43 01 00 00 00`, then a big-endian length and CRC32C over a binary snapshot. The snapshot binds itself to the journal with the committed sequence, effective time, exact frame-boundary byte offset and the SHA-256 digest of every journal byte up to that offset, followed by the complete authority state: capacities, quotas and their occupancy, every ticket in queue order with the next ticket id, live offers, the full lease history with the next term id, original renew/release and revocation receipts, and the full attempt history with the next attempt id. The snapshot is re-validated by the same cross-table invariants used after a live replay.

On reopen the authority loads the checkpoint only when every binding still holds. The journal prefix is independently walked frame by frame: the anchored offset must be an exact frame boundary (a mid-frame or truncated end-of-file offset is refused), the prefix must contain exactly the anchored sequence number of contiguous, checksum-valid frames whose last effective time equals the anchor, and its bytes must hash to the recorded SHA-256; the snapshot time must also agree with its anchor and the snapshot must pass the same cross-table invariants used after a live replay. It then seeks to the anchored offset and applies only later frames. A half-written checkpoint, a checksum failure, a checkpoint produced from a different journal, a fabricated sequence or time, an offset that is not a frame boundary, or any internally inconsistent snapshot is rejected, and the service recovers by replaying this journal from its header. These are content-integrity and correct-binding checks against accidental damage and honest cross-log mismatch; like the journal's own CRC32C frames they are not a keyed authentication of an attacker who can already replace the data files. Reopening through a checkpoint therefore reaches the same leases and reservations, waiting order, occupancy accounts, original receipts and next ids as a complete replay; the audit's `journal` block reports `checkpointSequence`, `checkpointOffset` and `skippedTransactions` (the number of older transactions the shortcut did not have to replay, equal to the checkpoint sequence). A checkpoint is written to a temporary file, forced and atomically replaced, so it is either fully present or absent.
