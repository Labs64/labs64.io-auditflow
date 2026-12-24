# AGENTS.md — Labs64.IO :: AuditFlow

Audit-logging pipeline: REST → broker → pipelines → transformer → sink. Polyglot monorepo (Java backend + Python transformer/sink).

## graphify

For codebase questions, run `graphify query "<question>"` when graphify-out/graph.json exists. Use `graphify path` for relationships and `graphify explain` for concepts. After code changes, run `graphify update .`.

## Repository layout

| Path | Service | Stack | Port |
|------|---------|-------|------|
| `auditflow-be/` | Backend | Java, Spring Boot, Maven (versions: the `labs64io-parent` pom) | 8080 |
| `auditflow-transformer/` | Transformer | Python, FastAPI | 8081 |
| `auditflow-sink/` | Sink | Python, FastAPI | 8082 |
| `auditflow-api/` | API contract + client (shared, validated models) | Java 17, Maven | n/a |

Root files: `justfile` (task runner), `docker-compose.yml` (local stack), `docker-compose-observability.yml` (observability overlay via `just up obs`), `docker-compose-sqs.yml` (backend on Amazon SQS via ElasticMQ, `just up sqs`), `docker-compose-nats.yml` (backend on NATS JetStream, `just up nats`).

## Data flow

```
POST /audit/publish  (direct; via gateway: /auditflow/api/v1/audit/publish — Traefik owns and strips the version prefix)
    → AuditPublisherService → broker (RabbitMQ, Amazon SQS or NATS JetStream) ingest
    → IngestConsumer → AuditService.processAuditEvent()
    → for each enabled pipeline:
        TransformationService → POST http://transformer:8081/transform/{name}
        SinkService → POST http://sink:8082/sink/{name}
```

