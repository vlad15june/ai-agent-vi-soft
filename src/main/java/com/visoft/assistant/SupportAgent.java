package com.visoft.assistant;

import com.anthropic.client.AnthropicClient;
import com.anthropic.models.beta.AnthropicBeta;
import com.anthropic.models.beta.messages.BetaCacheControlEphemeral;
import com.anthropic.models.beta.messages.BetaContentBlock;
import com.anthropic.models.beta.messages.BetaContentBlockParam;
import com.anthropic.models.beta.messages.BetaMessage;
import com.anthropic.models.beta.messages.BetaMessageParam;
import com.anthropic.models.beta.messages.BetaOutputConfig;
import com.anthropic.models.beta.messages.BetaStopReason;
import com.anthropic.models.beta.messages.BetaTextBlockParam;
import com.anthropic.models.beta.messages.BetaTool;
import com.anthropic.models.beta.messages.BetaToolResultBlockParam;
import com.anthropic.models.beta.messages.BetaToolUseBlock;
import com.anthropic.models.beta.messages.BetaUsage;
import com.anthropic.models.beta.messages.MessageCountTokensParams;
import com.anthropic.models.beta.messages.MessageCreateParams;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * In-app assistant: a manual agent loop, so that every model call goes through the token budget.
 * One instance per application; one call to answer() per user message.
 */
public final class SupportAgent {
    private static final String MODEL = "claude-opus-5-5";
    private static final long MAX_ANSWER_TOKENS = 4_000;  // ceiling for one model call
    private static final long MIN_USEFUL_TOKENS = 300;    // below this, refuse instead of truncating
    private static final int MAX_ITERATIONS = 6;          // model -> tools -> model ... per user message

    private final AnthropicClient client;
    private final TokenBudget budget;
    private final List<BetaTextBlockParam> system;
    private final List<BetaTool> tools = AgentTools.definitions();

    /**
     * @param systemPrompt system-prompt.md with {{PRODUCT_DOCS}} already filled in.
     *        It must be identical for every user (no names, dates or ids): then the cache is shared by all users.
     */
    public SupportAgent(AnthropicClient client, TokenBudget budget, String systemPrompt) {
        this.client = client;
        this.budget = budget;
        this.system = List.of(BetaTextBlockParam.builder()
            .text(systemPrompt)
            .cacheControl(BetaCacheControlEphemeral.builder()
                .ttl(BetaCacheControlEphemeral.Ttl.TTL_1H)
                .build())
            .build());
    }

    /**
     * Answers one user message. {@code history} is the stored conversation; this method appends the new user
     * message, every assistant turn and every tool result to it, so the caller can save it as is.
     */
    public String answer(String userId, AppApi api, List<BetaMessageParam> history, String userMessage) {
        history.add(BetaMessageParam.ofUser(userMessage));

        for (int i = 0; i < MAX_ITERATIONS; i++) {
            BetaMessage response = callWithBudget(userId, history);
            history.add(response.toParam());

            if (response.stopReason().orElse(null) != BetaStopReason.TOOL_USE) {
                return finalText(response);
            }
            history.add(runTools(api, response));
        }
        return "This question needs more steps than I can take here. "
            + "Please narrow it down, or I can pass it to support.";
    }

    /** Reserve -> call -> settle. The model cannot spend more than the user has left. */
    private BetaMessage callWithBudget(String userId, List<BetaMessageParam> history) {
        long inputTokens = client.beta().messages().countTokens(MessageCountTokensParams.builder()
                .model(MODEL)
                .systemOfBetaTextBlockParams(system)
                .tools(tools.stream().map(MessageCountTokensParams.Tool::ofBeta).collect(Collectors.toList()))
                .messages(history)
                .build())
            .inputTokens();

        // Worst case for the input: all of it written to the cache (1.25 x). The real charge is settled below.
        long inputWorstCase = (long) Math.ceil(1.25 * inputTokens);
        long maxTokens = Math.min(MAX_ANSWER_TOKENS, (budget.remaining(userId) - inputWorstCase) / 5);
        if (maxTokens < MIN_USEFUL_TOKENS) {
            throw new TokenBudget.BudgetExceededException("Token limit for this period is used up");
        }
        TokenBudget.Reservation reservation = budget.reserve(userId, inputWorstCase + 5 * maxTokens);

        try {
            BetaMessage response = client.beta().messages().create(MessageCreateParams.builder()
                .model(MODEL)
                .maxTokens(maxTokens)
                .systemOfBetaTextBlockParams(system)
                .tools(tools.stream().map(com.anthropic.models.beta.messages.BetaToolUnion::ofBetaTool)
                    .collect(Collectors.toList()))
                .messages(history)
                .outputConfig(BetaOutputConfig.builder().effort(BetaOutputConfig.Effort.LOW).build())
                .fallbacksDefault()                                   // answer from a fallback model on refusal
                .addBeta(AnthropicBeta.SERVER_SIDE_FALLBACK_2026_07_01)
                .build());
            budget.settle(reservation, credits(response.usage()));
            return response;
        } catch (RuntimeException e) {
            budget.release(reservation);
            throw e;
        }
    }

    /** Runs every tool call of one assistant turn and returns ALL results in ONE user message. */
    private static BetaMessageParam runTools(AppApi api, BetaMessage response) {
        List<BetaContentBlockParam> results = new ArrayList<>();
        for (BetaContentBlock block : response.content()) {
            if (block.toolUse().isEmpty()) continue;
            BetaToolUseBlock call = block.toolUse().get();
            BetaToolResultBlockParam.Builder result = BetaToolResultBlockParam.builder().toolUseId(call.id());
            try {
                @SuppressWarnings("unchecked")
                Map<String, Object> input = call._input().convert(Map.class);
                result.content(AgentTools.execute(api, call.name(), input));
            } catch (RuntimeException e) {
                result.content("Error: " + e.getMessage()).isError(true);  // tell the model, don't drop the call
            }
            results.add(BetaContentBlockParam.ofToolResult(result.build()));
        }
        return BetaMessageParam.ofUserOfContentBlockParams(results);
    }

    private static String finalText(BetaMessage response) {
        BetaStopReason reason = response.stopReason().orElse(null);
        if (reason == BetaStopReason.REFUSAL) {
            return "I can't help with that request. If it's about using the system, please rephrase it.";
        }
        String text = response.content().stream()
            .flatMap(block -> block.text().stream())
            .map(t -> t.text())
            .collect(Collectors.joining("\n"));
        if (reason == BetaStopReason.MAX_TOKENS) {
            text += "\n\n(The answer was cut short by your remaining token limit.)";
        }
        return text;
    }

    /** Credits: weights follow the price ratio of input, output and cache tokens. */
    private static long credits(BetaUsage u) {
        double c = u.inputTokens()
            + 5.0 * u.outputTokens()
            + 0.1 * u.cacheReadInputTokens().orElse(0L)
            + 1.25 * u.cacheCreationInputTokens().orElse(0L);
        return (long) Math.ceil(c);
    }
}
