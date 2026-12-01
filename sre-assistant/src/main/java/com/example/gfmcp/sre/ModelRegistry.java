package com.example.gfmcp.sre;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

import com.anthropic.models.messages.OutputConfig;
import com.google.genai.Client;
import io.micrometer.observation.ObservationRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.anthropic.AnthropicChatModel;
import org.springframework.ai.anthropic.AnthropicChatOptions;
import org.springframework.ai.bedrock.converse.BedrockChatOptions;
import org.springframework.ai.bedrock.converse.BedrockProxyChatModel;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.google.genai.GoogleGenAiChatModel;
import org.springframework.ai.google.genai.GoogleGenAiChatOptions;
import org.springframework.ai.google.genai.common.GoogleGenAiThinkingLevel;
import org.springframework.ai.model.tool.ToolCallingManager;
import org.springframework.ai.ollama.OllamaChatModel;
import org.springframework.ai.ollama.api.OllamaApi;
import org.springframework.ai.ollama.api.OllamaChatOptions;
import org.springframework.ai.ollama.api.ThinkOption;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.AwsCredentialsProvider;
import software.amazon.awssdk.auth.credentials.DefaultCredentialsProvider;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.json.JsonMapper;

import static com.example.gfmcp.sre.ModelSpec.blank;

/**
 * Chunk 12: the models, as data. Until chunk 11 every model was a Spring bean fixed at startup (a starter,
 * or LlamaCppConfig), so a new one meant Java and a rebuild. Now a model is a ModelSpec in
 * data/sre-assistant/models.json, and its ChatModel is built here, with the provider's own builder, the
 * first time it's used.
 *
 *   - The file is the truth: the page's Models panel writes it, you can edit it by hand, and a change on
 *     disk is picked up on the next request (no restart).
 *   - First start, no file: it's seeded from the settings the app had before (CLAUDE_MODEL, OLLAMA_*,
 *     LLAMACPP_* in .env), so nothing is lost.
 *   - A ChatModel is cached until its spec, or a key it uses, changes.
 *   - Every model gets the same ToolCallingManager (Spring AI's tool loop) and ObservationRegistry (the
 *     token metrics), so whichever model answers, the tools, trace and Grafana panels work the same.
 */
@Component
public class ModelRegistry {

    static final List<String> PROVIDERS = List.of("anthropic", "ollama", "openai", "gemini", "bedrock");
    private static final Pattern ID = Pattern.compile("[a-z0-9][a-z0-9._-]{0,39}");
    private static final Pattern ENV_NAME = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");
    private static final String DEFAULT_OLLAMA = "http://host.docker.internal:11434";
    private static final String DEFAULT_OPENAI = "https://api.openai.com/v1";
    private static final Logger log = LoggerFactory.getLogger(ModelRegistry.class);

    private final Path file;
    private final Path envFile;
    private final Map<String, String> seed;
    private final ToolCallingManager toolCallingManager;
    private final ObservationRegistry observationRegistry;
    private final JsonMapper json = JsonMapper.builder().enable(SerializationFeature.INDENT_OUTPUT).build();

    private Map<String, ModelSpec> specs = new LinkedHashMap<>();
    private long loadedMtime = -1;

    private record Built(String fingerprint, ChatModel model) { }
    private final Map<String, Built> built = new ConcurrentHashMap<>();

