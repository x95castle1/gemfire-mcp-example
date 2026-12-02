# Security findings: GemFire MCP Server 1.0.0 and GemFire 10.3.4

> **Send privately**: through Broadcom support or their security contact, not a public forum or community post. None of these is a severe exploit, but they are authorization, audit and credential-handling weaknesses. The other findings are in [issues-for-broadcom.md](issues-for-broadcom.md).

Found on 2026-11-25 while securing a lab cluster, and checked against the [GemFire 10.3.5 release notes](https://techdocs.broadcom.com/us/en/vmware-tanzu/data-solutions/tanzu-gemfire/10-3/gf/release_notes.html) on 2026-12-02 (none of them is listed as fixed).

| ID | Product | Finding | Severity (our view) |
|---|---|---|---|
| SEC-1 | GemFire MCP Server 1.0.0 | A caller without the logs scope still gets log-derived content, through `assess_cluster_health` and the timeline tools | Medium: the RBAC boundary isn't where operators will assume it is |
| SEC-2 | GemFire MCP Server 1.0.0 | With the failed-login limit off, failed logins aren't audited at all | Medium: an audit gap that depends on an unrelated setting |
| SEC-3 | GemFire MCP Server 1.0.0 | Streamable HTTP sessions aren't bound to the principal that created them | Low: each request is still authenticated and scope-checked |
| SEC-4 | GemFire 10.3.4 (gfsh) | `gfsh run --file` prints the `connect` password in clear text in its summary | Low: credentials end up in CI and container logs |

## Environment

| Component | Version / setting |
|---|---|
| GemFire | `gemfire/gemfire:10.3.4-jdk17` Docker image; 1 locator + 3 servers in Docker Compose (Docker Desktop on macOS); `security-manager=org.apache.geode.examples.security.ExampleSecurityManager` |
| GemFire MCP Server | `gemfire-mcp-server-1.0.0.jar` on Eclipse Temurin 21, OAuth mode, `gf-mcp.auth.oauth.rbac.enabled=true`, TLS |
| Identity provider | Keycloak 26.8.2; scopes `gemfire:read` and `gemfire:logs`; group `sre` gets both, group `viewers` only `gemfire:read`; clients `lab-cli` and `lab-viewer` for the session test |
| Telemetry forwarder | `gemfire-telemetry-forwarder-1.0.0`, S3 store (SeaweedFS 4.55) |

---

## SEC-1. Per-tool scopes don't keep log content from a caller without the logs scope

**Product:** GemFire MCP Server 1.0.0, OAuth mode with `gf-mcp.auth.oauth.rbac.enabled=true` and `tool-scopes: {search_logs: gemfire:logs}`.

**Steps to reproduce**
1. Have a recent membership incident in the logs, e.g. a server forced out by a network partition.
2. As a user whose token has `gemfire:read` but not `gemfire:logs`, call `search_logs`. It is refused, correctly:
   ```
   Access denied: tool 'search_logs' requires scope 'gemfire:logs'.
   ```
3. As the same user, call `assess_cluster_health` (needs only `gemfire:read`).

**Actual:** the `membership_events` check returns facts taken from the logs: members "forced out of the cluster by the coordinator" at exact times, "3 partition lines were logged", a quorum loss. We first saw this when an AI client acting for a `viewers` user, refused `search_logs`, called `assess_cluster_health` instead and answered "even though direct log access was denied…", listing the forced disconnects and the quorum loss. The MCP audit for that run: `denied search_logs`, then `success` for the other calls.

`get_membership_timeline` and `collect_member_departure_evidence` are also built from the logs, and are reachable with `gemfire:read` unless the operator thinks to scope them too.

**Expected:** an operator who gives a group "read, but not logs" will assume log content is off limits. It's only off limits through one tool.

**Suggestions**
- Document which tools read from the log source, or ship a default `tool-scopes` that puts all of them behind the logs scope.
- Or let `assess_cluster_health` drop or redact its log-based checks when the caller lacks the logs scope, and say so in its result.

---

## SEC-2. With the failed-login limit off, failed logins aren't audited

**Product:** GemFire MCP Server 1.0.0, `gf-mcp.audit` log.

**Steps to reproduce**
1. Set `GF_MCP_AUTH_FAILURE_LIMIT_ENABLED=false`.
2. Send a request to `/mcp` with a wrong password (basic auth) or an invalid token.

**Actual:** HTTP 401, and no line in `gf-mcp.audit`. With the limit on (the default), the same request produces an `auth_failure` audit line. The configuration comment explains that rejected logins are "audited by the failed-login throttle", so turning off the throttle turns off the auditing too.

**Expected:** auditing authentication failures should not depend on rate-limiting them. An operator may well turn the throttle off (for example, when a gateway in front already rate-limits) and would not expect to lose the audit trail of failed logins.

---

## SEC-3. Streamable HTTP sessions aren't bound to the principal that created them

**Product:** GemFire MCP Server 1.0.0, OAuth mode.

**Steps to reproduce**
1. `initialize` with client A's token; note the `Mcp-Session-Id` in the response.
2. Send `tools/list` with that `Mcp-Session-Id` but client B's token.

**Actual:** HTTP 200. Each request is still authenticated and scope-checked against its own token, so we saw no privilege escalation.

**Expected:** the [MCP security best practices](https://modelcontextprotocol.io/specification/2025-06-18/basic/security_best_practices#session-hijacking) say servers should bind session IDs to user-specific information, so a stolen session ID can't be used under another identity's context. A session ID, together with a valid token of a different user, shouldn't continue someone else's session.

**Note:** binding would change behaviour for clients that open one session and call tools on behalf of several users (our own lab client did, and now opens a session per user).

---

## SEC-4. `gfsh run --file` prints the connect password in clear text

**Product:** GemFire 10.3.4 gfsh.

**Steps to reproduce:** a script containing `connect --locator=locator[10334] --user=cluster --password=cluster`, run with `gfsh run --file=init.gfsh`.

**Actual**
- The progress line masks it: `1. Executing - connect --locator=locator[10334] --user=cluster --password=********`
- The summary at the end doesn't: `Command-1 : connect --locator=locator[10334] --user=cluster --password=cluster`

The summary goes to stdout, so the password ends up in CI logs and container logs.

**Expected:** the summary masks the password the same way the progress line does.
