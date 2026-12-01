# 09: The SRE assistant, our own MCP client

```bash
make sre            # builds and starts it, opens http://localhost:18080
```

Until now other people's clients talked to the GemFire MCP server: curl (`make call`), MCP Inspector, Claude Code. This chunk is **our own client**: a Spring Boot app (`sre-assistant/`) that connects to the MCP server, gives its 11 tools to a model, runs the tool-calling loop, and shows every step live in the browser. The model is picked **per question**: Claude, Qwen running locally on Ollama, or DaisyRose, Qwen 27b or OmniSRE on llama.cpp servers on the LAN, so you can ask them the same thing and compare.

> **Since chunk 12** the models aren't fixed any more: they're added, edited and tested in the page's **Models** panel and saved in `data/sre-assistant/models.json`. The `.env` settings below now only *seed* that file the first time. `LlamaCppConfig` is gone; its levelled settings live on as each LAN model's own options. See [docs/12](12-any-model.md).

## Setup

| For | You need | Check |
|---|---|---|
| Claude | `ANTHROPIC_API_KEY=...` in `.env` (from console.anthropic.com → API keys), then `make sre` | the "claude" chip in the page header turns green |
| Qwen | Ollama on your Mac: `brew install ollama`, start it (the app, or `ollama serve`), `ollama pull qwen3:14b` (~9 GB) | the "qwen" chip turns green; `curl localhost:11434/api/tags` lists the model |
| DaisyRose, Qwen 27b, OmniSRE | llama.cpp `llama-server` on another machine on the LAN, one server (port) per model. Each model is off until its URL is in `.env`, as `http://host:port/v1`: `LLAMACPP_BASE_URL` (DaisyRose), `LLAMACPP_QWEN_BASE_URL` (Qwen 27b), `LLAMACPP_OMNISRE_BASE_URL` (OmniSRE). Also the servers' `--api-key` as `LLAMACPP_API_KEY=...` (the same key for all three), then `make sre` | the "daisyrose", "qwen-lan" and "omnisre" chips turn green; `curl -H "Authorization: Bearer $LLAMACPP_API_KEY" $LLAMACPP_BASE_URL/models` lists the model |

Claude Code's own login can't be reused by an app; the assistant needs its own API key. Models can be changed in `.env` (`CLAUDE_MODEL`, default `claude-opus-5-5`; `OLLAMA_MODEL`, default `qwen3:14b`; `LLAMACPP_MODEL`, default `daisyrose-27b`; `LLAMACPP_QWEN_MODEL`, default `qwen3.8-27b`; `LLAMACPP_OMNISRE_MODEL`, default `omnisre-27b`), then `make sre`.

The three LAN models are a third way to reach a model: llama-server speaks the **OpenAI chat API**, so each is Spring AI's OpenAI chat model with a different base URL. Spring AI's OpenAI starter configures only one connection and we have three servers, so `LlamaCppConfig` builds them by hand from `sre.llamacpp.*` in `application.yml`. Any other OpenAI-compatible server (LM Studio, vLLM) would work the same way.

**The LAN models have no default URL.** A model without one shows as "not set up" and is never probed. With a default host, everyone who doesn't have that host would wait: the page asks for the models' status every 30 seconds, and a `.local` host name that doesn't resolve took 10 to 15 seconds to fail inside the container (Docker Desktop on a Mac). The status check's 2-second connect timeout doesn't help, because the name lookup comes before the connection.

**Every request to the LAN models carries the same settings**: temperature 1.0, top-p 0.95, top-k 20, min-p 0, presence penalty 0, and `enable_thinking` (`LLAMACPP_ENABLE_THINKING` in `.env`, default `true`: the model reasons before each step). A request that leaves these out gets the server's own defaults, and ours differed: one server had thinking on and two had it off, and one had a different temperature and a presence penalty. Then a comparison compares the servers' settings as much as the models. `top_k`, `min_p` and `chat_template_kwargs` are llama.cpp fields the OpenAI API doesn't have; Spring AI passes them through `extraBody`.

## How an MCP client works (what you'll see in the trace)