    ModelRegistry(@Value("${sre.models-file:/data/models.json}") String file,
                  @Value("${sre.env-file:/lab-env/.env}") String envFile,
                  @Value("${CLAUDE_MODEL:claude-opus-5-5}") String claudeModel,
                  @Value("${OLLAMA_BASE_URL:" + DEFAULT_OLLAMA + "}") String ollamaBaseUrl,
                  @Value("${OLLAMA_MODEL:qwen3:14b}") String ollamaModel,
                  @Value("${LLAMACPP_ENABLE_THINKING:true}") String llamacppThinking,
                  @Value("${LLAMACPP_BASE_URL:}") String daisyroseUrl,
                  @Value("${LLAMACPP_MODEL:daisyrose-27b}") String daisyroseModel,
                  @Value("${LLAMACPP_QWEN_BASE_URL:}") String qwenLanUrl,
                  @Value("${LLAMACPP_QWEN_MODEL:qwen3.8-27b}") String qwenLanModel,
                  @Value("${LLAMACPP_OMNISRE_BASE_URL:}") String omnisreUrl,
                  @Value("${LLAMACPP_OMNISRE_MODEL:omnisre-27b}") String omnisreModel,
                  ToolCallingManager toolCallingManager, ObservationRegistry observationRegistry) {
        this.file = Path.of(file);
        this.envFile = Path.of(envFile);
        this.seed = Map.ofEntries(
                Map.entry("claudeModel", claudeModel), Map.entry("ollamaBaseUrl", ollamaBaseUrl),
                Map.entry("ollamaModel", ollamaModel), Map.entry("llamacppThinking", llamacppThinking),
                Map.entry("daisyroseUrl", daisyroseUrl), Map.entry("daisyroseModel", daisyroseModel),
                Map.entry("qwenLanUrl", qwenLanUrl), Map.entry("qwenLanModel", qwenLanModel),
                Map.entry("omnisreUrl", omnisreUrl), Map.entry("omnisreModel", omnisreModel));
        this.toolCallingManager = toolCallingManager;
        this.observationRegistry = observationRegistry;
    }

    // ── The specs: read, seed, save ──────────────────────────────────────────────────────────────

    /** All models, in the file's order. Re-reads the file if it changed on disk. */
    public synchronized List<ModelSpec> all() {
        reloadIfChanged();
        return List.copyOf(specs.values());
    }

    public synchronized ModelSpec find(String id) {
        reloadIfChanged();
        return id == null ? null : specs.get(id);
    }

    private void reloadIfChanged() {
        try {
            if (!Files.exists(file)) {
                specs = seedSpecs();
                save();
                log.info("No {} yet: created it with {} model(s) from the settings in .env", file, specs.size());
                return;
            }
            long mtime = Files.getLastModifiedTime(file).toMillis();
            if (mtime == loadedMtime) {
                return;
            }
            List<ModelSpec> list = json.readValue(file.toFile(), new TypeReference<List<ModelSpec>>() { });
            Map<String, ModelSpec> m = new LinkedHashMap<>();
            for (ModelSpec s : list) {
                if (s != null && s.id() != null) {
                    m.put(s.id(), s);
                }
            }
            specs = m;
            loadedMtime = mtime;
        } catch (Exception e) {
            // A hand edit that broke the JSON: keep what we had, and say why on every request until it's fixed
            log.warn("Can't read {} ({}); still using the models loaded before", file, e.getMessage());
        }
    }

    /** Adds a model, or replaces the one called {@code replaceId} (which may be renamed to spec.id()). */
    public synchronized ModelSpec put(String replaceId, ModelSpec spec) {
        reloadIfChanged();
        ModelSpec old = replaceId == null ? null : specs.get(replaceId);
        if (replaceId != null && old == null) {
            throw new IllegalArgumentException("No model called " + replaceId);
        }
        ModelSpec s = normalise(spec, old);
        validate(s);
        if (!s.id().equals(replaceId) && specs.containsKey(s.id())) {
            throw new IllegalArgumentException("There's already a model called " + s.id());
        }
        // Keep the order: a replaced model stays where it was, a new one goes last
        Map<String, ModelSpec> m = new LinkedHashMap<>();
        for (var e : specs.entrySet()) {
            m.put(e.getKey().equals(replaceId) ? s.id() : e.getKey(), e.getKey().equals(replaceId) ? s : e.getValue());
        }
        m.putIfAbsent(s.id(), s);
        specs = m;
        save();
        if (replaceId != null) {
            built.remove(replaceId);
        }
        return s;
    }

