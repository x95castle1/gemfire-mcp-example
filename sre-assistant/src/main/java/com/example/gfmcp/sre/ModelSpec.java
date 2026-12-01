package com.example.gfmcp.sre;

import java.util.Map;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * Chunk 12: one model the assistant can use, as data. Saved in data/sre-assistant/models.json and
 * edited in the page's Models panel (or by hand); ModelRegistry turns it into a Spring AI ChatModel.
 *
 * @param id        the key used everywhere (/api/ask's "model", the Prometheus "model" tag, the sre.tool log)
 * @param provider  anthropic | ollama | openai | gemini | bedrock ("openai" = anything speaking the OpenAI API)
 * @param model     the model's id at that provider (claude-opus-5-5, qwen3:14b, gemini-3-pro, ...)
 * @param baseUrl   optional: anthropic and openai have a default, ollama defaults to the Mac's; unused for gemini/bedrock
 * @param region    bedrock only (us-east-1, ...)
 * @param key       the API key (bedrock: the access key id), or null: none needed
 * @param secretKey bedrock only: the secret access key
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ModelSpec(String id, String label, String provider, String model, String baseUrl, String region,
                        Secret key, Secret secretKey, Options options, String notes) {

    /**
     * Where a secret comes from: the name of an environment variable (looked up in the container's
     * environment, then in .env, at the moment it's used), or the value itself, pasted in the page.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Secret(String env, String value) {
        boolean isEmpty() {
            return blank(env) && blank(value);
        }
    }

    /**
     * Per-model settings, all optional (null: the provider's or the server's own default).
     *
     * @param thinking  anthropic: adaptive | off; ollama: on | off | low | medium | high; gemini: minimal | low | medium | high
     * @param effort    anthropic: low | medium | high | xhigh | max; openai: the reasoning_effort field
     * @param numCtx    ollama: the context window in tokens
     * @param extraBody openai: extra JSON fields sent with every request (llama.cpp's top_k, min_p, chat_template_kwargs...)
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Options(Double temperature, Double topP, Integer maxTokens, Integer timeoutMinutes,
                          String thinking, String effort, Integer numCtx, Map<String, Object> extraBody) {
        static final Options NONE = new Options(null, null, null, null, null, null, null, null);
    }

    Options opts() {
        return options == null ? Options.NONE : options;
    }

    String labelOrId() {
        return blank(label) ? id : label;
    }

    static boolean blank(String s) {
        return s == null || s.isBlank();
    }
}
