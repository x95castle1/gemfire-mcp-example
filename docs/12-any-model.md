# 12: Any model, configured at runtime

```bash
make sre            # then, in the page: Models → + Add a model → Save (it's tested at once)
```

Up to chunk 11, every model in the SRE assistant was **code**: a Spring bean made at startup. Claude and Qwen came from their starters, and the three LAN llama.cpp models came from `LlamaCppConfig`. A new model meant changes in five places (`application.yml`, `compose.yaml`, `.env`, `AssistantService`, `index.html`), then a rebuild.

Now a model is **data**: a few lines of JSON. You add, edit, test and delete models in the page while the app runs. They're saved in **`data/sre-assistant/models.json`**, which you can also edit by hand.

## What a model is

```json
{
  "id": "daisyrose",                       // the key everywhere: /api/ask, the trace, the sre.tool log, Prometheus
  "label": "DaisyRose (LAN llama.cpp)",
  "provider": "openai",                    // anthropic | ollama | openai | gemini | bedrock
  "model": "daisyrose-27b",                // the model's id at that provider
  "baseUrl": "http://host:8080/v1",
  "key": { "env": "LLAMACPP_API_KEY" },    // or { "value": "the key itself" }, or no key at all
  "options": { "temperature": 1.0, "topP": 0.95, "timeoutMinutes": 10,
               "extraBody": { "top_k": 20, "min_p": 0, "chat_template_kwargs": { "enable_thinking": true } } }
}
```

## The five kinds of provider

| `provider` | Reaches | Spring AI builds | Settings worth knowing |
|---|---|---|---|
| `anthropic` | Claude | `AnthropicChatModel` (official Anthropic Java SDK) | `thinking: adaptive/off`, `effort: low…max`, `maxTokens` (the API requires one; default 16000) |
| `ollama` | Ollama, on your Mac by default (`host.docker.internal:11434`) | `OllamaChatModel` + `OllamaApi` | `thinking: on/off/low/medium/high`, `numCtx` (context window) |
| `openai` | OpenAI **and anything that speaks its API**: llama.cpp, LM Studio, vLLM, OpenRouter, Ollama's `/v1` | `OpenAiChatModel` (official OpenAI Java SDK) | `extraBody` for server-specific fields (llama.cpp's `top_k`, `min_p`, `chat_template_kwargs`), `effort` → `reasoning_effort` |
| `gemini` | Google's Gemini Developer API (a key from aistudio.google.com) | `GoogleGenAiChatModel` (Google Gen AI SDK) | `thinking: minimal/low/medium/high` |
| `bedrock` | Amazon Bedrock, the Converse API | `BedrockProxyChatModel` (AWS SDK) | `region` is required; `model` is a Bedrock model id or inference profile, e.g. `us.anthropic.claude-…` |

`openai` covers the most ground, because "OpenAI-compatible" became the common language of model servers. The chunk 9 llama.cpp models were already this kind; now any number of them can be added without code.

## How it works

```
data/sre-assistant/models.json ──▶ ModelRegistry ──(first use: the provider's builder)──▶ ChatModel (cached)
        ▲        ▲                     │                                                        │
   Models panel  you, by hand          └── key {"env": NAME}: container env, then .env           ▼
  (/api/models)                                                          AssistantService: same system prompt,
                                                                         same 11 MCP tools, same trace
```

- **`ModelRegistry`** (new) holds the specs. It re-reads the file when it changes on disk, and builds a model's `ChatModel` the first time that model is used, with **the same `ToolCallingManager` and `ObservationRegistry`** for every one. That's why the tool loop, the trace, the `sre.tool` log and the Grafana panels work the same whichever model answers.
  - A built model is cached until its spec, or a key it uses, changes.
  - If a hand edit breaks the JSON, the app keeps the models it had and logs `WARN Can't read /data/models.json` until you fix the file.