    /**
     * The "Detect local models" button: adds one model for each model Ollama has pulled that isn't in the
     * list yet. Asks Ollama at the default address and at every Ollama address already in the list.
     * Embedding models (nomic-embed-text...) are skipped: they can't chat. Nothing is ever removed.
     */
    public synchronized Map<String, Object> detectOllama() {
        reloadIfChanged();
        List<String> bases = new ArrayList<>(List.of(DEFAULT_OLLAMA));
        for (ModelSpec s : specs.values()) {
            String base = blank(s.baseUrl()) ? DEFAULT_OLLAMA : s.baseUrl();
            if (s.provider().equals("ollama") && !bases.contains(base)) {
                bases.add(base);
            }
        }
        List<String> added = new ArrayList<>();
        List<String> skipped = new ArrayList<>();
        List<String> errors = new ArrayList<>();
        for (String base : bases) {
            List<String> pulled;
            try {
                pulled = discover("ollama", base, null);
            } catch (Exception e) {
                errors.add("Ollama isn't reachable at " + base);
                continue;
            }
            for (String model : pulled) {
                if (model.contains("embed")) {
                    skipped.add(model + " (an embedding model)");
                    continue;
                }
                boolean known = specs.values().stream().anyMatch(s -> s.provider().equals("ollama")
                        && base.equals(blank(s.baseUrl()) ? DEFAULT_OLLAMA : s.baseUrl())
                        && withTag(s.model()).equals(withTag(model)));
                if (known) {
                    continue;
                }
                String id = freeId(model.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9._-]+", "-").replaceAll("^[^a-z0-9]+", ""));
                specs.put(id, new ModelSpec(id, model + " (Ollama)", "ollama", model, base, null, null, null, null,
                        "Added by Detect local models"));
                added.add(id);
            }
        }
        if (!added.isEmpty()) {
            save();
        }
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("added", added);
        r.put("skipped", skipped);
        r.put("errors", errors);
        return r;
    }

    /** Ollama treats "llama3" and "llama3:latest" as the same model. */
    private static String withTag(String model) {
        return model.contains(":") ? model : model + ":latest";
    }

    /** "qwen3:14b" becomes "qwen3-14b"; if that's taken, "qwen3-14b-2", and so on. */
    private String freeId(String base) {
        String b = base.isEmpty() ? "ollama" : base.length() > 36 ? base.substring(0, 36) : base;
        String id = b;
        for (int n = 2; specs.containsKey(id); n++) {
            id = b + "-" + n;
        }
        return id;
    }

    public synchronized void delete(String id) {
        reloadIfChanged();
        if (specs.remove(id) == null) {
            throw new IllegalArgumentException("No model called " + id);
        }
        built.remove(id);
        save();
    }

    private void save() {
        try {
            Files.createDirectories(file.toAbsolutePath().getParent());
            // Write a temp file, then rename it over the old one: a crash never leaves half a file
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            json.writeValue(tmp.toFile(), new ArrayList<>(specs.values()));
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            loadedMtime = Files.getLastModifiedTime(file).toMillis();
        } catch (IOException e) {
            throw new IllegalStateException("Couldn't save " + file + ": " + e.getMessage(), e);
        }
    }

    /** Trims, drops empty values, and keeps a stored secret when the page sends back its masked form. */
    private static ModelSpec normalise(ModelSpec s, ModelSpec old) {
        return new ModelSpec(trim(s.id()), trim(s.label()), trim(s.provider()), trim(s.model()), trim(s.baseUrl()),
                trim(s.region()),
                keepIfMasked(s.key(), old == null ? null : old.key()),
                keepIfMasked(s.secretKey(), old == null ? null : old.secretKey()),
                s.options(), trim(s.notes()));
    }