- **AuditFlow is a router/pipeline, NOT a system of record — settled decision, do not reopen.** It has **no database of its own**: no Postgres, no event store. Do not propose or add one. AuditFlow ingests → redacts → routes → delivers; the configured **sinks** (OpenSearch, ClickHouse, S3/GCS/Azure Blob, Splunk, Snowflake, Database, …) are the systems of record and own persistence/retention/query. Durability = confirmed broker buffering + per-pipeline retries over hours + per-tenant DLQ (`/actuator/dlq/<tenantId>`, replayable or purgeable) + the sink. Redis is dedup-only (idempotency TTL), not storage. "Store audit events in AuditFlow" is out of scope by design — point a pipeline at a durable sink instead.
- Backend is both producer and consumer of the same broker. **Brokers: RabbitMQ (default), Amazon SQS or NATS JetStream**, picked by `auditflow.broker.type` (Kafka is not supported). Everything outside `broker/` talks to the port `broker/MessageBroker` (`BrokerMessage`, `Destination`: ingest, ingest DLQ, delivery, delay, tenant DLQ, quarantine); broker types and SDKs appear only in the adapters `broker/rabbit/`, `broker/sqs/` and `broker/nats/`, each a `@ConditionalOnProperty` configuration with its own consumers feeding `IngestConsumer` and `DeliveryWorker.process`. A new broker is a new adapter package, nothing else. `BrokerEnvironmentPostProcessor` keeps Boot's RabbitMQ auto-configuration out when the broker is not RabbitMQ.
- Two stages: the router (`AuditService`) turns an event into one delivery message per matching pipeline on the delivery queue; `DeliveryWorker` delivers via `PipelineExecutor` and settles each message as delivered, deferred (backpressure, no attempt spent), retried (delay tiers 5s…3h, `RetryPolicy.TIERS`) or dead-lettered to the tenant's DLQ. RabbitMQ (`broker/rabbit/RabbitTopology`): delay queues with TTL + dead-letter exchange, DLQ `labs64-audit-dlq.<tenant>`; the ingest queue/DLQ keep the exact names and arguments the former Spring Cloud Stream binder declared — never change them, existing brokers reject a different declaration. SQS (`broker/sqs/SqsQueueNames`): `<prefix>ingest|ingest-dlq|delivery|quarantine|dlq-<tenant>`, delays as per-message delays (> 15 min re-parked via a not-before header), all headers in one JSON message attribute, 1 MiB per message (ingest answers 413 above it), 14-day retention. NATS (`broker/nats/NatsNames`, `NatsTopology`): streams `<prefix>ingest|ingest-dlq|delivery|delay|dlq|quarantine`, the DLQ stream with one subject per tenant, one subject **and consumer** per delay tier (so parked retries never use up the delivery consumer's ack-pending limit); full streams refuse (`discard=new`), redelivery is unlimited, and `Nats-Msg-Id` is never set, since JetStream would drop retries and replays as duplicates.
- Every publish waits until the broker stored it (`MessageBroker.publishEach`: RabbitMQ publisher confirm via `ConfirmingPublisher`, SQS a successful `SendMessage`, NATS a JetStream publish ack); `/audit/publish` answers 200 only after it. Ack a consumed message only after its outcome is stored. An ingest message the router cannot handle is retried 3× in place, then moved to the ingest DLQ (`IngestConsumer`, header `x-exception-message`).
- Per-pipeline `retry` (`maxAttempts`, `maxAge`) and `batch` (`enabled`, `maxSize`) in tenant files. Poison (4xx, malformed transformer output) is dead-lettered, never dropped.
- Pipelines are independent — one failing never delays or repeats delivery to the others.
- **Pipeline steps** (`labs64.io-docs/modules/auditflow/configuring-pipelines`, "Pipeline steps and the step context"): a pipeline has either `transformer(s)` + `sink` (one step) or `steps`, never both (`tenant/PipelineShape`, checked at parse). `PipelineExecutor` runs every pipeline as a list of steps (`getEffectiveSteps()`); a sink's returned `context` goes, under the step name, to later steps' transformers as the event's top-level `context` (≤ 4 KiB, `MAX_CONTEXT_BYTES`). A failure after a finished step carries `StepProgress` in `x-auditflow-steps-done` / `x-auditflow-context` (`DeliveryHeaders.CARRIED`), so retry, defer and DLQ replay resume there (a replay of an entry dead-lettered as `MALFORMED` starts over: its progress may be what could not be read). `context` is reserved in `AuditEvent`: ingest refuses a non-empty one, `JacksonConfig` never writes it, and `PipelineExecutor` removes one an event still brought along before any step sees it. Steps of one pipeline are coupled on purpose; pipelines stay independent.

## Tenant model (silo isolation)

Multi-tenant by construction: every pipeline belongs to exactly one tenant, and events route only through the pipeline set owned by the event's tenant (`TenantPipelineRegistry` — no global list, no fall-through). Tenantless events belong to the reserved `_platform` pseudo-tenant.

