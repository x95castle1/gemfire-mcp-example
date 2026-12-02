# Issues found while building a GemFire MCP lab

Found between 2026-11-23 and 2026-11-25 while building a Docker Compose lab around the GemFire MCP Server 1.0: failure scenarios, observability, and security. The GemFire issues were checked against the [GemFire 10.3.5 release notes](https://techdocs.broadcom.com/us/en/vmware-tanzu/data-solutions/tanzu-gemfire/10-3/gf/release_notes.html) on 2026-12-02; none is listed as fixed there.

Each issue has the versions, steps to reproduce, what we expected, what happened, the evidence (log lines and tool output copied verbatim), the workaround we used, and how sure we are. Security findings are reported separately.

| ID | Product | Issue | Type | Confidence |
|---|---|---|---|---|
| **GemFire** | | | | |
| GF-1 | GemFire 10.3.4 | After an auto-reconnect, the Management REST API reports the member's `status` as `"starting"` permanently | Bug | High: seen on 3 servers; GemFire's own `memberReadiness` stat says the member is ready |
| GF-2 | GemFire 10.3.4 | `No host/bind address specified: Using localhost` logged twice on every Management REST request about a member: 47% of each server's log | Bug / noise | High: measured, and the workaround removed it |
| GF-3 | GemFire 10.3.4 | Deprecated API calls are logged at ERROR, with a full stack trace | Bug / noise | High: every client startup |
| GF-4 | GemFire 10.3.4 | After a locator's `security-manager` is removed, the cluster configuration keeps it: servers inherit it and fail to start | Question / docs | High: reproduced both ways |
| GF-5 | GemFire 10.3.4 | A locator reconnecting after a quorum loss gives no sign that it needs an operator | Docs / logging | High (observed); the behaviour itself matches the docs |
| **Spring for GemFire** | | | | |
| SGF-1 | Spring for GemFire 2.0.1 | `ClientCacheFactoryBean.configurePool` calls 3 pool APIs that GemFire 10.3 deprecates, at every startup, whether or not they're configured | Bug | High: every startup |
| **GemFire MCP Server** | | | | |
| MCP-1 | GemFire MCP Server 1.0.0 | `get_membership_timeline` moves a real crash back in time into an earlier quorum-loss event, reports departures for members that never left, and reports a stale message about a member's old incarnation as new | Bug | High: reproduced on demand, before/after captured |
| MCP-2 | GemFire MCP Server 1.0.0 | `assess_cluster_health` returns UNKNOWN for stats-based checks while the Management REST API is down, though the telemetry store has the data | Enhancement | High (observed) |
| MCP-3 | GemFire MCP Server 1.0.0 | `membership_events` keeps the overall status CRITICAL for 15 minutes after a full recovery, with no sign the event is over | Enhancement | High (observed); likely by design |
| MCP-4 | GemFire MCP Server 1.0.0 + telemetry forwarder 1.0.0 | No metrics endpoint on either component | Enhancement | High (observed) |
| MCP-5 | GemFire MCP Server 1.0.0 | The audit log has no MCP method or tool name for successful calls | Enhancement | High (observed) |
| MCP-6 | GemFire MCP Server 1.0.0 | No unauthenticated health endpoint, so container probes are audited as failed logins | Enhancement | High (observed) |

## Environment

| Component | Version / setting |
|---|---|
| GemFire | `gemfire/gemfire:10.3.4-jdk17` Docker image, G1 GC; 1 locator + 3 servers in Docker Compose (Docker Desktop on macOS) |
| Membership settings | defaults: `member-timeout=5000`, `enable-network-partition-detection=true`, `disable-auto-reconnect=false`, `max-wait-time-reconnect=60000`, `max-num-reconnect-tries=3` |
| Regions | `Customers` PARTITION_REDUNDANT, `Orders` PARTITION_REDUNDANT_PERSISTENT, `Sessions` PARTITION, `Products` REPLICATE |
| Security (GF-4 only) | `security-manager=org.apache.geode.examples.security.ExampleSecurityManager` with `security.json`; cluster configuration on |
| GemFire MCP Server | `gemfire-mcp-server-1.0.0.jar` on Eclipse Temurin 21; `GF_MCP_GEMFIRE_URL` → locator Management REST. Basic auth, or OAuth with RBAC (Keycloak 26.8.2) where noted |
| Telemetry forwarder | `gemfire-telemetry-forwarder-1.0.0`, 10 s interval, S3 store (SeaweedFS 4.55) |
| Client | Spring Boot 4.1.1, `com.vmware.gemfire:spring-boot-4.1-gemfire-10.3:2.0.1` (pulls in `spring-data-4.1-gemfire-10.3-2.0.1`), `gemfire-core:10.3.4` |

---

# GemFire

## GF-1. Member `status` stays `"starting"` after an auto-reconnect

**Product:** GemFire 10.3.4, Management REST API (`GET /management/v1/members/{id}`). The GemFire MCP Server's `list_members` passes it on as-is.

**Steps to reproduce**
1. Healthy cluster, defaults (`disable-auto-reconnect=false`).
2. Freeze a server long enough to be removed: `docker pause server-1`, wait ~30 s, `docker unpause server-1`. (Also reproduced by cutting a server off the network for ~45 s and reconnecting it.)
3. The server gets a `ForcedDisconnectException`, waits `max-wait-time-reconnect` (60 s), reconnects, and logs `Reconnect completed.`
4. `GET /management/v1/members/server-1`.

**Expected:** `"status":"online"` once the reconnect has finished.

**Actual:** `"status":"starting"` **permanently**. server-3 stayed `starting` for ~15 minutes, through two locator restarts, until we tore the lab down. We saw it on 3 different servers: server-1 after a pause, server-3 after a network isolation, and server-2 after a pause on a freshly started cluster, even though the member is fully working:
```json
{"status":"starting",
 "cacheServerInfo":[{"maxConnections":1200,"maxThreads":0,"port":40404,"running":true}],
 "hostedRegions":["Orders","Products","Customers","Sessions"],
 "clientCount":10}
```
Server log at the end of the reconnect:
```
[info 2026/11/24 18:49:49.976 GMT server-1 <ReconnectThread> tid=0x20a] Cache server connection listener bound to address server-1-0.0.0.0/0.0.0.0:40404 with backlog 1280.
[info 2026/11/24 18:50:04.983 GMT server-1 <ReconnectThread> tid=0x20a] Reconnect completed.
```
`list_members` via the GemFire MCP Server, at the same time:
```json
[{"name":"server-1","status":"starting"},{"name":"server-2","status":"online"},{"name":"server-3","status":"online"}]
```

**GemFire contradicts itself.** Reproduced again on 2026-12-02 (server-3 cut off the network for 60 s, then reconnected). At 14:28:32 UTC, after the reconnect and a locator restart, the same member at the same moment:
```
GET /management/v1/members/server-3          → {"status":"starting"}
server-3's own /metrics/ (10.3's new stat)   → gemfire_memberReadiness{...,member="server-3(server-3:1)<v3>:42587"} 1.0
```
The 10.3 release notes describe `memberReadiness` as 0 "during startup or auto-reconnect, before required services are up" and 1 when the member "has successfully started and is ready". So the stat knows the reconnect finished; the REST `status` doesn't.

A restarted (not reconnected) member goes back to `online`. Only the auto-reconnect path leaves it at `starting`.

**Impact**
- Any health check or automation that waits for `online` treats a healthy member as down forever. Our Docker healthcheck did exactly that until we changed it.
- MCP clients and AI assistants are told the member is still starting.

**Workaround:** check `cacheServerInfo[].running == true` instead of `status == "online"`.

---

## GF-2. `No host/bind address specified: Using localhost` fills the server logs

**Product:** GemFire 10.3.4 (`org.apache.geode.metrics.PublishingService`)

**Steps to reproduce:** start a server without `http-service-bind-address`. Call the locator's Management REST API about that member repeatedly, e.g. `GET /management/v1/members/server-1` every 5 s (a typical container healthcheck).

**Actual:** two INFO lines per request in the **server's** log:
```
[info 2026/11/24 20:05:08.114 GMT server-2 <P2P message reader for locator(locator:1:locator)<ec><v0>:54338 unshared ordered sender uid=8 ...> tid=0x96] No host/bind address specified: Using localhost server-2
[info 2026/11/24 20:05:08.114 GMT server-2 <P2P message reader for locator(locator:1:locator)<ec><v0>:54338 unshared ordered sender uid=8 ...> tid=0x96] No host/bind address specified: Using localhost server-2
```
Measured: **1,138 of 2,401 lines (47%)** of server-2's log, and 24 lines a minute per server with a 5 s healthcheck. The same message comes from `PublishingService.getHostname()`, which builds the member's metrics URL. It apparently runs on every member-info request, even when `gemfire.prometheus.metrics.emission` is `None`.

We measured only the per-member endpoint. The GemFire MCP Server reads the list endpoint (`GET /management/v1/members`), which returns the same per-member information, so it very likely triggers the message for every member on every call; we didn't measure that.

**Expected:** log it once at startup (or at DEBUG), not on every request.

**Impact:** half of each server's log is noise. These are the logs operators read, and the logs the GemFire MCP Server's `search_logs` searches, with a 500-event cap per call.

**Workaround:** set `--http-service-bind-address=<host>` on each server. The count went from 24 lines a minute to **0**.

---

## GF-3. Deprecated API calls are logged at ERROR with a stack trace

**Product:** GemFire 10.3.4 (`gemfire-core`, the client-side deprecation logging in `PoolFactoryImpl`). Seen through Spring for GemFire; the calls themselves are SGF-1.

**Actual:** each call to a deprecated `PoolFactory` method logs an **ERROR** line with a full `DeprecatedException` stack trace:
```
ERROR o.a.g.internal.cache.PoolFactoryImpl : DEPRECATED: Method public abstract org.apache.geode.cache.client.PoolFactory org.apache.geode.cache.client.PoolFactory.setMinConnections(int) is deprecated and will be removed in the next major release.
org.apache.geode.logging.internal.deprecation.DeprecatedException:
	at org.apache.geode.internal.cache.PoolFactoryImpl.setMinConnections(PoolFactoryImpl.java:250) ~[gemfire-core-10.3.4.jar!/:na]
	at org.springframework.data.gemfire.client.ClientCacheFactoryBean.configurePool(ClientCacheFactoryBean.java:289) ~[spring-data-4.1-gemfire-10.3-2.0.1.jar!/:na]
	...
```

**Expected:** a deprecation notice at WARN, without a stack trace (or with it only at DEBUG). Nothing has failed; the call works.

**Impact:** ERROR-level noise in every client's logs. ERROR lines are what an operator, or an AI assistant using `search_logs` with `min_severity: ERROR`, looks at first.

---

## GF-4. Turning security off: the cluster configuration keeps the `security-manager`

**Product:** GemFire 10.3.4 with cluster configuration (`enable-cluster-configuration=true` on the locator, `use-cluster-configuration=true` on servers). Question / docs.

**What we did**
1. Ran the cluster with `security-manager=org.apache.geode.examples.security.ExampleSecurityManager` (plus `security.json` on the classpath) on every member.
2. Stopped every member, then started them all again **without** any security properties and without `security.json`. The locator's `ConfigDiskDir` was kept.

**What happened**
- The locator started unsecured (`/management/v1/ping` answered 200 without credentials).
- Every server exited at startup:
  ```
  [info  ...] The security-manager configuration attribute can not be modified.
  [error ...] org.apache.geode.security.AuthenticationFailedException: ExampleSecurityManager: unable to find json resource "security.json" as specified by [security-json].
  [fatal ...] Server is shutting down due to an exception during startup
  ```
- Deleting `ConfigDiskDir_<locator>` (and recreating the regions) fixed it.

**Questions**
- Is it intended that the cluster configuration keeps `security-manager` once the locator no longer has one? The result is an unsecured locator whose servers are told to be secured.
- If it is, what's the supported way to remove security from a cluster without losing the rest of the cluster configuration? (`gfsh export/import cluster-configuration` with an edited `cluster.properties`?) The security docs could cover "disabling security".

---

## GF-5. A locator reconnecting after a quorum loss gives no sign that it needs an operator

**Product:** GemFire 10.3.4 (membership / locator auto-reconnect). Docs and logging request; the behaviour matches the documentation.

**What we did:** `docker kill server-1 server-2` at the same moment (2 of 3 servers). The locator, as coordinator, lost 25 of 38 weight, declared a network partition, and forced server-3 **and itself** out: split-brain protection, as documented. Then we restarted server-1 and server-2.

**What happened**
- The locator's reconnect waited for a quorum of the **old** view's members, which were dead:
  ```
  [info 2026/11/24 19:04:45.908 GMT locator <Location services restart thread> tid=0xdd] quorum check: timeout waiting for responses.  2 responses received
  [info 2026/11/24 19:04:45.909 GMT locator <Location services restart thread> tid=0xdd] quorum check: contacted 2 processes with 13 member weight units.  Threshold for a quorum is 19
  ```
- While reconnecting it provides no discovery service, so the restarted servers exited at startup:
  ```
  [info 2026/11/24 19:01:05.704 GMT server-1 <main> tid=0x1] Unable to contact locator locator/<unresolved>:10334: java.net.ConnectException: Connection refused
  [fatal 2026/11/24 19:01:05.712 GMT server-1 <main> tid=0x1] Server is shutting down due to an exception during startup
  ```
- No progress for ~5 minutes until we restarted the locator. Everything then recovered within about a minute. Reproduced twice.

**What the docs say:** [Handling Forced Cache Disconnection Using Auto-reconnect](https://techdocs.broadcom.com/us/en/vmware-tanzu/data-solutions/tanzu-gemfire/10-3/gf/managing-member-reconnect.html) describes this exactly: a locator "does a quorum-based reconnect" against the members of its last view, "provides no discovery services" while reconnecting, and under *Operator Intervention*: "You may need to intervene in the auto-reconnect process if processes or hardware have crashed… the members in a 'reconnecting' state will not be able to find the lost processes and will not rejoin the system until they can contact a locator."

**Suggestions**
- **Docs:** say *what* the intervention is (restart the locator? call `stopReconnecting()`?), and how `max-num-reconnect-tries` applies to a locator's quorum-based reconnect: the page says a member tries "until it is told to stop", while our locator kept going for ~5 minutes with the default of 3 tries.
- **Logging:** the `quorum check` lines are at INFO and say nothing about what to do. One WARN after a few failed checks, e.g. "waiting for a quorum of the previous view (locator, server-1, server-2, server-3); if those processes are gone, restart this locator", would tell an operator (or an AI assistant reading the logs) what's going on.

**Workaround:** restart the locator if it's running but its Management REST API hasn't answered for ~45 s, then start the servers.

---

# Spring for GemFire

## SGF-1. `configurePool` calls 3 deprecated `PoolFactory` methods at every startup

**Product:** `spring-boot-4.1-gemfire-10.3:2.0.1` / `spring-data-4.1-gemfire-10.3-2.0.1` with `gemfire-core:10.3.4`

**Steps to reproduce:** a minimal Spring Boot 4.1 app with the starter and `spring.data.gemfire.pool.locators` set. Start it.

**Actual:** `ClientCacheFactoryBean.configurePool` (line 289 and nearby) calls three methods GemFire 10.3 deprecates, each logged as an ERROR with a stack trace (GF-3):
```
ERROR ... PoolFactory.setMinConnections(int) is deprecated ...        (PoolFactoryImpl.java:250)
ERROR ... PoolFactory.setMaxConnections(int) is deprecated ...        (PoolFactoryImpl.java:229)
ERROR ... PoolFactory.setPRSingleHopEnabled(boolean) is deprecated ... (PoolFactoryImpl.java:428)
```
We set none of these properties.

**Expected:** a Spring for GemFire release built for GemFire 10.3 doesn't call APIs that GemFire 10.3 deprecates, or at least calls them only when the user set those properties.

**Workaround:** none in our code (the calls come from the framework). We left them visible rather than silence a GemFire logger.

---

# GemFire MCP Server

## MCP-1. `get_membership_timeline` turns an isolated member's view into cluster-wide departures

**Product:** GemFire MCP Server 1.0.0, tool `get_membership_timeline`

Three related problems, all from one short scenario, reproduced on 2026-12-02 against a healthy 4-member cluster.

**Steps to reproduce** (ground truth from our own record, UTC)
```
14:22:47  isolate       server-3   docker network disconnect <net> server-3   (it keeps running)
14:23:48  heal          server-3   docker network connect <net> server-3      (it auto-reconnects)
14:25:50  locator-down  locator    docker kill locator
14:26:51  heal          locator    docker start locator
```
Then call `get_membership_timeline` with `start=14:21:47Z`, `end=14:27:48Z`.

**What actually happened.** server-3, cut off, saw everyone else as gone, declared a quorum loss **on its own side** and forced itself out. The other three members never left; they logged server-3's removal. server-3 reconnected at 14:24:06. Two minutes later the locator was killed for real; server-1 and server-2 logged it at 14:25:56:
```
[info 2026/12/02 14:25:56.106 GMT server-1 <Geode View Processor1> tid=0x117] Member at locator(locator:1:locator)<ec><v0>:52774 unexpectedly left the distributed cache: departed membership view
```

**What the tool returned**
```
time          member    type                 sources                         lost
14:22:55.192  server-2  SUSPECTED            server-3
14:22:56.557  server-3  SUSPECTED            locator,server-1,server-2
14:22:57.680  server-1  SUSPECTED            server-3
14:23:00.179  locator   SUSPECTED            server-3
14:23:01.904  server-3  FORCED_DISCONNECT    locator,server-1,server-2,server-3
14:23:05.282  -         QUORUM_LOSS          server-3                        locator,server-1,server-2
14:23:05.283  locator   CRASHED              server-1,server-2,server-3      <- (a) the 14:25:50 crash, moved here
14:23:05.283  server-1  LOST_IN_QUORUM_LOSS  server-3                        <- (b) never left
14:23:05.283  server-2  LOST_IN_QUORUM_LOSS  server-3                        <- (b) never left
14:24:06.885  server-3  RECONNECTED          locator,server-1,server-2
14:24:39.604  server-3  SUSPECTED            server-3                        <- (c) about the old incarnation
14:26:54.862  locator   REJOINED             server-1,server-2,server-3
flaps: locator "out of the view from 14:23:05 to 14:26:54, 229 s"            <- really ~65 s, from 14:25:50
```

**(a) A later, real departure is merged into an earlier quorum-loss event.** Queried *before* the locator kill, the same window had `14:23:05.283 locator LOST_IN_QUORUM_LOSS sources=server-3`. After the kill, that event became `CRASHED` with `sources=server-1,server-2,server-3`, **still timestamped 14:23:05**. There is no event at 14:25:50–56. An AI client reading this reports a locator crash 2¾ minutes before it happened, and an outage four times longer than the real one. This is the most serious of the three: the ordering of a cluster's history is wrong.

**(b) An isolated member's quorum loss produces departures for the members that stayed.** server-1 and server-2 get `LOST_IN_QUORUM_LOSS`, and with (a) the locator gets `CRASHED`, at the moment server-3 lost contact with them. The tool's description does warn that a `LOST_IN_QUORUM_LOSS` member "may still be running" in a network partition, and `sources` correctly names server-3 alone. But the tool has what it needs to tell which side was cut off: three members reported server-3 `FORCED_DISCONNECT` 3 seconds earlier, and no member reported server-1 or server-2 leaving. Suggestion: when a quorum loss is reported only by members that were themselves just forced out, attribute it to them ("server-3 lost contact with locator, server-1, server-2") instead of emitting departures for the others.

**(c) A stale message about a member's previous incarnation is reported as a new event.** The 14:24:39 `server-3 SUSPECTED` comes from server-3's log after it reconnected:
```
[info 2026/12/02 14:24:39.604 GMT server-3 <Membership Messenger Receiver Non-Blocking> tid=0x21] received suspect message from locator(locator:1:locator)<ec><v0>:52774 for server-3(server-3:1)<v1>:42587: Member isn't responding to heartbeat requ…
```
`<v1>` is the incarnation that was forced out; the reconnected member is `server-3(server-3:1)<v3>:42587`. Events seem to be keyed on the member *name*, so a late message about the old member ID looks like new trouble for the reconnected member.

**Earlier sighting (2026-11-24, 10.3.4):** a longer run (isolate server-3, then kill the locator, then kill server-1 and server-2) showed the same pattern: a locator `CRASHED` at the time of server-3's quorum loss with no event for the real kill, and no departures for server-1 and server-2 at the time they were killed. That data has since aged out of the store.

**Workaround:** cross-check with `search_logs` (signals `membership`, `partition`, `forced_disconnect`). In our first test Claude noticed the timeline contradicted `search_logs` and rebuilt the history from logs and stats; a less careful client would report the wrong story.

---

## MCP-2. `assess_cluster_health` returns UNKNOWN for stats-based checks while the locator is down

**Product:** GemFire MCP Server 1.0.0, tool `assess_cluster_health`. Enhancement request.

**Steps to reproduce:** `docker kill <locator>` (the servers keep running and serving clients), then call `assess_cluster_health`.

**Actual**
```json
{"status":"CRITICAL","checksByStatus":{"CRITICAL":1,"UNKNOWN":8}, "checks":[
 {"check":"members_present","status":"UNKNOWN","message":"The cluster's members could not be read from the Management REST API."},
 {"check":"tenured_heap","status":"UNKNOWN", ...same message},
 {"check":"heap_critical_state","status":"UNKNOWN", ...},
 {"check":"gc_time","status":"UNKNOWN", ...},
 {"check":"jvm_pauses_and_sampler_delay","status":"UNKNOWN", ...},
 {"check":"cpu","status":"UNKNOWN", ...},
 {"check":"partitioned_region_redundancy","status":"UNKNOWN","message":"The cluster's regions could not be read from the Management REST API."},
 {"check":"membership_events","status":"CRITICAL", ...}]}
```

**Suggestion:** the heap, GC, JVM-pause and CPU checks read the stats history in the telemetry store, which is still there and fresh (the forwarder keeps shipping every 10 s). With no live member list, they could fall back to "members with stats in the last N minutes", clearly labelled as such. When the locator is down is exactly when an operator most needs the rest of the health picture, and `query_stat` / `search_logs` keep working at that point.

---

## MCP-3. `membership_events` keeps the overall status CRITICAL for 15 minutes after recovery

**Product:** GemFire MCP Server 1.0.0, `assess_cluster_health` check `membership_events`. Minor enhancement; likely by design.

**Observed:** after a full recovery (every member back, all redundancy restored, every other check HEALTHY), the overall status stayed CRITICAL:
```json
{"status":"CRITICAL","checks":[{"check":"membership_events","status":"CRITICAL",
  "message":"2 quorum loss(es), 6 partition line(s) and 3 forced disconnect(s) in the last 15 minutes."}]}
```

**Suggestion:** say whether the events are still in progress or already resolved (e.g. "…all members have since rejoined"), or report resolved events as WARNING. Otherwise a client polling health sees CRITICAL for 15 minutes on a cluster that's fine. Claude explained it correctly ("only because the check counts membership events from the last 15 minutes"), but simpler clients won't.

---

## MCP-4. No metrics endpoint on the MCP server or the forwarder

**Product:** GemFire MCP Server 1.0.0, telemetry forwarder 1.0.0. Enhancement request.

The MCP server JAR has Micrometer core but no Actuator metrics or Prometheus registry. The forwarder reports itself only as a log line every minute:
```
plane=stats membersDiscovered=4 rolledShipped=1 liveShipped=863 bytesShipped=951297958 uploadFailures=0 millisSinceLastSuccessfulUpload=277 oldestUnshippedRolledAgeMillis=0
```
We chart both by parsing logs in Loki, which works but is fragile.

**Suggestion:** a `/metrics` endpoint on each: requests, tool calls by name and outcome, store read latency, circuit-breaker state; and for the forwarder, ship counts, bytes, failures and lag.

---

## MCP-5. The audit log doesn't name the MCP method or tool for successful calls

**Product:** GemFire MCP Server 1.0.0, `gf-mcp.audit`. Enhancement request.

Each audit line for a successful request describes the HTTP request only:
```
"method":"POST","path":"/mcp","status":200,"durationMs":161
```
so you can't tell `tools/list` from a `search_logs` call, or which tool was slow. Denied calls already name the tool (`"outcome":"denied","tool":"search_logs","requiredScope":"gemfire:logs"`), so the information is available.

**Suggestion:** add the JSON-RPC method and, for `tools/call`, the tool name to every audit line. Then the audit log answers "what did the AI do?".

---

## MCP-6. No unauthenticated health endpoint

**Product:** GemFire MCP Server 1.0.0, OAuth mode. Enhancement request.

Every path except `/.well-known/oauth-protected-resource` requires authentication, `/actuator/health` included. A Docker or Kubernetes probe without credentials therefore produces an audited `auth_failure` on every probe (we saw one every 3 s, from 127.0.0.1), and counts toward the 50-failures-per-5-minutes throttle for the probe's source address.

**Workaround:** probe the protected-resource metadata path.

**Suggestion:** an explicit unauthenticated liveness/readiness endpoint (e.g. `/actuator/health/liveness` and `/readiness`, status only, no details).

---

# Internal notes (not for sending)

**Before sending**
- **Retest the GemFire issues on 10.3.5**, the current release (17 Nov 2026; we tested 10.3.4). Its fix list doesn't mention any of ours, but Broadcom will ask. `GEMFIRE_IMAGE=gemfire/gemfire:10.3.5-jdk17` in `.env`, then `make stop && make start`.
- **SGF-1:** check whether a Spring for GemFire newer than 2.0.1 exists and still does it. Our Artifactory token in `.env` has expired ("Token failed verification: expired"), so the version list couldn't be read on 2026-12-02. A fresh token is also needed for any clean Gradle build.

**Checked and dropped**
- **Old #8, "a server's `/metrics` needs the developer REST API":** working as intended according to the GemFire docs. The two side notes from it (the `301` from `/metrics` to `/metrics/`; the `member` label that changes on every restart) aren't worth a report on their own.
- **Old #3** (now GF-5) was a question about whether the locator should wait forever. The docs describe that behaviour, so it's now a docs and logging request.

**Renumbering:** GF-1 = old #2, GF-2 = #7, GF-3 and SGF-1 = #6 split, GF-4 = #13, GF-5 = #3, MCP-1 = #1, MCP-2 = #4, MCP-3 = #5, MCP-4 = #9.1, MCP-5 = #9.2, MCP-6 = #11.2. In the security file: SEC-1 = #10, SEC-2 = #9.3, SEC-3 = #11.1, SEC-4 = #12.

**Not Broadcom issues**
- **SeaweedFS 4.01** stored AWS SDK `aws-chunked` uploads with their framing still attached, so the MCP server read them as "Not in GZIP format". Fixed in SeaweedFS 4.55.
- **Our own setup:** a healthcheck that connected to the cache-server port and hung up made servers log an `EOFException` every 5 s (Claude found this, chunk 5). It was our probe, not a GemFire bug.
- **Claude Code:** `--allowedTools` only pre-approves tools; it doesn't forbid the rest. For a blind test you also need `--disallowedTools`.
- **Reactor Netty and `*.localhost` (chunk 10):** Netty's DNS resolver answers 127.0.0.1 for every `*.localhost` name (RFC 6761) without asking Docker's DNS. Spring's `RestClient.create()` and Spring Security's token client pick Reactor Netty when it's on the classpath (Spring AI brings it), so an issuer named `keycloak.localhost` was unreachable from the SRE app. We used the JDK HTTP client instead.