    private static ModelSpec.Secret keepIfMasked(ModelSpec.Secret in, ModelSpec.Secret old) {
        if (in == null || in.isEmpty()) {
            return null;
        }
        if (!blank(in.env())) {
            return new ModelSpec.Secret(in.env().trim(), null);
        }
        String v = in.value().trim();
        if (old != null && !blank(old.value()) && v.equals(mask(old.value()))) {
            return old;
        }
        return new ModelSpec.Secret(null, v);
    }

    private static void validate(ModelSpec s) {
        if (blank(s.id()) || !ID.matcher(s.id()).matches()) {
            throw new IllegalArgumentException("id: lower-case letters, digits, '.', '_' and '-', up to 40 characters");
        }
        if (!PROVIDERS.contains(s.provider())) {
            throw new IllegalArgumentException("provider: one of " + PROVIDERS);
        }
        if (blank(s.model())) {
            throw new IllegalArgumentException("model: the model's id at the provider, e.g. claude-opus-5-5 or qwen3:14b");
        }
        if (s.provider().equals("bedrock") && blank(s.region())) {
            throw new IllegalArgumentException("region: Bedrock needs one, e.g. us-east-1");
        }
        for (ModelSpec.Secret k : new ModelSpec.Secret[] {s.key(), s.secretKey()}) {
            if (k != null && k.env() != null && !ENV_NAME.matcher(k.env()).matches()) {
                throw new IllegalArgumentException("Not an environment variable name: " + k.env());
            }
        }
    }

    /** What the app had before chunk 12, as specs: Claude, the Ollama Qwen, and the LAN llama.cpp models that have a URL. */
    private Map<String, ModelSpec> seedSpecs() {
        Map<String, ModelSpec> m = new LinkedHashMap<>();
        m.put("claude", new ModelSpec("claude", "Claude", "anthropic", seed.get("claudeModel"), null, null,
                new ModelSpec.Secret("ANTHROPIC_API_KEY", null), null,
                new ModelSpec.Options(null, null, 16000, null, null, null, null, null), null));
        m.put("qwen", new ModelSpec("qwen", "Qwen (local Ollama)", "ollama", seed.get("ollamaModel"),
                seed.get("ollamaBaseUrl"), null, null, null, null, null));
        // The three llama.cpp servers, levelled as in LlamaCppConfig before: the same sampling and the same
        // thinking switch on every request, whatever each server's own defaults are (see docs/09)
        Map<String, Object> levelled = Map.of("top_k", 20, "min_p", 0, "presence_penalty", 0,
                "chat_template_kwargs", Map.of("enable_thinking", Boolean.parseBoolean(seed.get("llamacppThinking"))));
        ModelSpec.Options lan = new ModelSpec.Options(1.0, 0.95, null, 10, null, null, null, levelled);
        String[][] lanModels = {
                {"daisyrose", "DaisyRose (LAN llama.cpp)", "daisyroseUrl", "daisyroseModel"},
                {"qwen-lan", "Qwen 27b (LAN llama.cpp)", "qwenLanUrl", "qwenLanModel"},
                {"omnisre", "OmniSRE (LAN llama.cpp)", "omnisreUrl", "omnisreModel"}};
        for (String[] l : lanModels) {
            if (!blank(seed.get(l[2]))) {
                m.put(l[0], new ModelSpec(l[0], l[1], "openai", seed.get(l[3]), seed.get(l[2]), null,
                        new ModelSpec.Secret("LLAMACPP_API_KEY", null), null, lan, null));
            }
        }
        return m;
    }

    // ── Secrets ──────────────────────────────────────────────────────────────────────────────────

    /**
     * The secret's value, or null. An env reference is looked up in the container's environment first
     * (compose passes ANTHROPIC_API_KEY from your shell), then in .env (mounted read-only), at every call:
     * add a key to .env and it's used at once, no restart. Only the named variable is ever read.
     */
    String resolve(ModelSpec.Secret s) {
        if (s == null) {
            return null;
        }
        if (!blank(s.value())) {
            return s.value();
        }
        if (blank(s.env())) {
            return null;
        }
        String v = System.getenv(s.env());
        if (!blank(v)) {
            return v;
        }
        return fromEnvFile(s.env());
    }

