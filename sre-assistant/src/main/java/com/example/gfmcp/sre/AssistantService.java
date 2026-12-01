package com.example.gfmcp.sre;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * The assistant: one question in, an investigation out.
 *
 * The model is chosen per question, by id, from ModelRegistry (chunk 12: models are data you add and
 * change at runtime). Whichever model it is, it gets exactly the same system prompt and the same MCP
 * tools, so the same question can be put to several models and the answers compared.
 *
 * Spring AI runs the tool loop: it sends the question plus the tool definitions (from the MCP
 * server's tools/list), and each time the model answers with a tool call it runs the matching
 * ToolCallback (which does an MCP tools/call), feeds the result back, and repeats until the model
 * answers in plain text.
 */
@Service
public class AssistantService {

    static final String SYSTEM_PROMPT = """
            You are an SRE assistant for a small VMware Tanzu GemFire lab: one locator and three servers
            (server-1, server-2, server-3) running in Docker, with a workload generating traffic.
            Your tools come from the GemFire MCP server. They read live cluster state from the locator's
            Management REST API, and statistics and logs history from a telemetry store. All of them are
            read-only: you cannot change the cluster.

            Investigate with the tools before answering; don't guess. When you describe what happened,
            give a timeline in UTC and the evidence for each claim (a log line, a stat value, a health
            check). If the tools contradict each other, say so and explain which you trust and why.
            If you couldn't check something, say that. Keep the answer readable: a short summary first,
            then the details.
            """;

    private final ModelRegistry registry;
    private final List<ToolCallbackProvider> mcpTools;
    private final TraceHub trace;
    private final int maxToolCalls;
    private final MeterRegistry meters;

    AssistantService(ModelRegistry registry, List<ToolCallbackProvider> mcpTools, TraceHub trace,
                     @Value("${sre.max-tool-calls:25}") int maxToolCalls, MeterRegistry meters) {
        this.registry = registry;
        this.mcpTools = mcpTools;
        this.trace = trace;
        this.maxToolCalls = maxToolCalls;
        this.meters = meters;
    }

    /** Every model (chunk 12: data, see ModelRegistry), each with whether it can be used right now and if not, why. */
    public List<Map<String, Object>> models() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (ModelSpec s : registry.all()) {
            Map<String, Object> m = registry.view(s);
            m.putAll(registry.status(s));
            out.add(m);
        }
        return out;
    }

    /**
     * Chunk 12: the cheapest real call: one short prompt, no tools. Proves the URL, the key and the
     * model id all work, and how long a round trip takes. A handful of tokens.
     */
    public Map<String, Object> test(String id) {
        ModelSpec s = registry.find(id);
        if (s == null) {
            throw new IllegalArgumentException("No model called " + id);
        }
        Map<String, Object> r = new LinkedHashMap<>();
        long t0 = System.nanoTime();
        try {
            ChatResponse response = ChatClient.create(registry.chatModel(s)).prompt()
                    .user("Reply with the single word OK.")
                    .call().chatResponse();
            r.put("ok", true);
            r.put("reply", response == null || response.getResult() == null ? "" : response.getResult().getOutput().getText());
            if (response != null && response.getMetadata() != null) {
                r.put("modelId", response.getMetadata().getModel());
                Usage u = response.getMetadata().getUsage();
                if (u != null) {
                    r.put("promptTokens", u.getPromptTokens());
                    r.put("completionTokens", u.getCompletionTokens());
                }
            }
        } catch (Exception e) {
            r.put("ok", false);
            r.put("error", describe(e));
        }
        r.put("ms", (System.nanoTime() - t0) / 1_000_000);
        return r;
    }

    private static String describe(Exception e) {
        Throwable root = e;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        return e.getClass().getSimpleName() + ": " + e.getMessage()
                + (root != e ? "\nCause: " + root.getClass().getSimpleName() + ": " + root.getMessage() : "");
    }

    /** The MCP tools exactly as the model is given them: name, description, JSON schema of the input. */
    public List<Map<String, Object>> toolDefinitions() {
        List<Map<String, Object>> defs = new ArrayList<>();
        for (ToolCallbackProvider provider : mcpTools) {
            for (ToolCallback tool : provider.getToolCallbacks()) {
                Map<String, Object> d = new LinkedHashMap<>();
                d.put("name", tool.getToolDefinition().name());
                d.put("description", tool.getToolDefinition().description());
                d.put("inputSchema", tool.getToolDefinition().inputSchema());
                defs.add(d);
            }
        }
        return defs;
    }

    /** Runs one investigation, reporting every step to the trace. Blocks until done. */
    public void investigate(TraceHub.Investigation inv, String question, String modelKey) {
        ModelSpec spec = registry.find(modelKey);
        if (spec == null) {
            trace.send(inv, "error", Map.of("message", "No model called '" + modelKey + "'. Pick one, or add it under Models."));
            return;
        }
        String modelName = spec.id();
        Map<String, Object> status = registry.status(spec);
        trace.send(inv, "question", Map.of("question", question, "model", modelName,
                "modelId", spec.model(), "provider", spec.provider()));

        if (!Boolean.TRUE.equals(status.get("available"))) {
            trace.send(inv, "error", Map.of("message", spec.labelOrId() + " is not available. " + status.get("hint")));
            return;
        }

        // The MCP tools, each wrapped so its calls show up in the trace (and in the sre.tool log)
        List<ToolCallback> tools = new ArrayList<>();
        for (ToolCallbackProvider provider : mcpTools) {
            for (ToolCallback tool : provider.getToolCallbacks()) {
                tools.add(new TracingToolCallback(tool, modelName, trace, inv, maxToolCalls, meters));
            }
        }
        trace.send(inv, "tools", Map.of("count", tools.size(),
                "names", tools.stream().map(t -> t.getToolDefinition().name()).toList()));

        ChatModel chatModel;
        try {
            chatModel = registry.chatModel(spec);
        } catch (Exception e) {
            trace.send(inv, "error", Map.of("message", "Couldn't set up " + spec.labelOrId() + ": " + describe(e)));
            return;
        }
        String outcome = "error";
        try {
            ChatResponse response = ChatClient.create(chatModel).prompt()
                    .system(SYSTEM_PROMPT)
                    // The current time goes in the user turn, not the system prompt: the model needs it
                    // to turn "the last 15 minutes" into a time window, and keeping it out of the system
                    // prompt keeps that part identical (cacheable) across questions.
                    .user("Current time (UTC): " + Instant.now().truncatedTo(ChronoUnit.SECONDS) + "\n\n" + question)
                    .toolCallbacks(tools)
                    .call()
                    .chatResponse();

            String answer = response == null || response.getResult() == null ? ""
                    : response.getResult().getOutput().getText();
            String finish = response == null || response.getResult() == null ? null
                    : response.getResult().getMetadata().getFinishReason();
            if ("refusal".equalsIgnoreCase(String.valueOf(finish))) {
                trace.send(inv, "error", Map.of("message", "The model declined to answer (stop reason: refusal). Try rephrasing the question."));
            }
            trace.send(inv, "answer", Map.of("text", answer == null ? "" : answer));

            Map<String, Object> usage = new LinkedHashMap<>();
            usage.put("model", modelName);
            usage.put("provider", spec.provider());
            usage.put("modelId", response != null && response.getMetadata() != null ? response.getMetadata().getModel() : "");
            Usage u = response == null || response.getMetadata() == null ? null : response.getMetadata().getUsage();
            if (u != null) {
                usage.put("promptTokens", u.getPromptTokens());
                usage.put("completionTokens", u.getCompletionTokens());
                usage.put("totalTokens", u.getTotalTokens());
            }
            usage.put("toolCalls", inv.toolCalls);
            usage.put("finishReason", finish);
            trace.send(inv, "usage", usage);
            outcome = "answered";
        } catch (Exception e) {
            trace.send(inv, "error", Map.of("message", describe(e)));
        } finally {
            // Prometheus: sre_questions_seconds_{count,sum}{model,outcome}: how many, and how long they took
            Timer.builder("sre.questions").description("Questions answered by the assistant")
                    .tag("model", modelName).tag("outcome", outcome)
                    .register(meters).record(java.time.Duration.ofMillis(inv.elapsedMs()));
        }
    }
}