```
 browser ──POST /api/ask──▶ sre-assistant ──────────── JSON-RPC over HTTP ───────────▶ GemFire MCP server
                              │  at startup:  initialize → notifications/initialized
                              │  first use:   tools/list  (11 tools: name, description, JSON schema)
                              │
                              │  per question:
                              ├─▶ model: system prompt + question + the 11 tool definitions
                              │◀─ model: "call search_logs with {...}"            ← tool_call in the trace
                              ├─────────────────────────────── tools/call ───────▶ ← JSON-RPC → in the trace
                              │◀────────────────────────────── result ────────────  ← result in the trace
                              ├─▶ model: the result
                              │      ... repeat until the model answers in plain text ...
                              └─▶ answer (+ tokens, time, number of tool calls)
```

The trace panel's two collapsible sections at the top show the parts that happen before any question: **the startup handshake** (`initialize`, `notifications/initialized`, `tools/list`) and **the tools exactly as the model gets them** (`GET /api/tools`). Their descriptions and input schemas are all the model knows about GemFire's tools.

Our client and the server agreed on MCP protocol **2025-11-25**, newer than the `2025-06-18` our curl script offers (chunk 2). Negotiating the version in `initialize` is the client's job.

## What Spring AI does for us, and what we wrote

| Spring AI (configuration only, `application.yml`) | Our code (`sre-assistant/src/main/java/...`) |
|---|---|
| the MCP connection over Streamable HTTP (`spring.ai.mcp.client.streamable-http.connections.gemfire`) and the session handshake | `McpClientConfig`: adds the **Basic auth header** (no property for that) and copies every outgoing JSON-RPC body to the trace |
| turning MCP tools into `ToolCallback`s (one per tool, each doing `tools/call`) | `TracingToolCallback`: wraps each tool to report calls/results, log one `sre.tool` line, count Prometheus metrics, and stop a runaway model after 25 calls |
| the tool-calling **loop** (call model → run tools → feed back → repeat) | `AssistantService`: system prompt, model choice per question, current time in the user turn, usage + errors |
| Claude via the **official Anthropic Java SDK**; Qwen via Ollama's API | `AssistantController` + `static/index.html`: the streaming page (Server-Sent Events) |

**Swapping models** is just picking a different `ChatModel`: both starters are on the classpath and `spring.ai.model.chat` is unset, so Spring AI creates both (`LlamaCppConfig` adds the three LAN models), and `ChatClient.create(model)` with the same prompt and the same tools does the rest.

## Things we learned building it

- **Spring AI 2.1 needs Spring Boot 4.2.** The workload is on 4.1 because Spring for GemFire targets 4.1. The assistant has no GemFire dependency at all (it only speaks MCP), so it can move freely, and it needs **no Artifactory credentials**.
- **`--profile assistant` alone isn't enough**: the assistant depends on `mcp-server`, which lives in the `mcp` profile, so `make sre` passes both.
- **Claude Opus 5.5 rejects `temperature` / `top_p` / `top_k`** (Anthropic API `2026-10-21`). Spring AI 2.1 already drops them, and logs that it did.
- **The current time goes in the user message, not the system prompt.** The model needs it to turn "the last 15 minutes" into a window, and a system prompt that changes every second can't be cached.
- **Fills chunk 8's gap.** The MCP server's audit log only says `POST /mcp`. Our client knows the tool names, so Grafana's new "SRE assistant" row shows **tool calls by tool and model**, question durations and tokens.

## Claude vs the local models on the same scenario

We ran `make chaos C=kill M=server-2`, healed it, then `make chaos C=pause M=server-1` and healed that. Then we asked both models, word for word: *"What happened to the GemFire cluster in the last 15 minutes? Give me a timeline in UTC: what kind of failure each incident was, which member, and how you can tell. Then say what the current state is."*

Ground truth (`data/chaos.log`):
```
21:12:28  kill   server-2      healed 21:13:08
21:13:50  pause  server-1      unpaused 21:14:20 (GemFire reconnected it ~60s later)
```