    private String fromEnvFile(String name) {
        try {
            if (!Files.isReadable(envFile)) {
                return null;
            }
            String value = null;
            for (String line : Files.readAllLines(envFile)) {
                String l = line.strip();
                if (l.startsWith("export ")) {
                    l = l.substring(7).strip();
                }
                if (l.startsWith(name + "=")) {
                    value = l.substring(name.length() + 1).strip();   // the last one wins, as in a shell
                }
            }
            if (value != null && value.length() >= 2
                    && (value.startsWith("\"") && value.endsWith("\"") || value.startsWith("'") && value.endsWith("'"))) {
                value = value.substring(1, value.length() - 1);
            }
            return blank(value) ? null : value;
        } catch (IOException e) {
            return null;
        }
    }

    /** What the page may see of a pasted key: enough to recognise it, not enough to use it. */
    static String mask(String v) {
        if (v == null) {
            return null;
        }
        return v.length() <= 12 ? "••••" : v.substring(0, 4) + "…" + v.substring(v.length() - 4);
    }

    /** A spec as the page sees it: pasted keys masked, env keys with whether they're set. */
    Map<String, Object> view(ModelSpec s) {
        Map<String, Object> m = json.convertValue(s, new TypeReference<LinkedHashMap<String, Object>>() { });
        m.put("key", secretView(s.key()));
        m.put("secretKey", secretView(s.secretKey()));
        m.values().removeIf(Objects::isNull);
        return m;
    }

    private Map<String, Object> secretView(ModelSpec.Secret s) {
        if (s == null || s.isEmpty()) {
            return null;
        }
        Map<String, Object> m = new LinkedHashMap<>();
        if (!blank(s.env())) {
            m.put("env", s.env());
            m.put("set", resolve(s) != null);
        } else {
            m.put("value", mask(s.value()));
        }
        return m;
    }

    // ── Building a ChatModel ─────────────────────────────────────────────────────────────────────

    /** The ChatModel for this spec: built on first use, rebuilt when the spec or one of its keys changes. */
    public ChatModel chatModel(ModelSpec s) {
        String apiKey = resolve(s.key());
        String secret = resolve(s.secretKey());
        String fingerprint = s + "|" + Objects.hashCode(apiKey) + "|" + Objects.hashCode(secret);
        Built b = built.get(s.id());
        if (b != null && b.fingerprint().equals(fingerprint)) {
            return b.model();
        }
        ChatModel model = switch (s.provider()) {
            case "anthropic" -> anthropic(s, apiKey);
            case "ollama" -> ollama(s);
            case "openai" -> openai(s, apiKey);
            case "gemini" -> gemini(s, apiKey);
            case "bedrock" -> bedrock(s, apiKey, secret);
            default -> throw new IllegalArgumentException("Unknown provider: " + s.provider());
        };
        built.put(s.id(), new Built(fingerprint, model));
        return model;
    }

    private ChatModel anthropic(ModelSpec s, String apiKey) {
        ModelSpec.Options o = s.opts();
        var b = AnthropicChatOptions.builder()
                .model(s.model())
                .apiKey(apiKey)
                .maxTokens(o.maxTokens() != null ? o.maxTokens() : 16000);   // the API requires one
        if (!blank(s.baseUrl())) {
            b.baseUrl(s.baseUrl());
        }
        if (o.temperature() != null) {
            b.temperature(o.temperature());
        }
        if (o.topP() != null) {
            b.topP(o.topP());
        }
        if (o.timeoutMinutes() != null) {
            b.timeout(Duration.ofMinutes(o.timeoutMinutes()));
        }
        if (!blank(o.thinking())) {
            switch (o.thinking().toLowerCase(Locale.ROOT)) {
                case "adaptive", "on" -> b.thinkingAdaptive();
                case "off" -> b.thinkingDisabled();
                default -> throw new IllegalArgumentException("thinking for Claude: adaptive or off");
            }
        }
        if (!blank(o.effort())) {
            b.effort(OutputConfig.Effort.of(o.effort().toLowerCase(Locale.ROOT)));
        }
        return AnthropicChatModel.builder().options(b.build())
                .toolCallingManager(toolCallingManager).observationRegistry(observationRegistry).build();
    }

