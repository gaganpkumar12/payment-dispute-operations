# Payment dispute operations

Review a case, approve its evidence, then watch a worker crash after the simulated processor accepts the response. A replacement worker retrieves the original receipt. The demo checks that the exact approved evidence reached the processor.

### Run the demo

Requires JDK 21, Maven 3.9+, Docker Compose and Python 3.9+. From the repository root:

```sh
docker compose up -d --wait
mvn verify
python3 scripts/demo.py
```

The demo starts the API and two successive worker JVMs, then stops them. Allow about 10 seconds for the crashed worker's lease to expire. Each run uses fresh synthetic identifiers. Expect one case, two attempts and one acceptance for that run. Use a dedicated database with no competing workers. Testcontainers provisions an independent PostgreSQL database for the integration test.

### Operator flow

Start the API with `java -jar target/payment-dispute-operations-1.0.0.jar`. Run a second copy with `--spring.main.web-application-type=none --worker.enabled=true` for continuous processing. The API listens on loopback port 8081. Override `JDBC_URL`, `DB_USER`, `DB_PASSWORD`, `PORT` and the worker's `--processor.url` to use different endpoints.

| Endpoint | Purpose |
| --- | --- |
| POST /events | Deliver a processor envelope with eventId, kind, entity, payment, revision and body. See the demo for each event schema. |
| GET /cases | Review deadlines in ascending order and identify elapsed cases. |
| GET /cases/{id} | Inspect current evidence, reviewer, state, receipt and ordered audit history. |
| POST /cases/{id}/approve | Send reviewer and the reviewed evidence array. A stale or incomplete packet returns 409. |
| GET /simulator/receipts | Inspect accepted packets and receipts in the simulator ledger. |

For a terminal review, run `python3 scripts/review.py` to list cases by deadline. Then run `python3 scripts/review.py CASE_ID` to inspect the evidence and approve the displayed packet. Press Enter at the name prompt to leave the case open.

### Recovery contract

Inbox insertion and projection are one transaction. A reused event ID must carry the same envelope. Facts are full entity snapshots with monotonic revisions. Evidence updates and approval serialize by payment, and approval copies the reviewed packet into the durable job's case. An absent refund means no refund event is known. Payment, order and delivery proof are mandatory.

The worker leases one job with `SKIP LOCKED` and records the attempt before making an HTTP call. The processor commits acceptance in its own transaction using the dispute ID as the idempotency key. The worker fences completion by attempt number. A transient error schedules a capped exponential delay. A crash leaves the lease to expire. The processor checks for a prior receipt before enforcing the deadline, so a late retry can recover an on-time acceptance.

The API and processor share a local server and database for the simulation. Production integration requires authenticated events and operators, restricted access to audit and evidence, and a processor that guarantees durable idempotency or receipt lookup. The reviewer name here is supplied by the operator.

### When a refund arrives during review

The first committed worker claim is the dispatch boundary. Event ingestion and the first claim serialize on the payment key. The simulator treats any new or revised evidence as material. A changed packet before the boundary requires a new review. After that boundary the first send might already have succeeded. The worker keeps the approved packet and case ID fixed and records a follow-up for new evidence.

~~~mermaid
stateDiagram-v2
    OPEN --> QUEUED: reviewer approves a snapshot
    QUEUED --> OPEN: evidence changed before first claim
    QUEUED --> SUBMITTED: accepted or matching receipt found
    QUEUED --> EXPIRED: processor returns 410
    QUEUED --> QUEUED: uncertain delivery, reconcile before retry
    QUEUED --> Parked: permanent rejection or retry limit
    OPEN --> EXPIRED: review deadline passed
~~~

Parked means a queued job with a nonempty `delivery.parked_reason`. It is excluded from automatic claims. An operator can inspect the receipts, approval history and latest evidence with `python3 scripts/review.py CASE_ID`. This demo does not implement an authenticated operator resolution action.

| Observation | Next action |
|---|---|
| Timeout, malformed reply, 408, 429 or 5xx | Back off. Check the receipt before another send. Park a failed fifth attempt. |
| Receipt lookup returns 404 | Resend the same approved packet with the original key. |
| Matching acceptance after expiry | Save the original receipt. |
| Different packet on receipt, 409 or other permanent rejection | Park for investigation. |
| Stale worker returns | Ignore its result once another attempt owns the job. |

After building with the dedicated demo database running, use `python3 scripts/review_demo.py` for a refund before dispatch and a simulated 409. Use `python3 scripts/demo.py` for a crash after acceptance and new evidence before reconciliation. [Local observations](evidence/review.json) accompany the tests. `mvn test` also checks expiry, stale workers and the failure limit. The limit applies to returned failures. An abrupt process exit lets the lease expire.
