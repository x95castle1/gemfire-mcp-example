package com.example.gfmcp.sre;

import java.time.Duration;
import java.util.Map;

import io.micrometer.observation.ObservationRegistry;
import org.springframework.ai.model.tool.ToolCallingManager;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * The three models on the LAN: DaisyRose, Qwen 27b and OmniSRE, each served by its own llama.cpp
 * llama-server (one port each, same machine, same --api-key). llama-server speaks the OpenAI chat API,
 * so each is Spring AI's OpenAI chat model (official OpenAI Java SDK underneath) with a different base URL.
 *
 * Unlike Claude and the Ollama Qwen, these are built by hand: Spring AI's OpenAI starter configures
 * exactly one connection (spring.ai.openai.*) and we need three. So only the spring-ai-openai module
 * is on the classpath, not its starter, and the settings live under sre.llamacpp.* instead.
 *
 * Each model is off until its URL is set (LLAMACPP_BASE_URL, LLAMACPP_QWEN_BASE_URL,
 * LLAMACPP_OMNISRE_BASE_URL in .env). Its bean exists either way; AssistantService reports a model
 * without a URL as not set up and never calls it.
 *
 * Every request carries the same sampling settings and the same thinking switch. Each llama-server has
 * its own defaults for those (ours differ: one thinks by default, two don't), and a request that leaves
 * them out gets the server's. Then a comparison compares the servers' settings as much as the models.
 */
@Configuration
class LlamaCppConfig {

    @Bean
    OpenAiChatModel daisyrose(@Value("${sre.llamacpp.daisyrose.base-url}") String baseUrl,
                              @Value("${sre.llamacpp.daisyrose.model}") String model,
                              @Value("${sre.llamacpp.api-key:}") String apiKey,
                              @Value("${sre.llamacpp.enable-thinking}") boolean enableThinking,
                              ToolCallingManager toolCallingManager, ObservationRegistry observationRegistry) {
        return llamaCppModel(baseUrl, model, apiKey, enableThinking, toolCallingManager, observationRegistry);
    }

    @Bean
    OpenAiChatModel qwenLan(@Value("${sre.llamacpp.qwen.base-url}") String baseUrl,
                            @Value("${sre.llamacpp.qwen.model}") String model,
                            @Value("${sre.llamacpp.api-key:}") String apiKey,
                            @Value("${sre.llamacpp.enable-thinking}") boolean enableThinking,
                            ToolCallingManager toolCallingManager, ObservationRegistry observationRegistry) {
        return llamaCppModel(baseUrl, model, apiKey, enableThinking, toolCallingManager, observationRegistry);
    }

    @Bean
    OpenAiChatModel omnisre(@Value("${sre.llamacpp.omnisre.base-url}") String baseUrl,
                            @Value("${sre.llamacpp.omnisre.model}") String model,
                            @Value("${sre.llamacpp.api-key:}") String apiKey,
                            @Value("${sre.llamacpp.enable-thinking}") boolean enableThinking,
                            ToolCallingManager toolCallingManager, ObservationRegistry observationRegistry) {
        return llamaCppModel(baseUrl, model, apiKey, enableThinking, toolCallingManager, observationRegistry);
    }

    private static OpenAiChatModel llamaCppModel(String baseUrl, String model, String apiKey, boolean enableThinking,
                                                 ToolCallingManager toolCallingManager, ObservationRegistry observationRegistry) {
        return OpenAiChatModel.builder()
                .options(OpenAiChatOptions.builder()
                        .baseUrl(baseUrl)
                        .apiKey(apiKey)
                        .model(model)
                        // The same for the three models, whatever each server's own defaults are
                        .temperature(1.0)
                        .topP(0.95)
                        .presencePenalty(0.0)
                        // llama.cpp fields the OpenAI API doesn't have. enable_thinking goes to the model's
                        // chat template: whether the model reasons before each step.
                        .extraBody(Map.of(
                                "top_k", 20,
                                "min_p", 0,
                                "chat_template_kwargs", Map.of("enable_thinking", enableThinking)))
                        // Replies aren't streamed, and a long prompt takes minutes locally (default: 60s)
                        .timeout(Duration.ofMinutes(10))
                        // A failure should show up in the trace, not be retried for another 10 minutes
                        .maxRetries(0)
                        .build())
                .toolCallingManager(toolCallingManager)
                // The same registry as the other models: Spring AI's token metrics come from its observations
                .observationRegistry(observationRegistry)
                .build();
    }
}