    private ChatModel ollama(ModelSpec s) {
        ModelSpec.Options o = s.opts();
        var b = OllamaChatOptions.builder().model(s.model());
        if (o.temperature() != null) {
            b.temperature(o.temperature());
        }
        if (o.topP() != null) {
            b.topP(o.topP());
        }
        if (o.maxTokens() != null) {
            b.numPredict(o.maxTokens());
        }
        if (o.numCtx() != null) {
            b.numCtx(o.numCtx());
        }
        if (!blank(o.thinking())) {
            switch (o.thinking().toLowerCase(Locale.ROOT)) {
                case "on", "true" -> b.thinkOption(ThinkOption.ThinkBoolean.ENABLED);
                case "off", "false" -> b.thinkOption(ThinkOption.ThinkBoolean.DISABLED);
                case "low" -> b.thinkLow();
                case "medium" -> b.thinkMedium();
                case "high" -> b.thinkHigh();
                default -> throw new IllegalArgumentException("thinking for Ollama: on, off, low, medium or high");
            }
        }
        OllamaApi api = OllamaApi.builder().baseUrl(blank(s.baseUrl()) ? DEFAULT_OLLAMA : s.baseUrl()).build();
        return OllamaChatModel.builder().ollamaApi(api).options(b.build())
                .toolCallingManager(toolCallingManager).observationRegistry(observationRegistry).build();
    }

    /** OpenAI itself, or any server that speaks its chat API: llama.cpp, LM Studio, vLLM, OpenRouter... */
    private ChatModel openai(ModelSpec s, String apiKey) {
        ModelSpec.Options o = s.opts();
        var b = OpenAiChatOptions.builder()
                .baseUrl(blank(s.baseUrl()) ? DEFAULT_OPENAI : s.baseUrl())
                // The SDK insists on a key; a local server without --api-key ignores whatever we send
                .apiKey(blank(apiKey) ? "none" : apiKey)
                .model(s.model())
                // Replies aren't streamed, and a long prompt takes minutes on a local GPU (the SDK's default: 60 s)
                .timeout(Duration.ofMinutes(o.timeoutMinutes() != null ? o.timeoutMinutes() : 10))
                // A failure should show up in the trace, not be retried for another 10 minutes
                .maxRetries(0);
        if (o.temperature() != null) {
            b.temperature(o.temperature());
        }
        if (o.topP() != null) {
            b.topP(o.topP());
        }
        if (o.maxTokens() != null) {
            b.maxTokens(o.maxTokens());
        }
        if (!blank(o.effort())) {
            b.reasoningEffort(o.effort());
        }
        if (o.extraBody() != null && !o.extraBody().isEmpty()) {
            b.extraBody(o.extraBody());
        }
        return OpenAiChatModel.builder().options(b.build())
                .toolCallingManager(toolCallingManager).observationRegistry(observationRegistry).build();
    }

