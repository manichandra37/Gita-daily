package app.gitadaily;

import com.anthropic.client.AnthropicClient;
import com.anthropic.client.okhttp.AnthropicOkHttpClient;
import com.anthropic.models.beta.AnthropicBeta;
import com.anthropic.models.beta.messages.BetaMessage;
import com.anthropic.models.beta.messages.BetaOutputConfig;
import com.anthropic.models.beta.messages.MessageCreateParams;
import java.time.Duration;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/** Explanations from the Claude API. Each verse + language is generated once and then cached in the database. */
@Service
public class ClaudeExplainer implements Explainer {

    static final String SYSTEM_PROMPT = """
            You explain verses of the Bhagavad Gita to busy people who have one minute.
            Write in {LANGUAGE_NAME}, in its own script, in plain everyday words a 15-year-old understands.
            Use this shape, no headings:
            1. One or two sentences on what the verse says, in simple words.
            2. One example from modern life (work, family, studies, phone, money).
            3. One small thing the reader can try today.
            Keep it under 120 words. Don't preach, don't promise results, and give no medical, psychological or legal advice.
            If the verse is about war, caste or ritual, say in one sentence what it meant in its time, then give the lesson people take from it today.
            Never present death, giving up, or harming oneself or anyone else as an answer to suffering.""";

    private final AnthropicClient client;
    private final String model;

    public ClaudeExplainer(@Value("${app.ai.api-key}") String apiKey,
                           @Value("${app.ai.base-url}") String baseUrl,
                           @Value("${app.ai.model}") String model) {
        this.model = model;
        this.client = buildClient(apiKey, baseUrl);
    }

    /** The Claude API client, or null when no API key is set. Shared by the explanations and the chat. */
    static AnthropicClient buildClient(String apiKey, String baseUrl) {
        if (apiKey == null || apiKey.isBlank()) return null;
        apiKey = apiKey.strip();
        // The key goes in the classic x-api-key header, so the SDK adds no other credential.
        var b = AnthropicOkHttpClient.builder().apiKey(apiKey).putHeader("x-api-key", apiKey)
                .timeout(Duration.ofSeconds(60)).maxRetries(2);
        if (baseUrl != null && !baseUrl.isBlank()) b.baseUrl(baseUrl);
        return b.build();
    }

    /** The text of a reply, or Refused when the model declined. */
    static String text(BetaMessage msg) {
        if (msg.stopReason().map(r -> r.toString().equals("refusal")).orElse(false)) throw new Refused();
        return msg.content().stream()
                .flatMap(b -> b.text().stream())
                .map(t -> t.text())
                .collect(Collectors.joining())
                .trim();
    }

    @Override
    public boolean configured() { return client != null; }

    @Override
    public Result explain(Verses.Verse v, String languageName) {
        MessageCreateParams params = MessageCreateParams.builder()
                .model(model)
                .maxTokens(4000L)
                .outputConfig(BetaOutputConfig.builder().effort(BetaOutputConfig.Effort.LOW).build())
                .system(SYSTEM_PROMPT.replace("{LANGUAGE_NAME}", languageName))
                .addUserMessage("Verse " + v.id() + "\nSanskrit: " + v.sanskrit()
                        + "\nEnglish (Annie Besant, 1922): " + v.english()
                        + "\nExplain it in " + languageName + ".")
                // If the model declines, the API retries the same request on another model.
                .fallbacksDefault()
                .addBeta(AnthropicBeta.SERVER_SIDE_FALLBACK_2026_07_01)
                .build();
        BetaMessage msg = client.beta().messages().create(params);
        String body = text(msg);
        if (body.isEmpty()) throw new IllegalStateException("empty explanation");
        return new Result(body, msg.model().toString());
    }
}