| | Claude (`claude-opus-5-5`) | Qwen (`qwen3:14b`, local) |
|---|---|---|
| Time | **42 s** | 3 min 40 s |
| Tool calls | 9: `get_membership_timeline`, `assess_cluster_health`, `collect_member_departure_evidence` ×2, `get_partition_region_health`, `search_logs` ×3, `query_stat` | 2: `get_membership_timeline`, `assess_cluster_health` |
| Tokens | 131,616 in / 4,225 out (≈ $0.61) | 16,826 in / 1,507 out (free: your Mac) |
| Timeline (when, who) | ✅ to the second, 14 rows, plus redundancy drop/restore times | ✅ 6 events, straight from `get_membership_timeline` |
| **What kind** of failure | ✅ server-2: "abrupt process death… fits `docker kill` / SIGKILL"; server-1: "the whole process frozen from outside, such as `docker pause` or SIGSTOP", evidence `JVM pause with a wakeup delay of 29789 ms`, `GC collection time=0 ms` | ❌ never read the logs; guessed server-1's disconnect "likely due to a critical threshold violation or network issue", and said "no JVM pauses detected" |
| Current state | ✅ WARNING only because of the forced disconnect in the 15-minute window; all members and redundancy OK | ✅ all members online, full redundancy, the forced-disconnect warning |
| Honesty about limits | "I can't confirm which: I have no access to Docker or the host logs", and suggests `docker inspect` / `docker events` | "No direct evidence (logs not checked here)" |

**What the comparison shows:**
- **Both models use the same 11 tools.** The difference is how far each goes with them. Claude kept going (departure evidence, logs, stats) until it could explain *why*. Qwen stopped after the two tools that answer *what*, then filled the gap with a plausible but wrong guess.
- Claude even explained an apparent contradiction: the stats show no JVM pause because "the sampler wasn't running during the stall", so it trusted the log line written right after the stall.
- **Small local models are fine for "what's the state?"** For root cause they need more help: a narrower question ("check server-1's logs around 21:14"), a bigger model (`OLLAMA_MODEL=qwen3.8:27b`, or the 27b models on the LAN, below), or a system prompt telling them to check logs before naming a cause.
- **Cost vs. privacy vs. speed:** Claude was ~5× faster here and much more thorough, for about 60 cents. Qwen cost nothing and never left your laptop, but it shares the Mac with the whole Docker lab, so it was slow.

The Grafana "SRE assistant" row shows the same story: tool calls by tool and model (in this run Claude used 6 different tools, Qwen 2), and tokens by model.

### The 27b models on the LAN

Added on 2026-11-25: DaisyRose (`daisyrose-27b`, RadixArk's reinforcement-learning-tuned Qwen3.8-27B) and Qwen 27b (its server's alias: `qwen3.6-27b`), each on its own llama.cpp server on a Mac Studio, both with a 98k-token context. The same two commands with the same spacing, under `make load P=steady`, and the same question. We replayed the scenario twice and asked the models one at a time, so the two local models never shared the machine and each of them went first once. Claude was asked about the first replay only.

Ground truth (`data/chaos.log`):
```
replay 1   16:09:35  kill   server-2      healed 16:10:15
           16:10:56  pause  server-1      unpaused 16:11:26 (GemFire reconnected it ~60s later)
replay 2   16:27:30  kill   server-2      healed 16:28:11
           16:28:52  pause  server-1      unpaused 16:29:22 (GemFire reconnected it ~60s later)
```