    private ChatModel gemini(ModelSpec s, String apiKey) {
        if (blank(apiKey)) {
            throw new IllegalStateException("No API key for Gemini");
        }
        ModelSpec.Options o = s.opts();
        var b = GoogleGenAiChatOptions.builder().model(s.model());
        if (o.temperature() != null) {
            b.temperature(o.temperature());
        }
        if (o.topP() != null) {
            b.topP(o.topP());
        }
        if (o.maxTokens() != null) {
            b.maxOutputTokens(o.maxTokens());
        }
        if (!blank(o.thinking())) {
            b.thinkingLevel(GoogleGenAiThinkingLevel.valueOf(o.thinking().toUpperCase(Locale.ROOT)));
        }
        // The Gemini Developer API (an API key from aistudio.google.com), not Vertex AI
        Client client = Client.builder().apiKey(apiKey).build();
        return GoogleGenAiChatModel.builder().genAiClient(client).options(b.build())
                .toolCallingManager(toolCallingManager).observationRegistry(observationRegistry).build();
    }

    private ChatModel bedrock(ModelSpec s, String accessKeyId, String secretAccessKey) {
        ModelSpec.Options o = s.opts();
        var b = BedrockChatOptions.builder().model(s.model());
        if (o.temperature() != null) {
            b.temperature(o.temperature());
        }
        if (o.topP() != null) {
            b.topP(o.topP());
        }
        if (o.maxTokens() != null) {
            b.maxTokens(o.maxTokens());
        }
        // Both keys given: use them. Otherwise AWS's usual chain (AWS_ACCESS_KEY_ID/AWS_SECRET_ACCESS_KEY in the
        // container's environment, ...)
        AwsCredentialsProvider credentials = !blank(accessKeyId) && !blank(secretAccessKey)
                ? StaticCredentialsProvider.create(AwsBasicCredentials.create(accessKeyId, secretAccessKey))
                : DefaultCredentialsProvider.builder().build();
        return BedrockProxyChatModel.builder()
                .region(Region.of(s.region()))
                .credentialsProvider(credentials)
                .timeout(Duration.ofMinutes(o.timeoutMinutes() != null ? o.timeoutMinutes() : 10))
                .options(b.build())
                .toolCallingManager(toolCallingManager).observationRegistry(observationRegistry).build();
    }

    // ── Is it usable right now? ──────────────────────────────────────────────────────────────────

