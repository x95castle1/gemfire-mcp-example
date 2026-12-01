package com.example.gfmcp.sre;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.client.OAuth2AuthorizeRequest;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClient;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClientManager;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 *   POST /api/ask      {question, model: a model id} -> a stream of events (text/event-stream)
 *   GET  /api/models   every model, and whether it's usable right now (keys masked)
 * Chunk 12, the models are data (ModelRegistry, saved in data/sre-assistant/models.json):
 *   POST   /api/models               add one (a ModelSpec as JSON)
 *   PUT    /api/models/{id}          change one (a masked key sent back as it was keeps the stored key)
 *   DELETE /api/models/{id}          remove one
 *   POST   /api/models/{id}/test     one tiny prompt, no tools: does it answer, and how fast
 *   POST   /api/models/discover      {provider, baseUrl, key, id?} -> the model ids that provider offers
 *   POST   /api/models/detect        add every model Ollama has pulled that isn't in the list yet
 *   GET  /api/session  the JSON-RPC sent outside questions (startup: initialize, tools/list)
 *   GET  /api/tools    the MCP tools exactly as the model is given them
 *   GET  /api/me       who is logged in (chunk 10b; "security": false when it's off)
 * The page at / (static/index.html) uses these.
 */
@RestController
class AssistantController {

    record Ask(String question, String model) { }

    private final AssistantService assistant;
    private final ModelRegistry registry;
    private final TraceHub trace;
    private final McpTokens tokens;
    private final ObjectProvider<OAuth2AuthorizedClientManager> clients;

    AssistantController(AssistantService assistant, ModelRegistry registry, TraceHub trace, McpTokens tokens,
                        ObjectProvider<OAuth2AuthorizedClientManager> clients) {
        this.assistant = assistant;
        this.registry = registry;
        this.trace = trace;
        this.tokens = tokens;
        this.clients = clients;
    }

    @PostMapping(path = "/api/ask", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    SseEmitter ask(@RequestBody Ask ask, Authentication auth, HttpServletRequest request, HttpServletResponse response) {
        SseEmitter emitter = new SseEmitter(15 * 60 * 1000L);   // investigations can take minutes
        TraceHub.Investigation inv = trace.begin(emitter);
        if (inv == null) {
            try {
                emitter.send(SseEmitter.event().name("error").data(Map.of("type", "error",
                        "message", "Another investigation is still running; wait for it to finish.")));
            } catch (Exception ignored) {
            }
            emitter.complete();
            return emitter;
        }
        if (tokens.securityOn() && !onBehalfOf(inv, auth, request, response)) {
            trace.send(inv, "done", Map.of());
            trace.end(inv);
            emitter.complete();
            return emitter;
        }
        Thread.ofVirtual().name("investigation").start(() -> {
            try {
                assistant.investigate(inv, ask.question() == null ? "" : ask.question().trim(), ask.model());
            } finally {
                trace.send(inv, "done", Map.of());
                trace.end(inv);
                emitter.complete();
            }
        });
        return emitter;
    }

    /**
     * Chunk 10b: mint the MCP token for this question, in the asker's name. Done here, on the request
     * thread, because that's where the login (the HTTP session) is; the investigation thread only
     * reads the result from the Investigation.
     */
    private boolean onBehalfOf(TraceHub.Investigation inv, Authentication auth,
                               HttpServletRequest request, HttpServletResponse response) {
        try {
            OAuth2AuthorizedClient login = clients.getObject().authorize(
                    OAuth2AuthorizeRequest.withClientRegistrationId("keycloak").principal(auth)
                            .attribute(HttpServletRequest.class.getName(), request)
                            .attribute(HttpServletResponse.class.getName(), response)
                            .build());
            McpTokens.Exchanged mcp = tokens.exchange(login.getAccessToken().getTokenValue(), auth.getName());
            inv.user = auth.getName();
            inv.mcpToken = mcp;
            Map<String, Object> ev = new LinkedHashMap<>();
            ev.put("user", mcp.user());
            ev.put("audience", mcp.audience());
            ev.put("scope", mcp.scope());
            ev.put("expiresAt", mcp.expiresAt().toString());
            trace.send(inv, "token_exchange", ev);
            return true;
        } catch (Exception e) {
            trace.send(inv, "error", Map.of("message", "Couldn't get an MCP token for " + auth.getName()
                    + " (token exchange with Keycloak): " + e.getMessage()));
            return false;
        }
    }

    @GetMapping("/api/me")
    Map<String, Object> me(Authentication auth) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("security", tokens.securityOn());
        m.put("user", tokens.securityOn() && auth != null ? auth.getName() : null);
        return m;
    }

    @GetMapping("/api/models")
    List<Map<String, Object>> models() {
        return assistant.models();
    }

    @PostMapping("/api/models")
    Map<String, Object> addModel(@RequestBody ModelSpec spec) {
        return registry.view(registry.put(null, spec));
    }

    @PutMapping("/api/models/{id}")
    Map<String, Object> changeModel(@PathVariable String id, @RequestBody ModelSpec spec) {
        return registry.view(registry.put(id, spec));
    }

    @DeleteMapping("/api/models/{id}")
    Map<String, Object> deleteModel(@PathVariable String id) {
        registry.delete(id);
        return Map.of("deleted", id);
    }

    @PostMapping("/api/models/{id}/test")
    Map<String, Object> testModel(@PathVariable String id) {
        return assistant.test(id);
    }

    @PostMapping("/api/models/detect")
    Map<String, Object> detect() {
        return registry.detectOllama();
    }

    record Discover(String provider, String baseUrl, ModelSpec.Secret key, String id) { }

    @PostMapping("/api/models/discover")
    Map<String, Object> discover(@RequestBody Discover d) {
        // The form shows a stored key masked; then use the stored one (the model being edited is d.id)
        ModelSpec.Secret key = d.key();
        ModelSpec stored = d.id() == null ? null : registry.find(d.id());
        if (stored != null && stored.key() != null && key != null && key.value() != null
                && key.value().equals(ModelRegistry.mask(stored.key().value()))) {
            key = stored.key();
        }
        try {
            return Map.of("models", registry.discover(d.provider(), d.baseUrl(), registry.resolve(key)));
        } catch (Exception e) {
            return Map.of("models", List.of(), "error", e.getClass().getSimpleName() + ": " + e.getMessage());
        }
    }

    /** A bad spec (or an unknown id) is the caller's mistake: 400 with the reason, for the page to show. */
    @ExceptionHandler(IllegalArgumentException.class)
    ResponseEntity<Map<String, Object>> badRequest(IllegalArgumentException e) {
        return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
    }

    @GetMapping("/api/tools")
    List<Map<String, Object>> tools() {
        return assistant.toolDefinitions();
    }

    @GetMapping("/api/session")
    List<Map<String, Object>> session() {
        return trace.sessionLog();
    }
}