| Replay 1 | Claude (`claude-opus-5-5`) | DaisyRose (first of the two local models) | Qwen 27b (second) |
|---|---|---|---|
| Time | **47 s** | 1 min 55 s | 3 min 1 s |
| Tool calls | 7: `get_membership_timeline`, `assess_cluster_health`, `collect_member_departure_evidence` ×2, `get_partition_region_health`, `search_logs`, `query_stat` | 5: `assess_cluster_health`, `get_membership_timeline`, `collect_member_departure_evidence` ×2, `get_partition_region_health` | 9: `get_membership_timeline`, `collect_member_departure_evidence` ×2, `search_logs` ×5, `assess_cluster_health` |
| Tokens | 90,820 in / 4,601 out | 54,897 in / 2,324 out (free: the Mac Studio) | 143,204 in / 2,734 out (free: the Mac Studio) |
| Timeline (when, who) | ✅ 15 rows, plus redundancy drop/restore times | ✅ to the millisecond, plus both redundancy windows | ✅ to the millisecond, one table per incident |
| **What kind** of failure | ✅ server-2: "hard crash, most likely killed from outside", "as with SIGKILL or a container kill"; server-1: "suspended from outside (for example `docker pause` / SIGSTOP, or the VM or host stalling)", evidence `JVM pause with a wakeup delay of 29494 ms`, `GC collection time=0 ms` | ✅ server-2: "Crash / process death", "the process/container was killed or the JVM exited abruptly"; server-1: "Scheduler stall, not a crash", "a JVM/virtualization-level pause (host-level)", the same two log lines | ✅ server-2: "consistent with an external kill"; server-1: "the pause was likely due to container/virtualization scheduling", the same two log lines. ⚠️ It stated as fact that "Docker restarted server-2's container" (`make heal` did), and its summary blames "container/resource pressure" while quoting CPU at 2.8% |
| Current state | ✅ WARNING only because of the forced disconnect in the 15-minute window; all members and redundancy OK | ✅ the same | ✅ the same, and when the warning will clear |
| Honesty about limits | "That is my inference; I can't see the container", and suggests `docker inspect` / `docker events` | a "What I couldn't confirm" section: "the logs alone can't prove what killed the process", "I can't see host-level metrics to confirm" | "Unknown — no log evidence from server-2's old JVM" |

| Replay 2 | Qwen 27b (first) | DaisyRose (second) |
|---|---|---|
| Time | 1 min 37 s | 3 min 2 s |
| Tool calls | 6: `get_membership_timeline`, `collect_member_departure_evidence` ×2, `assess_cluster_health`, `list_members`, `get_partition_region_health` | 9: `assess_cluster_health`, `get_membership_timeline`, `collect_member_departure_evidence` ×2, `search_logs` ×3, `find_stat_threshold_crossings`, `get_partition_region_health` |
| Tokens | 73,654 in / 1,655 out | 129,588 in / 2,649 out |
| Timeline (when, who) | ✅ to the millisecond, one table per incident | ✅ to the millisecond, plus both redundancy windows |
| **What kind** of failure | ✅ server-2: "Crash (unexpected JVM termination, followed by restart)"; server-1: "Forced disconnect due to a severe JVM pause (~30 seconds)". ⚠️ It then offered "possibly a major GC or container-level CPU throttling" without checking either. The log line that rules out GC (`GC collection time=0 ms`) was not in the evidence it had: see the truncation note below | ✅ server-2: "the classic signature of a process dying, not a planned stop"; server-1: "the stall was *not* caused by CPU saturation or GC on this member", "virtualization pauses as the remaining possibility, which fits a Docker lab". It found the `GC collection time=0 ms` line with `search_logs` |
| Current state | ✅ the same; it read server-1's `starting` status as "still recovering/rebalancing" (it's the quirk after a pause: it stays that way) | ✅ the same |
| Honesty about limits | "The cause of the crash is not evident from stats or logs"; nothing about the pause | "I can't rule out an OutOfMemoryError kill for server-2", "I can't see the Docker host to confirm a virtualization pause" |