    /** {model, available, hint}: cheap checks only. Nothing here costs money or tokens. */
    public Map<String, Object> status(ModelSpec s) {
        boolean available = false;
        String hint;
        String apiKey = resolve(s.key());
        String keyName = s.key() != null && !blank(s.key().env()) ? s.key().env() : null;
        String noKey = keyName != null
                ? "No value for " + keyName + ": add it to .env (it's read at once, no restart), or paste a key in Models → Edit"
                : "No API key: Models → Edit, and paste one or name an env var";
        switch (s.provider()) {
            case "anthropic", "gemini" -> {
                available = apiKey != null;
                hint = available ? "" : noKey;
            }
            case "bedrock" -> {
                boolean keys = apiKey != null && resolve(s.secretKey()) != null;
                boolean envKeys = !blank(System.getenv("AWS_ACCESS_KEY_ID"));
                available = keys || envKeys;
                hint = available ? "" : "No AWS credentials: set the access key id and secret in Models → Edit (pasted or env vars)";
            }
            case "ollama" -> {
                String base = blank(s.baseUrl()) ? DEFAULT_OLLAMA : s.baseUrl();
                try {
                    List<String> ids = discover("ollama", base, null);
                    available = ids.contains(s.model()) || ids.contains(s.model() + ":latest");
                    hint = available ? "" : "Ollama is running but doesn't have " + s.model() + ": ollama pull " + s.model();
                } catch (Exception e) {
                    hint = "Ollama isn't reachable at " + base + ". On your Mac: brew install ollama, start it, then: ollama pull " + s.model();
                }
            }
            case "openai" -> {
                // A missing key isn't fatal here: a local server (llama.cpp without --api-key, LM Studio...)
                // needs none. Only a 401 says it does.
                String base = blank(s.baseUrl()) ? DEFAULT_OPENAI : s.baseUrl();
                try {
                    available = discover("openai", base, apiKey).contains(s.model());
                    hint = available ? "" : "The server at " + base + " is running but doesn't serve " + s.model()
                            + " (Models → Edit → Discover lists what it has)";
                } catch (HttpClientErrorException.Unauthorized e) {
                    hint = apiKey == null ? "The server at " + base + " wants an API key. " + noKey
                            : "The server at " + base + " rejected the API key";
                } catch (Exception e) {
                    hint = "Nothing reachable at " + base + " (" + e.getClass().getSimpleName() + ")";
                }
            }
            default -> hint = "Unknown provider " + s.provider();
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("available", available);
        m.put("hint", hint);
        return m;
    }

    /**
     * The model ids a provider offers, for the page's dropdown. Free calls only (they list models, no tokens).
     * Bedrock has no such call in the runtime SDK we use: type its model id.
     */
    public List<String> discover(String provider, String baseUrl, String apiKey) {
        List<String> ids = new ArrayList<>();
        switch (provider) {
            case "ollama" -> {
                Map<?, ?> r = probe().get().uri((blank(baseUrl) ? DEFAULT_OLLAMA : baseUrl) + "/api/tags")
                        .retrieve().body(Map.class);
                for (Object o : list(r, "models")) {
                    ids.add(String.valueOf(((Map<?, ?>) o).get("name")));
                }
            }
            case "openai" -> {
                Map<?, ?> r = probe().get().uri((blank(baseUrl) ? DEFAULT_OPENAI : baseUrl) + "/models")
                        .headers(h -> {
                            if (!blank(apiKey)) {
                                h.setBearerAuth(apiKey);
                            }
                        })
                        .retrieve().body(Map.class);
                for (Object o : list(r, "data")) {
                    ids.add(String.valueOf(((Map<?, ?>) o).get("id")));
                }
            }
            case "anthropic" -> {
                requireKey(apiKey);
                Map<?, ?> r = probe().get().uri((blank(baseUrl) ? "https://api.anthropic.com" : baseUrl) + "/v1/models?limit=100")
                        .header("x-api-key", apiKey).header("anthropic-version", "2023-06-01")
                        .retrieve().body(Map.class);
                for (Object o : list(r, "data")) {
                    ids.add(String.valueOf(((Map<?, ?>) o).get("id")));
                }
            }
            case "gemini" -> {
                requireKey(apiKey);
                Map<?, ?> r = probe().get().uri("https://generativelanguage.googleapis.com/v1beta/models?pageSize=1000")
                        .header("x-goog-api-key", apiKey)
                        .retrieve().body(Map.class);
                for (Object o : list(r, "models")) {
                    Map<?, ?> m = (Map<?, ?>) o;
                    Object methods = m.get("supportedGenerationMethods");
                    if (methods instanceof List<?> l && l.contains("generateContent")) {
                        ids.add(String.valueOf(m.get("name")).replaceFirst("^models/", ""));
                    }
                }
            }
            default -> {
                // bedrock: nothing to list
            }
        }
        return ids;
    }

    private static void requireKey(String apiKey) {
        if (blank(apiKey)) {
            throw new IllegalStateException("Listing the models needs the API key: set it first");
        }
    }

    private static List<?> list(Map<?, ?> r, String field) {
        return r != null && r.get(field) instanceof List<?> l ? l : List.of();
    }

    /**
     * Gives up quickly, so an unreachable server doesn't hang the page. (These timeouts don't cover the
     * name lookup: a host name that doesn't resolve still takes its time.) HttpURLConnection, not Reactor
     * Netty: Netty sends every *.localhost name to 127.0.0.1 (see SecurityConfig).
     */
    private static RestClient probe() {
        SimpleClientHttpRequestFactory rf = new SimpleClientHttpRequestFactory();
        rf.setConnectTimeout(Duration.ofSeconds(2));
        rf.setReadTimeout(Duration.ofSeconds(5));
        return RestClient.builder().requestFactory(rf).build();
    }

    private static String trim(String s) {
        return blank(s) ? null : s.trim();
    }
}