- **The starters stay; their fixed models are gone.** `spring.ai.model.chat: none` switches off the Claude and Ollama beans the starters would make. What else they bring stays: Spring AI's tool-calling loop and the token metrics.
- **First start: the seed.** With no `models.json` yet, the app creates it from the settings it had before: `CLAUDE_MODEL`, `OLLAMA_*`, and each `LLAMACPP_*` server that has a URL. The llama.cpp models keep the levelled sampling from chunk 9 (temperature 1.0, top-p 0.95, top-k 20, min-p 0, presence penalty 0, `enable_thinking`), now as their own `options`. After that, those `.env` lines do nothing; delete `models.json` to seed again.

## Keys

A key is **either** a variable's name (`{"env": "OPENROUTER_API_KEY"}`) **or** the key itself, pasted (`{"value": "…"}`).

| | Name a variable | Paste it |
|---|---|---|
| Where the key lives | `.env` (gitignored), or your shell for variables compose passes (`ANTHROPIC_API_KEY`) | `data/sre-assistant/models.json` (gitignored), **in plain text** |
| Change it | edit `.env`: used on the next call, **no restart** (`.env` is mounted read-only at `/lab-env/.env` and read when the key is needed) | Models → Edit |
| What the page sees | `env OPENROUTER_API_KEY ✓` (or "not set") | `sk-a…b2c3`, masked. Saving the form with the mask unchanged keeps the stored key. |

The app reads only the variables models name. Your Artifactory credentials in the same `.env` are never looked up.

**Your Claude key and `make sre`:** `ANTHROPIC_API_KEY` lives in your shell, and compose passes it when **you** run `make sre`. A container started from a shell without it (mine, for instance) shows Claude as "No value for ANTHROPIC_API_KEY". Either run `make sre` yourself, or put the key in `.env`, which now takes effect without a restart.

## The page

- **The picker** is built from `/api/models`. A model added in the panel shows up at once. Every 30 s each model's status is refreshed with **cheap checks only**:

  | Provider | Check |
  |---|---|
  | Ollama | `/api/tags` |
  | OpenAI-compatible | `/models` |
  | Claude, Gemini | is there a key? |
  | Bedrock | are there credentials? |

  An OpenAI-compatible server without a key counts as ready, because local servers often need none. Only a 401 says it wants one.
- **Models panel:** one row per model with **Test**, **Edit** and **Delete**, plus **+ Add a model**:
  - The form changes with the provider.
  - **Discover** asks the provider which model ids it has (Ollama, OpenAI-compatible, Anthropic and Gemini; Bedrock has no such call in the runtime SDK, so type its id).
  - **Detect local models** asks Ollama which models you've pulled, and adds each one that isn't in the list yet as `<name> (Ollama)`. For example, `qwen3:14b` gets the id `qwen3-14b`. It asks at the default address and at any Ollama address already in the list. It skips embedding models, which can't chat, and never removes anything: pull a model, click, and it's in the picker.
  - **Save** runs **Test** straight away: one prompt, "Reply with the single word OK.", no tools. It shows the reply and the round-trip time, or the provider's own error (a bad key, an unknown model, no credentials). A few tokens, so a Claude test costs a fraction of a cent.
- **Compare:** tick *Compare*, tick several models, ask once.
  - The models answer **one after another**: the app runs one investigation at a time, and local models sharing a GPU would slow each other down and skew the timings.
  - The trace marks each run (`▶ 2 of 3: …`).
  - The answer area becomes a table (time, tool calls, tokens in/out, finish reason) with each answer underneath.
  - **Copy as Markdown** puts the table and the answers on the clipboard, ready for a docs page. That's the comparison Andrew did by hand in [docs/09](09-sre-assistant.md).

## The API (what the page uses)