**What the 27b runs show:**
- **Both 27b models told the crash from the freeze, in both replays**, where Qwen 14b guessed. Every one of their runs called `collect_member_departure_evidence` for both members. That tool brings the members' own log lines, so even the shortest run had read the evidence.
- **DaisyRose was the more careful of the two.** Both times it explained the freeze from the evidence (CPU idle and 0 ms of GC, so something outside the JVM) and said what it couldn't confirm. Qwen 27b got the kinds right but slipped once in each run: saying Docker restarted the container, and offering a major GC as a possible cause without checking it.
- **The evidence tool can drop the line that matters.** In replay 2, `collect_member_departure_evidence` returned 50 of server-1's 73 matching log lines (`"truncated": true`), all of them WARN. The `ForcedDisconnectException` line, an ERROR that carries `GC collection time=0 ms`, was among the 23 cut: 25 of the 50 lines that did come back were "connection disconnect detected by EOF" warnings about the workload's clients, against 10 in replay 1, where all 35 lines came back. Qwen 27b stopped at the truncated result. DaisyRose went on to `search_logs` with `"signal":"forced_disconnect"` and found the line.
- **No consistent difference in speed.** DaisyRose took 1 min 55 s and 3 min 2 s; Qwen 27b took 3 min 1 s and 1 min 37 s. The time followed how far a run dug (5 or 6 tool calls: under 2 minutes; 9 calls: 3 minutes), and both times it was the model asked second that dug further. In replay 2 the digging was needed, as above; in replay 1 Qwen 27b spent it searching server-2's logs for a cause that isn't there. Asked in one order only, one of them would have looked slower.
- **Claude is still ahead:** 2.5 to 4 times faster, it named `docker kill` and `docker pause` as the likely causes, and it noticed things nobody asked about: `/Orders` puts that got exception replies during the freeze, and server-1 reporting no heap thresholds while server-2 has them.
- **Two runs each is a small sample, and the setup was not level.** Each server used its own defaults: for sampling (DaisyRose: temperature 1.0, top-p 0.95, as its model card recommends; Qwen 27b: 0.7 and 0.8), and for whether the model thinks before each step, which we didn't check for these runs. We also don't know which Qwen this was. The server's alias said `qwen3.6-27b`, but later the same day the same port, under the same alias, was serving `Qwen3.8-27B-Q8_0.gguf`, the base DaisyRose is built on, and we hadn't recorded the file name for these runs. The next section is the levelled comparison.
- **Earlier the same day**, before these runs: Qwen 27b's very first request failed after 19 s, when its server closed the connection without answering (`OpenAIIoException: Request failed`, `EOFException`). It worked 37 s later and in both replays above; we don't know why it failed. And DaisyRose, asked about a replay with no traffic, said backup copies had "covered the outage" for regions that were empty (Claude noticed they were).

### A tuned model against its base, with thinking off and on

Later the same day the Mac Studio served three models, all Q8 files with a 98k-token context:
- **Qwen3.8-27B**, the base model (`Qwen3.8-27B-Q8_0.gguf`; during these runs its server still answered to the alias `qwen3.6-27b`, and since the next day to `qwen3.8-27b`).
- **DaisyRose** (`daisyrose-27b`), built on that base with reinforcement learning on long terminal and coding tasks.
- **OmniSRE** (`omnisre-27b`), by its model card a Qwen3.8-27B fine-tune on SRE incident traces with MCP tools, mostly Kubernetes. Its file has 26.9 billion parameters against 27.3 billion for the other two; we don't know why.

So this time the two tuned models are compared with their own base. Same scenario, same question, under `make load P=steady`, models asked one at a time. Six replays in two runs:

1. **As served** (three replays, all three models per replay, each going first, second and third once; Claude asked about the first replay). Our requests set neither sampling nor thinking, so each server's defaults applied, and they differed. Qwen3.8 and DaisyRose had **thinking off**, OmniSRE had it **on**. Qwen3.8 sampled at temperature 0.7, top-p 0.8, presence penalty 1.5; the other two at 1.0, 0.95 and 0.
2. **Levelled, thinking on** (three more replays). The assistant now sends the same sampling settings and `enable_thinking: true` with every request (see Setup). With thinking on a run can take 11 minutes and the question covers 15, so only two models were asked per replay, each going first once and second once. (Even so, one was asked 14 min 19 s after the kill, behind an 11-minute run. Its window still held the kill, and its answer covered both incidents.) OmniSRE's own defaults are exactly the levelled settings, so its three as-served runs count here too.

Ground truth (`data/chaos.log`), kill of server-2 / pause of server-1:
```
as served   18:31:01 / 18:32:23     18:49:03 / 18:50:25     19:07:04 / 19:08:26
levelled    19:29:03 / 19:30:25     19:49:02 / 19:50:24     20:09:04 / 20:10:26
```