- **Tenant config source** (`tenants.source.mode`): `local-dir` (built-in default — `<tenantId>.yaml` files in a mounted dir, `tenants.source.local-dir.path`, 5s poll; compose mounts `./tenants`) or `gitops-configmap` (explicit; ConfigMaps labelled `auditflow.io/tenant`, fabric8 watch — set by the Helm chart).
- **Onboarding** = add `tenants/<tenantId>.yaml` (local) or a labelled ConfigMap (k8s): `tenantId`, `enabled`, `quota` (rateLimitPerSec/burst), `pipelines` (same shape as before). Picked up live, no restart. Offboarding = remove it; in-flight events then quarantine (`TENANT_UNRESOLVED`).
- **Ingest gate** (`TenantGate`, at `POST /audit/publish`): unprovisioned → `403 TENANT_NOT_PROVISIONED`, disabled → `403 TENANT_DISABLED`, over per-tenant quota → `429 TENANT_RATE_LIMITED` + `Retry-After`. Rate-limit backend: `tenants.ratelimit.backend` = `in-memory` (default, single replica) or `redis` (multi-replica, Lua token bucket; Helm sets it).
- **Default broker credentials**: `guest/guest` stops the start (`DefaultBrokerCredentialsGuard`) and so does NATS without any authentication (`NatsBrokerConfiguration`), unless `auditflow.broker.allow-default-credentials` is set, as the `local` profile and `docker-compose.yml` do.
- **Redaction fails closed**: an enabled rule without a field or action stops the start, and a rule failing at runtime fails the publish rather than letting the raw value through.
- **Legacy `auditflow.pipelines` fails startup** by design — move pipelines into `tenants/_platform.yaml`.
- **Sink credentials**: `${secretRef:<key>}` in sink properties, resolved at delivery from the tenant's own store — `secretRef.resolver` = `env` (default, `AUDITFLOW_TENANT_<ID>_<KEY>`) or `k8s-secret` (Secret `auditflow-tenant-<id>-creds`). Missing key ⇒ retryable failure → DLQ, never a blank or another tenant's credential.
- **Tenant-scoped DLQ**: one queue per tenant (RabbitMQ `labs64-audit-dlq.<tenant>`, SQS `<prefix>dlq-<tenant>`, NATS subject `<prefix>dlq.<tenant>`; one entry per failed pipeline) plus the legacy shared ingest DLQ filtered by tenant. `/actuator/dlq/<tenantId>` — GET to inspect (by pipeline and reason), POST to replay, **DELETE to purge (irreversible — discards entries instead of replaying them)**, both optionally for one `pipeline`; only that tenant's messages are touched, and there is no un-scoped DLQ operation.
- **Telemetry**: `auditflow.tenant.events{tenant,provider,outcome}` counter (outcomes: routed/delivered/quarantined/rejected:*) + Grafana `tenant` variable in the overview dashboard.
- Core stays a router: it is read-only on tenant config in every profile and still has no database (see the settled decision above).

## Backend details

- **OpenAPI-first**: canonical spec at `auditflow-api/src/main/resources/openapi/openapi-audit-v1.yaml`. Never edit generated Java under `target/`.
- **Pipelines are configuration**, not code — per tenant (see "Tenant model" above). Each = name, enabled, condition, transformer.name, sink.name, sink.properties.
- **Conditions**: `ConditionEvaluator` with operators `eq, neq, contains, startsWith, endsWith, in, notIn, exists, notExists, regex, gt, gte, lt, lte, eqIgnoreCase, cidr, notCidr, wildcard, notWildcard`; a rule with `match` + `rules` is a nested group (max depth 8). Field paths support dot notation. `cidr` parses literals only (never DNS) and `wildcard` is a non-backtracking glob, so neither can be abused for slow matching.
- **Pipeline dry run**: `GET /actuator/pipelines/<tenantId>` (deployed pipelines, effective retry/batch, warnings) and `POST /actuator/pipelines/<tenantId>/dry-run` (`PipelineDryRunController`; events or fixture `cases`, optional inline tenant document). Repository tenants have fixtures in `tenants/fixtures/`, checked by `TenantFixturesTest`.
- **Service discovery**: pluggable via `*.discovery.mode` (`local` | `kubernetes`).
- **HTTP to Python**: reactive `WebClient` (5s connect / 10s response), cached per base URL.
- Cross-cutting: `CorrelationIdFilter`, `GlobalExceptionHandler`, `JacksonConfig`, `OpenAPIConfig`.

## Python services (transformer + sink)

Both use the same plugin pattern — keep symmetric when editing one.

- `POST /transform/{id}` or `/sink/{id}` → `importlib.import_module(id)` → call function.
- Transformer: `transform(input_data: dict) -> dict`
- Sink: `process(event_data: dict, properties: dict) -> dict`; optionally
  `process_batch(events: list, properties: dict) -> list` for pipelines with `batch.enabled`: one
  outcome per event in input order (a dict, or an Exception; a `ValueError` is poison, anything else
  is retried). Without it the service sends the events through `process`, up to 8 at a time. Shared
  helpers live in `auditflow-sink/auditflow_sdk.py` (`deliver_each`, `chunk_indexes`,
  `batch_object_name`, `jsonl_body`, `RejectedEvent`). Eleven shipped sinks have it; `GET /registry`
  reports `batch: true|false`.