```bash
curl -s localhost:18080/api/models | jq                         # every model + status (keys masked)
curl -s -X POST localhost:18080/api/models -H 'Content-Type: application/json' -d '{
  "id": "qwen-oai", "label": "Qwen via the OpenAI API", "provider": "openai",
  "model": "qwen3:14b", "baseUrl": "http://host.docker.internal:11434/v1" }'
curl -s -X POST localhost:18080/api/models/qwen-oai/test        # {"ok":true,"reply":"OK","ms":7319,...}
curl -s -X POST localhost:18080/api/models/discover -H 'Content-Type: application/json' \
  -d '{"provider":"ollama"}'                                    # {"models":["qwen3:14b"]}
curl -s -X POST localhost:18080/api/models/detect               # {"added":["llama4"],"skipped":[],"errors":[]}
curl -s -X PUT localhost:18080/api/models/qwen-oai -H 'Content-Type: application/json' -d '{...}'   # change, or rename
curl -s -X DELETE localhost:18080/api/models/qwen-oai
```

A bad spec gets a 400 with the reason, e.g. `{"error":"region: Bedrock needs one, e.g. us-east-1"}`.

With security on (chunk 10), every one of these needs a login, as the rest of the app does, and anyone logged in may edit the models. It's a lab; a real app would limit editing to an admin role.

## What we checked

| Check | Result |
|---|---|
| First start | `models.json` seeded with `claude` + `qwen`. In a throwaway container with two fake `LLAMACPP_*` URLs: exactly those two llama.cpp models, levelled options intact, `enable_thinking: false` honoured. |
| Test on `qwen` (Ollama) | `OK`, 18 s (a cold model; 7 s once warm) |
| Ollama through its OpenAI endpoint (`provider: openai`) | Discover found `qwen3:14b`, Test `OK`, and a **full investigation**: `list_members` called, answered, and `sre.tool model=qwen-openai` + `sre_questions_seconds_count{model="qwen-openai"}` appeared |
| Key named in `.env`, not in the container's env | read from `.env`: `set: true`, no restart |
| Pasted key | masked in the API and page; the real value stays in the file; saving the mask back keeps it |
| Gemini with a fake key | Test shows Google's own error: `API key not valid` |
| Bedrock with no credentials | the status hint, and Test shows the AWS SDK's credential chain error |
| Detect local models | adds the pulled `qwen3:14b` as `qwen3-14b` when it isn't listed; nothing when it is; a second click adds nothing |
| Hand edit / broken JSON / rename | picked up on the next request / old list kept + WARN / renamed in place |
| Comparison table + Markdown | checked in Node against the page's own functions (escaping, rows, the Markdown) |

**Not checked:**
- a real Gemini or Bedrock answer (needs your accounts)
- Claude in this chunk (needs your key: run `make sre`)
- compare clicked through in a browser, and the page with security on. With security on, the new calls send the CSRF header the same way `/api/ask` already does.

## Things to know

- **Sampling settings vs new models.** Spring AI 2.1 marks `temperature`/`topP` as deprecated in the Anthropic builder, and recent Claude models restrict sampling settings when thinking is on. Leave them empty for Claude unless you know the model takes them.
- **`toolCallingManager(...)` on the model builders is deprecated** in Spring AI 2.1 (the build warns). It still works, and `LlamaCppConfig` used it too. It's the one thing to revisit on the next Spring AI upgrade.
- **Pasted keys are plain text** in `data/sre-assistant/models.json`. That's fine for a gitignored lab folder; elsewhere, name a variable instead.
- **On Linux**, the app runs as uid 10001 and must be able to write `./data/sre-assistant`. Docker Desktop on a Mac doesn't care.

## Exercises

1. **Add a model in one minute.** Add Ollama's OpenAI endpoint as a second Qwen (`provider: openai`, base URL `http://host.docker.internal:11434/v1`). Then compare it with `qwen` on "Is the cluster healthy right now?". Same weights, two APIs: do the tool calls differ?
2. **Thinking on vs off.** Add `qwen` twice, once with `thinking: off`, and compare them on the 15-minute timeline question after a `make chaos`. How much time does thinking cost, and does it change the answer?
3. **A cloud model through OpenRouter:** `provider: openai`, base URL `https://openrouter.ai/api/v1`, key `{"env": "OPENROUTER_API_KEY"}`, then Discover. Hundreds of models behind one key.
4. **Edit the file by hand:** change a label in `data/sre-assistant/models.json` and watch the page pick it up within 30 s. Then break the JSON and read the app log.