| | Runs | Time | Tool calls | Tokens out | Crash and freeze told apart | Said the freeze came from outside the JVM | Slips |
|---|---|---|---|---|---|---|---|
| Claude (`claude-opus-5-5`) | 1 | **45 s** | 10 | 4,534 | ✅ | ✅ and named `docker kill` and `docker pause` | none found |
| Qwen3.8, thinking off (its own sampling) | 3 | 1 min 59 s to 2 min 45 s | 8 to 10 | about 2,200 | ✅ 3 of 3 | 2 of 3; the third stopped at "a ~29.5 s JVM/wakeup pause" | one: called the coordinator "(lead)" |
| DaisyRose, thinking off | 3 | 2 min 25 s to 3 min 19 s | 6 to 11 | 2,800 to 4,300 | ✅ 3 of 3 | 2 of 3; the third left "a very long GC" open | one run: named server-3 as coordinator, and said server-1's warnings were written after its reconnect (it wrote them on waking, a minute earlier) |
| OmniSRE, thinking on | 5 | 3 min 53 s to 7 min 53 s | 5 to 9 | 3,600 to 8,200 | ✅ 5 of 5 | 4 of 5; the fifth quoted CPU 2.5% and GC 0 ms and stopped at "long JVM pause" | two runs: called server-3 the coordinator; reported a "discrepancy" that isn't one (see below) |
| DaisyRose, thinking on | 2 | 5 min 35 s, 5 min 33 s | 6, 7 | 8,000, 8,800 | ✅ 2 of 2 | 2 of 2 | none found |
| Qwen3.8, thinking on | 2 | 10 min 59 s, 10 min 53 s | 13, 13 | 16,300, 14,500 | ✅ 2 of 2 | 2 of 2, once as "a `docker pause`-style stall" | three: server-3 as coordinator; "the Docker restart policy brought it back" (`make heal` did); took 19 quiet minutes in server-2's log for a gap in the telemetry store |

**What these runs show:**
- **Every local run got the kind of failure right**: 15 of 15, whichever model, thinking or not. Every run called `collect_member_departure_evidence` for both members, and that tool hands over the facts that decide it: server-2 came back as a new JVM, server-1 reconnected as the same one. With tools like these, the model matters at the margins: how long it takes, how far it reasons past the evidence, and how many small things it gets wrong.
- **The SRE tuning showed no advantage here.** OmniSRE was right every time, but no more careful than the base model, and the slowest per answer: it generates about 21 tokens a second on this machine against 33 or more for the other two. Its training is mostly Kubernetes; here everything GemFire-specific comes from the tool results, which all three read equally well.
- **The base model without thinking was already enough** for this question, and the fastest local option at 2 to 3 minutes.
- **Thinking bought care, at a price.** DaisyRose with thinking on made no mistake we could find in two runs, said both times what it couldn't confirm, and took 5.5 minutes instead of about 3. Qwen3.8 with thinking on dug furthest of all: 13 tool calls, and in one run it looked before the 15 minutes it was asked about, found the same two incidents 22 minutes earlier, and concluded "a scripted chaos drill". That was right. It also took 11 minutes and made the most slips. For Qwen3.8 the sampling changed together with thinking, so that pair is not a clean comparison; for DaisyRose only thinking changed.
- **All three share one blind spot.** Each of them at least once took the `{lead}` marker in the membership view for the coordinator. The coordinator is the locator, which prepares the views; the lead member is something else.
- **The log line says "2 configured copies", the region tool says `configuredRedundantCopies: 1`.** Both are right: one primary plus one redundant copy. OmniSRE once reported that as a contradiction and guessed the configuration "may have been changed since". DaisyRose and Qwen3.8, with thinking on, raised the same pair and explained it correctly.
- **The evidence tool cut server-1's lines in four of the six replays** (50 shown of 72 or more), each time dropping the `ForcedDisconnectException` line with the GC time, as in the section above. Of the ten runs that met this, six went on to find the line with `search_logs`, two ruled GC out from statistics instead (OmniSRE with `query_stat`; Qwen3.8 with `find_stat_threshold_crossings`, and it also showed that the other members kept sampling through the freeze), one searched and didn't find it, and one didn't look.
- **Small samples.** Two or three runs per configuration (five for OmniSRE), one scenario. The times are solid; "none found" for slips after two runs is not "never".

## Ask the AI

Sample questions are on the page. Good ones after `make chaos`:
- "What happened to the GemFire cluster in the last 15 minutes? Give me a timeline."
- "Is the cluster healthy right now? If not, why?"
- "Has anything unusual happened to heap in the last 15 minutes?" (after `make load P=heap-hog`)

Then compare with `cat data/chaos.log`.