- A sink that puts a table, column or database name into SQL text validates it with
  `auditflow_sdk.sql_identifier` (plain identifiers only; `postgres_sink`, `clickhouse_sink`,
  `snowflake_sink` do). Event data is always a bound parameter or the request body.
- ID validated against `^[a-zA-Z0-9_]+$` — **keep this regex consistent** with Java `TransformationService`/`SinkService`.
- Module resolution: `transformers/` / `sinks/` (shipped), `transformers_bootstrap/` / `sinks_bootstrap/` (mounted at runtime, git-ignored).
- `GET /registry` lists available modules (also Docker healthcheck).
- `zero` (pass-through) is applied by the backend, never called (`TransformationService.isIdentity`).
- Logging per event: the backend's ingest line ("Audit event published") is the one INFO line; per-event
  transformer/sink success lines are DEBUG, and the services drop successful `/transform/` and `/sink/`
  access lines (`AUDITFLOW_ACCESS_LOG_OK=true` keeps them). Failures always log.
- `telemetry.py` = business telemetry abstraction (no OpenTelemetry imports in app code; auto-instrumentation via `entrypoint.sh` when `OTEL_EXPORTER_OTLP_ENDPOINT` is set).

### Adding a transformer or sink

1. Drop `myname.py` into `transformers/` or `sinks/` implementing the required function.
2. Add Python packages to `requirements.txt` if needed.
3. Reference from pipeline: `transformer.name: myname` / `sink.name: myname`.
4. No backend code change needed — name resolved dynamically.

## Build, run, test

```bash
just up          # build + start stack (incl. ClickHouse; `full` additionally starts Redis)
just up obs      # stack + OTel + Tempo + Loki + Prometheus + Grafana
just up sqs      # stack with the backend on Amazon SQS (ElasticMQ, docker-compose-sqs.yml)
just up nats     # stack with the backend on NATS JetStream (docker-compose-nats.yml)
just log sink    # tail a service (backend|transformer|sink|rabbitmq|clickhouse)
just down        # stop   |   just clean = also remove volumes
```

ClickHouse is in the default stack as a **queryable** sink for the local flow. The end-to-end round
trip lives in `examples/getting-started.ipynb` **section 6** — publish → poll → `SELECT` → assert
the column contract (keep new local-flow checks there, not in a shell script). `just ch-events` /
`just ch-stats` / `just ch "<SQL>"` query it ad hoc; `just ch-seed` publishes a synthetic
API + Payment Gateway event stream to query against. Pipelines are enabled in `tenants/demo.yaml` and
`tenants/_platform.yaml`.

**The ClickHouse core stays domain-free.** `audit_clickhouse` and `schema.sql` carry the generic
audit vocabulary only; a use case is a **layer on top**, never a widening of the core. A layer is
three files that must agree: an `ALTER TABLE ADD COLUMN` script, a transformer built on
`audit_clickhouse.make_transform({extra key: column})` (mounted into `transformers_bootstrap`, not
shipped in the image), and the pipeline that selects it. The shipped stack uses the generic layer
only (`schema.sql`, `audit_clickhouse`, `tenants/_platform.yaml` and `tenants/demo.yaml`).

**`extra` is an open map — four invariants** (`auditflow-transformer/tests/test_extra_contract.py`
enforces them across every module in `transformers/`, so a new transformer is covered on arrival):

1. **Open** — no `extra` key is required; the well-known 6 are a convention, not a schema.
2. **Absent is absent** — never fabricate `"unknown"` / `"N/A"` / `level: "UNKNOWN"` for a missing
   key. A placeholder is indistinguishable from a publisher that really sent it.
