# Plugin architecture and dependency inversion

- Status: proposed, narrowed after review (2026-11-22)
- Date: 2026-11-11
- Scope (v1): repository formats, storage, remote transport
- Implementation: #508

## Context

kkRepo already separates implementations into Maven modules, but the server remains the
composition root for every format, storage backend and network client. Adding a format or a
storage technology currently means changing the server module, and external code cannot be
loaded without rebuilding the distribution.

The storage SPI is the first successful step of the inversion:

- `core/blobstore/BlobStoreProvider` is a small port (`type`, `supports`, `signature`,
  `create`, `invalidate`).
- `core/blobstore/BlobStoreProviders` resolves a persisted `blob_store` row to a provider.
- `storage-file`, `storage-s3` and `storage-azure` implement the port.
- `server/maven/BlobStorageRegistry` depends on `List<BlobStoreProvider>`, not on a concrete
  factory.

This proposal applies the same pattern to repository formats and network transports, behind a
common registration mechanism.

## Decision: v1 objective

> Establish extension interfaces for repository formats, storage and remote transport, and
> assemble existing implementations through a common registration mechanism. Artifact lifecycle,
> permissions and multi-replica coordination remain host responsibilities. Validate the boundaries
> with one complete format before expanding the extension surface.

v1 is limited to the five core contracts below, uses the existing built-in implementations as their
first consumers, and validates them with Git LFS end to end. Everything else is deferred (see
[Deferred](#deferred)).

## Current coupling points

| Coupling | Location | Consequence |
| --- | --- | --- |
| Closed format enum | `core/RepositoryFormat` (891 references in `server`) | A new format requires editing the enum and every switch. |
| Servlet/Spring in the handler port | `server/routing/RepositoryProtocolHandler`, `RepositoryProtocolRequest` | A plugin cannot stay framework-agnostic; it depends on `ResponseEntity`, `HttpServletRequest` and `MultipartFile`. |
| Wide runtime record | `server/maven/RepositoryRuntime` | The request context mixes configuration with server-only concerns (proxy credentials, NTLM, redirect hosts). |
| Concrete network client | `server/maven/HttpRemoteFetcher` | No transport SPI; proxy services cannot use an alternative implementation. |
| No plugin loader | none | External JARs cannot contribute handlers or providers. |
| Broad persistence contract | `PersistenceStores` (all DAOs) | A plugin would depend on the full JDBC surface and the internal schema. |

## The five core contracts

### 1. Extension interfaces and registration

Three extension points: repository formats (with their protocol handlers), storage and remote
transport. A plugin implements `KkRepoPlugin` and registers through `PluginContext`:

```java
public interface KkRepoPlugin {
    PluginDescriptor descriptor();
    void contribute(PluginContext context);
}

public interface PluginContext {
    void registerRemoteTransport(RemoteTransportProvider provider);
    void registerRepositoryFormat(RepositoryFormatProvider provider);
    void registerRepositoryProtocolHandler(RepositoryProtocolHandler handler);
    void registerBlobStoreProvider(BlobStoreProvider provider);
}
```

- A format descriptor (`RepositoryFormatDescriptor`) carries the `FormatId`, the display name and
  the supported repository types. `FormatId` is an open identifier at the routing boundary; the
  `RepositoryFormat` enum stays for built-in code.
- Handlers are framework-agnostic: `RepositoryProtocolHandler` exchanges portable
  `RepositoryRequest`/`RepositoryResponse` values; no Spring or servlet type crosses the port.
  `PluginProtocolDispatcher` adapts them to the existing routing pipeline.
- Built-in implementations are registered through the same SPI: the runtime discovers classpath
  plugins with `ServiceLoader` (`PluginLoader.loadBuiltins`) before signed external JARs, into the
  same registry.
- Startup validation, all-or-nothing: duplicate plugin ids, format ids, transport types, blob store
  types and protocol routes fail startup, whatever the registration order, and so does an API
  version mismatch. A plugin can add a blob store type but cannot replace a built-in one. A plugin
  whose required host services are not all available at registration also fails startup, so a
  missing dependency is never discovered by the first request; tracking the remaining checks is
  implementation work, not an open contract question.
- No Recipe/Facet framework in v1; Nexus's composition approach is borrowed only for the
  format/handler split.

### 2. Artifact operations owned by the host

Plugins own protocol parsing and protocol metadata. The host owns transactions, blob references,
audit and reclamation, and exposes them as narrow, format-level operations (`PluginHostService`)
around the existing publish, read, query and delete services. Plugins look them up through
`RepositoryContext.service(Class)`.

The Git LFS port is the first example:

```java
public interface GitLfsHostOperations extends PluginHostService {
    long maxObjectBytes();
    GitLfsBatchResult batch(RepositoryContext repository, GitLfsProtocol.Batch batch);
    void verify(RepositoryContext repository, String oid, long size);
    void upload(RepositoryContext repository, String oid, String uploadId, long contentLength,
        InputStream body) throws IOException;
    GitLfsStoredObject find(RepositoryContext repository, String oid);   // runs the download policy
    InputStream open(RepositoryContext repository, GitLfsStoredObject object, GitLfsByteRange range)
        throws IOException;                                              // only objects find() resolved
}
```

No generic JSON database or query DSL in v1: plugins do not receive `PersistenceStores`.

### 3. Context scopes and resource ownership

- `RepositoryContext` carries repository configuration and shared services: the trimmed
  `RepositoryDescriptor`, the portable `RepositoryPolicy` and host-service lookup. It does not
  expose `BlobStorage`: format plugins perform artifact operations through the host services, and
  direct blob access is reserved for host adapters behind the storage ports — an architectural
  ownership rule, not a sandbox claim for trusted JARs. The host keeps transactions, blob
  references, repository policies and reclamation on every artifact path, so there is no second
  route around those responsibilities. Request identity (caller, client address, public base URL)
  is resolved by the host from the context and never crosses the plugin boundary.
- Handlers are stateless and thread-safe; one instance serves concurrent requests.
- Stream ownership: a handler that declares `streamsRequestBody()` receives the unbuffered client
  stream and must consume or close it; otherwise the runtime buffers the body. A `StreamingBody`
  response is written and closed by the runtime.
- Lifecycle: plugins are initialised at startup and released at shutdown. A configuration change
  recreates the instance or requires a restart; there is no hot reload.

### 4. Common policies enforced by the host

Plugins declare routes (format, repository kind, method, path pattern). Requests keep going through
the existing pipeline before the plugin is called: authentication, authorization (including
format-specific checks such as the Git LFS Batch authorization in the security filter), path
validation, repository policies and outbound-access controls. There are no arbitrary filter or
execution-stage extensions in v1.

### 5. Reuse the multi-replica infrastructure

Plugin state that must be shared lives behind host interfaces (Git LFS upload leases and quotas stay
in the host service), uses the unified cache module and the existing coordination for background
work. Plugin instances must be reconstructible from configuration. There is no plugin-specific
locking, scheduling or event system.

## Surrounding platform

- **Configuration and UI**: plugins declare supported capabilities and unsupported ones are disabled
  explicitly. Browse, search and UI upload integration follow incrementally; no generic dynamic-form
  platform in v1.
- **Versioning and packaging**: `apiVersion` in the descriptor must match the runtime exactly.
  External JARs are loaded at startup only, from `kkrepo.plugins.directory` when
  `kkrepo.plugins.enabled` is set, after signature verification: full PKIX chain against
  `kkrepo.plugins.truststore`, pinned leaf certificate, single trusted signer, child-first
  classloader with `plugin-api` and `core` parent-provided. No hot loading, online unloading,
  inter-plugin dependencies or automatic replacement of built-in implementations.
- **Trust model**: a signed JAR is trusted code with full JVM access. Untrusted code belongs out of
  process, following the `scanner-adapter` pattern.

## Validation: Git LFS end to end

Git LFS is the one complete format of v1:

- `plugin-gitlfs` owns the whole HTTP surface of hosted Git LFS repositories: routes (GET, HEAD,
  POST, PUT, DELETE), path and JSON parsing, the Batch response shape, the error envelope, and
  conditional and range semantics. The former built-in handler is removed; the plugin is a built-in
  registered through the SPI.
- The host keeps per-object permissions, upload leases and quotas, verified blob writes, publication
  transactions, audit, download policy and blob references behind `GitLfsHostOperations`.
- Tests cover repository creation (through `RepositoryService` in the running application),
  publication (Batch upload, streamed PUT, verify), reads (Batch
  download, GET, Range, conditional 304, HEAD), deletion (405 on the protocol, administration API
  for removal) and permission checks (401 with `LFS-Authenticate`, read-only upload denied), through
  the real routing path and the running application. An ArchUnit rule keeps `plugin.gitlfs` and
  `protocol.gitlfs` free of Spring, servlet, server, persistence and loader dependencies.
- Storage: built-in providers and plugin providers share one registry; tests register a plugin
  provider for a new type and reject one that duplicates a built-in type.

## Module graph (v1)

```
core             domain and basic ports (BlobStorage, BlobStoreProvider, RepositoryType)
plugin-api       plugin SPI, neutral request/response, FormatId, transport and host-service ports
plugin-loader    ServiceLoader discovery of built-ins, signed JAR loading and verification
server           Spring Boot runtime: security, routing, dispatcher, registries, host services
storage-*        built-in BlobStoreProvider implementations
protocol-gitlfs  Git LFS protocol model and the GitLfsHostOperations port
plugin-gitlfs    Git LFS protocol handler (built-in plugin)
```

Rules: `core`, `plugin-api`, `protocol-gitlfs` and `plugin-gitlfs` do not depend on Spring, servlet
or JDBC; plugins never depend on the server or the loader.

## Testing and enforcement

- Loader: signed JAR accepted; unsigned, wrong signer, tampered and incompatible API version
  rejected; duplicate id, format, transport, blob store type and route rejected.
- Dispatcher: neutral request/response adaptation, streamed request and response bodies.
- Format: the Git LFS suites above.
- ArchUnit: `plugin-api` free of Spring, servlet, JDBC, JPA, Quartz, the server and the loader; the
  Git LFS rule above.
- Native image: classpath built-ins discovered through `ServiceLoader` are registered in
  `PluginRuntimeHints`; dynamic JAR loading is a JVM feature.

## Deferred

Kept out of v1 until the Java extension contracts are proven; each can reuse the same host
interfaces later:

- JSR-223 scripts, script repository handlers, scripted cleanup rules, plugin maintenance tasks and
  event subscriptions;
- extraction of further formats (the Helm upload, OHPM write and catch-all routes were prototyped
  and are left to follow-up PRs, one format at a time);
- storage adapters shipped as plugins that replace built-in implementations;
- a generic plugin metadata store (`RepositoryMetadataStore`) and plugin-provided migrations;
- adopting `RemoteTransportProvider` in the proxy services (the port exists; migrating
  `HttpRemoteFetcher` and a first proxy service is the next transport step);
- hot loading, unloading, inter-plugin dependencies, a plugin certification framework.

## Risks and open questions

1. **Format enum**: `FormatId` exists at the routing boundary; the 891 `RepositoryFormat`
   references and persisted rows migrate in batches with a compatibility mapping.
2. **Handler migration**: built-in handlers keep the servlet-based `LegacyRepositoryProtocolHandler`
   until each format is moved, one format per PR.
3. **Classloader leaks**: startup-only loading avoids them in v1.
4. **API versioning**: exact `apiVersion` match in v1; a compatibility window can come with the
   first external consumers.
5. **Native image**: external plugins are JVM-only; native distributions use the classpath
   built-ins.

## Fork status: wider PoC on `integration/all-prs`

This fork ships the wider proof of concept recorded below rather than the narrowed v1 of #508: the
`script-host`, `plugin-helm`, `plugin-ohpm`, `plugin-builtin` and `plugin-storage-*` modules are
present, Git LFS goes through `GitLfsWriteOperations`, and several items listed under
[Deferred](#deferred) (scripts, cleanup rules, maintenance tasks, storage plugins that take over a
built-in type) are implemented. The #508 identifiers used in the v1 sections above
(`GitLfsHostOperations`, `PluginLoader.loadBuiltins`, `streamsRequestBody()`) are not in this tree.
The subsections below keep the original proposal (2026-11-11) and its PoC status.

### Original goals

1. The runtime depends only on ports, never on concrete adapters.
2. A repository format can be added by dropping a JAR (or a script) into `plugins/`, without
   changing the server source.
3. A network transport (HTTP client, proxy, mTLS, custom protocol) can be replaced the same way.
4. A storage backend can be shipped as a plugin, using the existing `BlobStoreProvider` port.
5. JSR-223 scripts can implement repository handlers, request/response filters, cleanup rules and
   scheduled maintenance tasks.
6. Every plugin JAR is signed and verified before any class is loaded.
7. Existing built-in formats and storage backends keep working during the migration.

### Original non-goals

- A general-purpose application server or arbitrary code hot-swapping.
- Running untrusted native code in-process with a JVM sandbox as the only boundary.
- Plugin-provided database schemas in the first version.
- Changing the database schema for existing built-in formats.

### Additional coupling points (original proposal)

| Coupling | Location | Consequence |
| --- | --- | --- |
| Direct storage imports | `BlobStorageRegistry` legacy constructors, `server/pom.xml` | The storage SPI exists, but the runtime still compiles against the adapters. |
| ArchUnit closes the door | `RepositoryRoutingArchitectureTest.routeHandlersStayInsideTheRoutingLayer` | Handlers outside `server.routing` are rejected. |

### Target module graph (original proposal)

```
core                 domain + basic ports (BlobStorage, BlobStoreProvider, RepositoryType)
plugin-api           plugin SPI, neutral request/response, FormatId, RemoteFetcher
runtime (server)     Spring Boot, web, security, dispatcher, plugin loader, registries
storage-file         BlobStoreProvider
storage-s3           BlobStoreProvider
storage-azure        BlobStoreProvider
remote-http          RemoteTransportProvider (HttpRemoteFetcher becomes an adapter)
protocol-*           protocol libraries; may become format plugins
script-host          JSR-223 ScriptEngine host
dist                 assembly: runtime + selected plugins
```

Rules:

- `core` and `plugin-api` must not depend on Spring, servlet, JDBC or any adapter.
- `runtime` depends on `core` and `plugin-api`; it must not compile against adapter modules.
- Adapters depend on `plugin-api` and `core`; they never depend on `runtime`.
- The distribution assembles the runtime and the selected adapters/plugins.

### Ports (original proposal)

#### Format identity

Replace the closed enum at the routing boundary with an open identifier. Keep the enum for
built-in code until the migration is complete.

```java
public record FormatId(String value) {
    public static FormatId of(RepositoryFormat builtin) {
        return new FormatId(builtin.id());
    }
}
```

`RepositoryProtocolRoute` and the dispatcher key routes by `FormatId`. Built-in handlers use
`FormatId.of(RepositoryFormat.ALPINE)`; a plugin uses `new FormatId("my-format")`. The admin UI
and persistence layer accept the string id; a compatibility mapping keeps existing rows working.

#### Repository format provider

Model it on `BlobStoreProvider`: a small, stateless factory with a descriptor.

```java
public interface RepositoryFormatProvider {
    FormatId id();
    RepositoryFormatDescriptor descriptor();
    Collection<RepositoryProtocolHandler> handlers(RepositoryContext context);
}
```

`RepositoryFormatDescriptor` carries the display name, supported repository types, default
configuration schema, capability flags and documentation link. The runtime rejects duplicate
format ids at startup.

#### Neutral repository handler

```java
public interface RepositoryProtocolHandler {
    Collection<RepositoryProtocolRoute> routes();
    RepositoryResponse handle(RepositoryRequest request) throws IOException;
}
```

`RepositoryRequest` contains only portable data:

- `RepositoryDescriptor repository`
- `FormatId format`
- `String path`
- `String method`
- `Map<String, List<String>> headers`
- `InputStream body`
- optional multipart part abstraction
- `Map<String, Object> attributes`

`RepositoryResponse` contains a status code, headers and a body (`byte[]`, `InputStream` or
`Resource`). The runtime adapts it to `ResponseEntity`. No Spring or servlet type crosses the
port.

#### Repository context

The handler receives the ports it is allowed to use, not the whole server:

```java
public interface RepositoryContext {
    RepositoryDescriptor repository();
    FormatId format();
    RepositoryMetadataStore metadata();
    BlobStorage blobs();
    RemoteFetcher remote();
    SecurityContext security();
    Metrics metrics();
    ObjectMapper json();
}
```

`RepositoryDescriptor` is a trimmed, immutable configuration record. `RepositoryRuntime` stays
in the runtime as an adapter for legacy code and is gradually replaced by the descriptor.

#### Network transport provider

```java
public interface RemoteTransportProvider {
    String type();                       // "http", "http-proxy", "custom"
    RemoteFetcher create(RemoteTransportConfig config);
    ConfigSchema configSchema();
    TransportCapabilities capabilities(); // redirects, mTLS, NTLM, streaming, ...
}
```

```java
public interface RemoteFetcher {
    RemoteResponse fetch(RemoteRequest request) throws IOException;
    <T> T fetchWithBodyRetry(RemoteRequest request, ResultHandler<T> handler) throws IOException;
}
```

`RemoteRequest`/`RemoteResponse` are portable records (URL, method, headers, body, timeout,
status, response headers, body stream). `HttpRemoteFetcher` becomes the `http` provider. The
first migration target is a single proxy service (for example WinGet); the rest follow.

#### Storage provider

The existing `BlobStoreProvider` is already the target shape. Remaining work:

- remove the legacy factory constructors from `BlobStorageRegistry`;
- remove `storage-*` from the `server` compile dependencies and add them to `dist`;
- expose `BlobStoreProvider` through the plugin context;
- let the admin UI read the provider's config schema instead of hard-coded store types.

#### Repository metadata

Third-party plugins must not receive `PersistenceStores`. Provide a namespaced, generic store:

```java
public interface RepositoryMetadataStore {
    Optional<Document> get(String namespace, String key);
    void put(String namespace, String key, Document value);
    void delete(String namespace, String key);
    List<Document> query(String namespace, Query query);
}
```

Built-in formats keep their optimized tables and DAOs. Plugin data lives in a generic table such
as `plugin_metadata(repository_id, namespace, key, json, version)`. Plugin-provided SQL migrations
are out of scope for v1; they can be added later with a namespaced history table.

### Plugin SPI (original proposal)

```java
public interface KkRepoPlugin {
    PluginDescriptor descriptor();
    void contribute(PluginContext context);
}

public interface PluginContext {
    void registerRemoteTransport(RemoteTransportProvider provider);
    void registerRepositoryFormat(RepositoryFormatProvider provider);
    void registerRepositoryProtocolHandler(RepositoryProtocolHandler handler);
    void registerBlobStoreProvider(BlobStoreProvider provider);
    void registerCleanupRule(CleanupRule rule);
    void registerMaintenanceTask(MaintenanceTask task);
}
```

Descriptor:

```json
{
  "id": "repository-raw",
  "version": "1.0.0",
  "apiVersion": "1.0",
  "capabilities": ["repository.format"],
  "mainClass": "com.example.raw.RawPlugin"
}
```

Packaging:

```
plugins/repository-raw-1.0.0.jar
  META-INF/kkrepo-plugin.json
  META-INF/services/com.github.klboke.kkrepo.plugin.KkRepoPlugin
```

Discovery uses `ServiceLoader`, already used by `PersistenceStoreFactories` and
`DatabaseDialects`. A plugin does not need Spring. If it wants Spring-managed collaborators, it
registers beans through `PluginContext`; the runtime owns their lifecycle.

Loader rules:

- scan `plugins/*.jar` (and an optional allowlist);
- create an isolated `URLClassLoader` with `plugin-api`, `core` and the JDK parent-first;
- child-first for the plugin's own packages;
- validate `apiVersion`, duplicate ids, duplicate routes and missing capabilities before startup;
- fail fast with a clear message; never partially register a plugin.

Trust model: a JAR is trusted code with full JVM access. For untrusted code, use the
`scanner-adapter` pattern: a separate process with a narrow HTTP/gRPC contract, not a classloader.

### JSR-223 scripts

Scripts are modules described by a `module.json` next to the script:

```json
{
  "id": "raw-policy",
  "language": "js",
  "entrypoint": "handler.js",
  "capabilities": ["repository.handler", "cleanup.rule", "maintenance.task"],
  "routes": [
    {"format": "raw", "type": "HOSTED", "method": "GET", "pathPattern": "**", "order": 100}
  ]
}
```

The server scans `kkrepo.scripts.directory` (default `scripts`) when `kkrepo.scripts.enabled=true`.
`language` defaults to `kkrepo.scripts.language` (`js`). Descriptor fields are strict: an unknown
capability, a missing entrypoint, a path escape or a duplicate module id fails startup.

Recommended contract: JSON in / JSON out, so it is portable across engines.

```js
function candidates(requestJson) { return JSON.stringify([/* cleanup candidates */]); }
function run(requestJson) { return JSON.stringify({proposed: 0, deleted: 0, messages: []}); }
function handle(requestJson) {
  return JSON.stringify({
    status: 200,
    headers: {"Content-Type": ["application/json"]},
    body: "..." // base64-encoded byte[]
  });
}
```

`ScriptMaintenanceHost` loads the engine with `ScriptEngineManager` and wraps the script in a
`CleanupRule`, `MaintenanceTask` or `RepositoryProtocolHandler`. `Invocable.getInterface` is a
secondary option for Groovy/JavaScript modules that prefer typed interfaces.

Security and operations:

- GraalJS is the default: `HostAccess.EXPLICIT`, class lookup allowlist, no host filesystem or
  sockets unless the descriptor requests the capability and the runtime grants it.
- Groovy is allowed for trusted scripts; its sandbox is not a security boundary.
- Jython is not recommended (Python 2, stale).
- Scripts are not a security boundary. For untrusted code, run the script in a separate process
  with a capability-scoped API (the `scanner-adapter` model).
- Timeouts and response-size limits are mandatory; one script cannot block a request thread
  indefinitely.
- Hot reload: watch the file, build a new engine version, swap atomically and drain in-flight
  requests. Startup-only loading is the safe default.

Scripts are appropriate for repository handlers, policy decisions and request/response filters.
They are not appropriate for blob streaming, multipart uploads or high-throughput data paths;
those stay in JAR adapters.

### Scripts for maintenance and cleanup

Scripts are also a first-class way to express scheduled maintenance and repository hygiene. The
runtime exposes two contracts, in increasing order of privilege.

#### Cleanup rule: read-only candidate selection

```java
public interface CleanupRule {
    String id();
    List<CleanupCandidate> candidates(CleanupContext context);
}
```

The script proposes candidates (repository, path, reason, age, size) and never deletes anything.
The existing `CleanupExecutionService` keeps ownership of locking, policy checks, audit and
deletion. This is the default and recommended mode: a bug in the script can propose bad
candidates, but cannot destroy data.

Descriptor:

```json
{
  "id": "old-snapshots",
  "capabilities": ["cleanup.candidates"],
  "schedule": "0 0 3 * * ?"
}
```

Portable script contract (JSON in / JSON out):

```js
function candidates(context) {
  return context.repositories
    .filter(repo => repo.format === "maven2")
    .flatMap(repo => context.assets(repo, { pathPrefix: "snapshots/", olderThanDays: 30 }))
    .map(asset => ({
      repository: asset.repository,
      path: asset.path,
      reason: "stale snapshot"
    }));
}
```

#### Maintenance task: scoped mutations

```java
public interface MaintenanceTask {
    String id();
    MaintenanceResult run(MaintenanceContext context);
}
```

`MaintenanceContext` exposes only the capabilities declared by the descriptor:
`repositories.read`, `metadata.read`, `metadata.write`, `blobs.read`, `blobs.delete`,
`cleanup.candidates`, `audit.write`. It also exposes `dryRun`, `maxDeletions`, `maxBytes`,
`deadline`, `logger` and `metrics`.

Safety rules:

- **dry-run by default**; a destructive run requires the `maintenance.execute` capability and an
  explicit confirmation in the admin UI or CLI;
- **bounded**: maximum deletions, maximum bytes, timeout and per-run quotas;
- **audited**: every proposed or deleted subject is written to the audit log with script id,
  version and run id;
- **idempotent**: a run can be retried after a crash without deleting twice; use the metadata
  store for checkpoints and cursors;
- **policy-aware**: scripts cannot bypass `CleanupPolicyCapabilities`; if a format is not
  cleanable, the runtime refuses the candidate;
- **scoped**: no raw JDBC, no arbitrary filesystem or network access; only the facades granted by
  the descriptor;
- **untrusted**: run in a separate process (the `scanner-adapter` model) with a narrow HTTP/gRPC
  contract, not in-process JSR-223.

Scheduling uses the existing Quartz infrastructure. A descriptor may declare a cron expression,
a fixed delay, or "manual only". The runtime registers one Quartz job per script and records the
last run, duration, outcome and cursor in the metadata store.

Example maintenance scripts: stale snapshot cleanup, orphan blob detection, empty repository
cleanup, proxy cache expiry, retention by age/size/count, duplicate asset detection and metadata
rebuild triggers.

### Pluginized extension points

| Extension point | Port | Runtime integration |
| --- | --- | --- |
| Repository transport | `RemoteTransportProvider` | Indexed by type in `PluginRuntime` |
| Repository format metadata | `RepositoryFormatProvider` | Indexed by `FormatId` |
| Repository HTTP handlers | `RepositoryProtocolHandler` | Adapted to the server routing pipeline |
| Storage backend | `BlobStoreProvider` | Merged into `BlobStorageRegistry`; plugin providers win over a built-in provider of the same type |
| Cleanup policy | `CleanupRule` | Merged into `CleanupRuleCandidateService`, runtime owns deletion |
| Scheduled maintenance | `MaintenanceTask` | Registered in `MaintenanceTaskRegistry` and Quartz |

The server's domain model, persistence, security, session handling and core format services remain
in the server modules. They are not extension points and making them dynamic would weaken the
transaction, locking and security boundaries.

### PoC status (2026-11-12)

The first slice is implemented on `feat/plugin-api`:

- `plugin-api`: `KkRepoPlugin`, `PluginContext`, `PluginDescriptor`, `FormatId`,
  `RepositoryFormatProvider`, `RemoteTransportProvider`, `RemoteFetcher`, portable
  `RemoteRequest`/`RemoteResponse`, neutral `RepositoryProtocolHandler`, `RepositoryContext`,
  `PluginHostService`, `StreamingBody`, `CleanupRule`, `MaintenanceTask` and a
  `BlobStoreProvider` registration port.
- `plugin-loader`: signed JAR verification against a PKCS12 truststore, single trusted signer,
  certificate validity, child-first classloader, API version check and duplicate plugin id check.
- `PluginRuntime`: optional Spring wiring (`kkrepo.plugins.enabled`), disabled by default. It
  indexes remote transports, formats, protocol handlers, storage providers, cleanup rules and
  maintenance tasks.
- `BlobStorageRegistry`, `CleanupRuleCandidateService` and `MaintenanceTaskRegistry` merge
  plugin-contributed ports with the built-in Spring beans. External signed JARs can therefore add a
  storage backend, a read-only cleanup rule or a scheduled maintenance task without changing the
  server.
- `plugin-helm` extracts the Helm chart upload route. It receives a narrow `RepositoryContext`
  with the host `HelmChartUploader` service; chart parsing, asset writes, index updates and audit
  stay inside the server transaction boundary.
- `plugin-ohpm` extracts the OHPM write routes (POST/PUT/DELETE). It delegates to a host
  `OhpmWriteOperations` service; authentication, leases, policies, transactions and audit stay in
  the server. Streaming GET/HEAD reads remain in the built-in handler.
- `plugin-gitlfs` extracts the Git LFS batch, verify and object upload routes (POST/PUT). It uses a
  narrow host `GitLfsWriteOperations` service; metadata, leases, policies, transactions and audit
  stay in the server. Streaming downloads stay in the focused built-in handler.
- `plugin-builtin` extracts the final catch-all route for every built-in format, repository kind and
  method. It registers at order `999`, below focused handlers, and delegates through a
  `BuiltinProtocolOperations` host service. The plugin declares `usesRawRequest()` so the dispatcher
  does not buffer uploads or multipart bodies; `RepositoryResponse` now carries a `StreamingBody`,
  keeping downloads streamed end to end. The existing built-in handler remains the host
  implementation and the fallback when the plugin is not installed.
- `RepositoryContext` now exposes a portable `RepositoryPolicy` (write/version/layout) and a narrow
  host-service lookup. The opaque host request is reserved for host adapters.
- The `native` build profile keeps GraalJS/Truffle off the native classpath to keep the image
  buildable. JSR-223 scripts remain a JVM feature; run them out-of-process when native packaging is
  required. Spring AOT and GraalVM Native Image both pass on the final extraction HEAD.
- `plugin-storage-file`, `plugin-storage-s3` and `plugin-storage-azure` extract the three built-in
  storage backends into optional signed JARs. The JARs shade the matching `storage-*` classes, so
  they do not rely on the server's storage module classpath; `core` and `plugin-api` remain
  parent-provided. Installing one selects the plugin provider over the built-in provider of the same
  type without changing repository rows.
- `script-host`: JSR-223 host for cleanup rules, maintenance tasks and neutral repository handlers;
  GraalJS integration tests pass with real JavaScript scripts.
- `ScriptRegistry` loads `module.json` modules from `kkrepo.scripts.directory` when
  `kkrepo.scripts.enabled=true` and contributes cleanup rules, maintenance tasks and repository
  handlers to the existing services.
- Tests: signed JAR accepted; unsigned, wrong signer, tampered and incompatible API version
  rejected; cleanup and maintenance contracts executed through GraalJS.
- `CleanupRule` is wired into `CleanupRunService`: script candidates are resolved to standalone
  asset subjects and still pass through the existing locks, policy, protection, usage and deletion
  checks.
- `MaintenanceTask` has a Quartz job, registry and runner with dry-run default, deletion quota and
  security audit.
- Signed JAR verification now validates the full PKIX chain against the truststore and pins the
  leaf certificate.
- The neutral `RepositoryProtocolHandler` (`RepositoryRequest`/`RepositoryResponse`,
  `RepositoryDescriptor`, `FormatId`) lives in `plugin-api`. `PluginProtocolDispatcher` adapts it to
  the existing servlet routing pipeline, so repository resolution, routing policy, path
  normalization and route precedence stay in the server. Built-in handlers use the renamed
  `LegacyRepositoryProtocolHandler` during the migration. Handlers that declare
  `usesRawRequest()` keep uploads on the original servlet stream, and `RepositoryResponse` can carry
  a `StreamingBody` for downloads.
- ArchUnit enforces that `plugin-api` does not depend on Spring, Servlet, JDBC, JPA, Quartz, the
  server or the loader.
- Script repository handlers currently target the built-in `RepositoryFormat` values because the
  repository record still uses that enum. Open `FormatId` routing requires the metadata/schema
  migration described in phase 1.
- All built-in repository routes are now plugin-owned: Helm, OHPM, GitLFS and the final catch-all.
  The server still hosts the transactional format services behind narrow host ports; only routing
  and request/response adaptation moved. Dynamic plugin JAR loading is JVM-only (native hints keep
  the runtime buildable).

### Migration plan

| Phase | Work | Exit criterion |
| --- | --- | --- |
| 0 | This design document; agree on trust model, schema strategy, `FormatId` approach | Review accepted |
| 1 | Add `plugin-api`; move neutral `RepositoryProtocolHandler`, `RepositoryRequest/Response`, `FormatId`; adapt the runtime | Built-in handlers compile through the new port; no behavior change |
| 2 | Add `RemoteTransportProvider`; make `HttpRemoteFetcher` an adapter; migrate one proxy service | One service uses `RemoteFetcher`; existing tests pass |
| 3 | Add `PluginLoader`; extract one simple format (RAW or WINGET) as a plugin JAR | Plugin loaded from `plugins/`; route served; ArchUnit updated |
| 4 | Add `script-host`; sample repository handler; trust model and limits | Script serves a test route; sandbox tests pass |
| 4b | Add `CleanupRule` and `MaintenanceTask` script contracts; Quartz scheduling; dry-run, quotas and audit | A script proposes and executes a bounded cleanup on a test repository |
| 5 | Migrate remaining formats and storage modules; remove `server` compile deps; add `dist` | `server` has no adapter dependencies; Enforcer/ArchUnit green |
| 6 | Persistence plugin SPI (`RepositoryMetadataStore`); optional plugin migrations | A plugin stores and queries its own documents without JDBC |

Each phase is a separate PR. Do not combine the enum migration, the handler port and the plugin
loader in one change.

### Testing and enforcement (original proposal)

- Port TCKs: `RepositoryFormatProvider`, `RemoteTransportProvider`, `RepositoryProtocolHandler`,
  `KkRepoPlugin`, `RepositoryMetadataStore`.
- Loader tests: duplicate id, API version mismatch, missing main class, duplicate route, isolated
  classloader, plugin unload.
- Script tests: JSON contract, timeout, denied capability, hot reload, engine missing.
- Maintenance tests: candidate selection, dry-run, maximum deletions/bytes, audit entries,
  idempotent retry and policy refusal.
- ArchUnit:
  - `plugin-api` has no Spring/servlet/JDBC dependencies;
  - `runtime` does not depend on adapter packages;
  - `core` has no Spring;
  - no adapter depends on `runtime`.
- Maven Enforcer `bannedDependencies` in `server` after the migration.
- Native image: document that dynamic JAR loading is JVM-only, or provide a fixed plugin list and
  GraalVM hints. Do not promise native-image support for arbitrary plugins.

### Risks and open questions (original proposal)

1. **Trust model**: are third-party JARs trusted? If not, the plugin API must be process-isolated
   from day one.
2. **Schema**: generic `plugin_metadata` vs plugin-provided Flyway migrations. Recommendation:
   generic store in v1.
3. **Format enum**: introduce `FormatId` at the routing boundary first, then migrate the 891
   references in batches. Keep a compatibility mapping for persisted rows.
4. **Handler API**: replacing `ResponseEntity` with a neutral response is a breaking change for
   built-in handlers; do it behind an adapter and migrate one handler at a time.
5. **Classloader leaks**: startup-only loading in v1; hot reload only for scripts, with a clear
   lifecycle and leak tests.
6. **Native image**: dynamic plugins conflict with GraalVM native image. Decide whether plugins
   are JVM-only or whether the distribution builds a fixed plugin set.
7. **API versioning**: semantic version for `plugin-api`; `apiVersion` in the descriptor; support
   N-1 during the migration window.
8. **Destructive maintenance scripts**: a script granted `blobs.delete` can remove data. Keep
   dry-run by default, bounded quotas, policy checks, audit and process isolation for untrusted
   scripts.

## References

- `core/src/main/java/com/github/klboke/kkrepo/core/blobstore/BlobStoreProvider.java`
- `core/src/main/java/com/github/klboke/kkrepo/core/blobstore/BlobStoreProviders.java`
- `server/src/main/java/com/github/klboke/kkrepo/server/maven/BlobStorageRegistry.java`
- `server/src/main/java/com/github/klboke/kkrepo/server/maven/HttpRemoteFetcher.java`
- `persistence-jdbc/src/main/java/com/github/klboke/kkrepo/persistence/jdbc/api/PersistenceStoreFactories.java`
- `scanner-adapter/` (out-of-process adapter pattern)
- #508 (implementation) and the review of this ADR