3. **Nothing is dropped** — a non-promoted key always reaches the sink via its metadata channel.
4. **Uniform extension** — every promoting transformer exposes
   `make_transform(extra_promoted=None, module_id=None)` and `transform.promoted`.

These bind the **generic** modules. A **domain** module may require its own keys (`netlicensing_sink`
needs `extra.transaction`) provided it documents them and gates on `eventType` first.

The shared vocabulary lives in `auditflow-transformer/auditflow_sdk.py` (`WELL_KNOWN_EXTRA`,
`resolve_promoted`, `stringify_value`) — **service root, never `transformers/`**: the registry
imports every non-`__` `*.py` there and reports a module without a `transform` callable as broken.
Promotion also accepts `AUDITFLOW_PROMOTED_KEYS` / `AUDITFLOW_PROMOTED_KEYS_<MODULE_ID>` (JSON
object); a malformed value **must** keep raising at import so the registry excludes the module
instead of silently dropping a column.

`schema.sql` is a compose init script, applied only on an empty data dir — `just clean` after
editing it. Invariants to preserve when touching any of this:

- **Never add a domain key to `audit_clickhouse` or a domain column to `schema.sql`.** Extend via
  `make_transform(extra_promoted)` + an `ALTER TABLE` script. A transformer takes no pipeline
  properties, so the *module id* is what selects a vocabulary — one module per domain.
  `test_audit_clickhouse_contract.py` fails on a domain leak into either generic file.
- Every promoted key needs a column and every column a promoted key, or the pairing silently
  half-works — the sink inserts with `input_format_skip_unknown_fields=1`, so a key with no column
  is dropped rather than rejected. A layer should carry a test asserting that pairing.
- **`event_time` is the analytics axis**, `timestamp` is receipt time. Partitioning, sorting, TTL
  and every KPI query group on `event_time`; grouping on `timestamp` silently breaks any backfill
  or replay. Ingest sets an omitted `eventTime` to the receipt time, so `event_time` is never null (the transformer
  keeps a fallback for events queued before that).
- **`audit_events` is a `ReplacingMergeTree`** keyed on `event_id` — money queries use `FINAL`.
  A materialized view is an insert trigger and never sees that dedup, which is why only the
  high-volume operational metrics are rolled up and revenue is not.
- Never redact a key that is promoted to a reporting dimension — a redacted column reads as empty,
  not as an error. See the redaction comment in `docker-compose.yml`.

Per-service:
```bash
mvn -B clean package -DskipTests -pl auditflow-be -am   # build JAR (api + backend from this checkout)
mvn -B verify -pl auditflow-be -am                      # test backend
cd auditflow-transformer && just run-local   # uvicorn :8081
cd auditflow-sink        && just run-local   # uvicorn :8082
```

Local URLs: Swagger `:8080/swagger-ui.html`, transformer/sink `:8081/docs` / `:8082/docs`, RabbitMQ `:15673` (guest/guest), ElasticMQ (SQS, `just up sqs`) `:9324`, NATS (`just up nats`) `:4222`, monitoring `:8222`, Grafana `:3000` (admin/admin).

## Gateway-edge regression suite (`tests/e2e/`)

Black-box, Robot Framework, gateway-edge only — see `labs64.io-tests/AGENTS.md` for the full
convention (tags, mock-oidc, the `local-k8s-only` kubectl exception). Runs against the local k3d
dev cluster (`labs64.io-helm-charts`'s `just up`), not the plain `docker-compose.yml` stack — that
stack has no gateway in front of it.

| File | Covers |
|---|---|
| `smoke.robot` | Happy path (single + batch), 400 validation, 413 over the gateway body limit |
| `authz.robot` | Auth/authz scope matrix; non-bearer and empty credentials; error-body shape; `X-Auth-*` headers cannot grant a scope |
| `tenant_isolation.robot` | Gateway-derived tenant is authoritative (payload `tenantId` and `X-Auth-Tenant` header are ignored, single and batch); unprovisioned tenants rejected |
| `request_validation.robot` | `POST /audit/publish` contract: field-limit boundary pairs, the `eventTime` window, `eventId` echo and retry, receipt-time header, Content-Type 415, undeclared methods and paths denied, malformed/hostile bodies answer 400 |
| `batch_publish.robot` | `POST /audit/publish/batch`: one result per event in order, counts and indexes consistent, partial acceptance (invalid, malformed, out-of-window events), the 100-event limit, whole-request 400/403/413/415, `eventId` echo |
| `pipeline_routing.robot` | Non-matching events produce no delivery attempt; fan-out dead-letters once per failed pipeline |
| `condition_operators.robot` | Every `ConditionEvaluator` operator branch + match:all/any |
| `redaction.robot` | PII masking before publish (baseline + local-k8s content corroboration) |
| `dlq_replay.robot` | DLQ inspect is non-destructive; replay drains and is tenant-scoped |
| `dlq_admin.robot` | The DLQ operator endpoint: 401/403 access control, entry fields, `limit`/`pipeline` handling, purge (counted, per pipeline, tenant-scoped), invalid input |
| `pipeline_steps.robot` | A publisher-set `context` is refused (single and batch), an empty one accepted; a step's failure dead-letters with `stepsDone` (second step) or none (first step), once |
| `quota_enforcement.robot` | Per-tenant token bucket: 429 + Retry-After, recovery, per-event limiting in a batch, another tenant unaffected |
| `secret_ref_resolution.robot` | Resolvable vs. missing `${secretRef:...}` — fail-closed, never blank |

`pipeline_routing`, `condition_operators`, `dlq_replay`, `dlq_admin`, `pipeline_steps`, `quota_enforcement` and `secret_ref_resolution` use a dedicated `t_regression`/`t_regression_quota` tenant pair (mock-oidc personas
`auditflow-regression`/`auditflow-regression-quota`, provisioned in
`overrides/auditflow/values.local.yaml` in `labs64.io-helm-charts`) — deliberately aggressive
fixtures (tiny quotas, pipelines that always fail via an unresolvable secretRef) that must never
touch `t_mock`, which every other suite shares. A DLQ entry is per **failed pipeline** of an event
(one delivery message each), and the failing probe pipelines set `retry.maxAttempts: 1` so they
dead-letter at once instead of retrying for 24 h; every conditional probe pipeline is still ANDed with
a unique `extra.op` discriminator so at most one probe can ever match a given test event.

## Conventions

- Java and Maven versions are enforced by maven-enforcer-plugin; the numbers live in the poms and `tool-versions.env`, not here.
- **Versions and the build parent.** The backend inherits `io.labs64:labs64io-parent` (`labs64.io-commons`): the Spring Boot line, BOM security overrides, shared dependency/plugin versions and the commons libraries all come from that one parent version — never re-pin them here. No pom carries a version (`<version>${revision}</version>`, default `0.0.0-SNAPSHOT`): a release is a GitHub Release whose tag `X.Y.Z` becomes the jar, image and chart `appVersion`. A release build refuses `-SNAPSHOT` inputs, so the parent must point at a released version before tagging.
  The same release publishes `io.labs64:auditflow-api` at that version (`labs64io-docker-publish.yml`); `auditflow-api` is a standalone pom on purpose (a plain client for Java 17 consumers).
- **Two times, no third** (`labs64.io-docs/modules/auditflow`, "Time fields"). `eventTime` = **event time**: when the action happened, the
  publisher's claim, the axis of every report; `timestamp` = **receipt time**: when AuditFlow received the event,
  server-assigned (`readOnly`, never trust client input), for arrival order, dedup versions and an archive's date
  folders. Ingest (`EventTimePolicy`, the one place) stamps `timestamp`, defaults an omitted `eventTime` to it and
  rejects an `eventTime` outside `auditflow.event-time.max-future` / `max-age` with 400. Transformers and sinks never
  read the two keys or the clock themselves: `auditflow_sdk.event_time` / `received_at` (sink and transformer SDK).
  A destination's own arrival time is named for what it is (`inserted_at`) and never reported on. Enforced by
  `tests/test_time_fields.py` in both Python services — keep new modules inside it, don't add exceptions.
- **Credentials from env vars only** — `RABBITMQ_USERNAME`/`RABBITMQ_PASSWORD` have no defaults. SQS takes no credentials from configuration: the AWS SDK default chain (IRSA / Pod Identity on EKS). NATS: `AUDITFLOW_BROKER_NATS_*`, never in the server URL (refused at startup).
- Backend tests: JUnit 5 + Spring Boot Test in `auditflow-be/src/test/java/`.
- Python tests: pytest in `tests/` directories, run via `just test-transformer` / `just test-sink`.
- Logging: SLF4J/Logback with logstash JSON encoder to stdout; `io.labs64` at DEBUG. trace_id/span_id MDC populated by the OTel Java Agent when observability is enabled.

## Where to make common changes

| Goal | Where |
|------|-------|
| API contract | `auditflow-api/src/main/resources/openapi/openapi-audit-v1.yaml` |
| Java client | `auditflow-api/src/main/java/io/labs64/auditflow/client/` |
| Message broker (port, adapters, a new broker) | `auditflow-be/.../broker/` — `MessageBroker` + `broker/rabbit/`, `broker/sqs/`, `broker/nats/`; config `auditflow.broker.*` in `application.yml`; tests use `InMemoryBroker` (port) `FakeSqs` (SQS adapter) and a real server through Testcontainers (NATS adapter, `NatsServer`; skipped without Docker) |
| Pipeline config | per-tenant `tenants/<tenantId>.yaml` (local-dir; compose mounts `./tenants`) or labelled ConfigMap (k8s) — legacy global `auditflow.pipelines` fails startup |
| Tenant model (registry/gate/providers) | `auditflow-be/src/main/java/io/labs64/audit/tenant/` |
| Condition operator | `auditflow-be/.../service/ConditionEvaluator.java` |
| Add transformer | `auditflow-transformer/transformers/<name>.py` |
| Add sink | `auditflow-sink/sinks/<name>.py` |
| Add a use-case field vocabulary | a transformer built on `audit_clickhouse.make_transform()` + an `ALTER TABLE` script — never new keys in the generic module (see "Build, run, test"); or, deployment-wide with no code, `AUDITFLOW_PROMOTED_KEYS` / `AUDITFLOW_PROMOTED_KEYS_<MODULE_ID>` (still needs the matching sink column) |
| OTel Collector config | `observability/otel-collector/config.yaml` |
| Grafana dashboard | `observability/grafana/dashboards/*.json` |
| Observability toggle (local) | `docker-compose-observability.yml` (`just up obs`) — env-only, no rebuild |
| Business telemetry | `auditflow-be` src/main/java/io/labs64/audit/telemetry/, transformer/sink `telemetry.py` |
| CPU per event (before sizing requests, after a hot-path change) | `bench/bench.sh` (whole path in Docker at a fixed rate; JFR profiling notes in its header) |

## Working rules for every change

- Judge the change against the **Quality bar for every change** in `labs64.io-workspace/AGENTS.md` (stability of the ecosystem, no regression, no network surprises, performance, HA and resilience, testability, maintainability), and say in the pull request how each applies, or why it does not.
- Every pull request is assigned to its author and added to the `Labs64.IO` GitHub Project (`labs64.io-workspace/AGENTS.md`, "Pull requests").
- Before you push: `mvn -B verify -pl auditflow-be -am`, `just test-transformer` and `just test-sink`. AuditFlow is the audit trail of everything else: a change that can drop, duplicate or misroute an event, or leak one tenant's data to another, is a defect in every module that depends on it.
