package org.openfilz.dms.service.ai;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.part.OpaquePayload;
import org.springframework.ai.chat.messages.part.ReasoningPart;
import org.springframework.ai.chat.metadata.ChatGenerationMetadata;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

@ExtendWith(OutputCaptureExtension.class)
class ModelAnswersTest {

    @Test
    @DisplayName("a Gemini answer split in several parts is read whole, in order — content() would keep the first part only")
    void joinsEveryGeneration() {
        ChatResponse response = new ChatResponse(List.of(
                new Generation(new AssistantMessage("{\"category\": \"invoice\", \"summary\": \"Invoice 2025-0457")),
                new Generation(new AssistantMessage(" from Apple Czech\", \"keywords\": [\"invoice\"]}"))));

        assertThat(ModelAnswers.text(response, "INSIGHTS", 4096))
                .isEqualTo("{\"category\": \"invoice\", \"summary\": \"Invoice 2025-0457 from Apple Czech\", \"keywords\": [\"invoice\"]}");
        assertThat(ModelAnswers.truncated(response)).isFalse();
    }

    @Test
    @DisplayName("an answer cut at the token cap is recognised whatever the provider calls the finish reason")
    void recognisesTruncation() {
        assertThat(ModelAnswers.truncated(response("MAX_TOKENS"))).isTrue();
        assertThat(ModelAnswers.truncated(response("length"))).isTrue();
        assertThat(ModelAnswers.truncated(response("max_tokens"))).isTrue();
        assertThat(ModelAnswers.truncated(response("STOP"))).isFalse();
        assertThat(ModelAnswers.truncated(response("end_turn"))).isFalse();
        assertThat(ModelAnswers.truncated(response(null))).isFalse();
        // The text is still returned: the caller decides what to do with the fragment
        assertThat(ModelAnswers.text(response("MAX_TOKENS"), "AUTOFILE", 512)).isEqualTo("{\"target\": \"Inv");
    }

    @Test
    @DisplayName("no response, no generations, no text: an empty answer, never a null")
    void toleratesEmptyResponses() {
        assertThat(ModelAnswers.text(null, "INSIGHTS", 4096)).isEmpty();
        assertThat(ModelAnswers.text(new ChatResponse(List.of()), "INSIGHTS", 4096)).isEmpty();
        assertThat(ModelAnswers.truncated(null)).isFalse();
    }

    @Test
    @DisplayName("a cut answer names the reasoning that spent the cap, an opaque part counting as a part with no characters; the text is unchanged")
    void namesTheReasoningOfACutAnswer(CapturedOutput output) {
        AssistantMessage thinking = AssistantMessage.builder()
                .content("{\"target\": \"Inv")
                .reasoning(List.of(ReasoningPart.of("x".repeat(3480)),
                        new ReasoningPart(null, null, new OpaquePayload("google", "thought-signature", "c2ln"), Map.of())))
                .build();
        ChatResponse response = new ChatResponse(List.of(new Generation(thinking,
                ChatGenerationMetadata.builder().finishReason("MAX_TOKENS").build())));

        assertThat(ModelAnswers.reasoning(response)).isEqualTo(", 2 reasoning part(s), 3480 reasoning character(s)");
        assertThat(ModelAnswers.text(response, "INSIGHTS", 512)).isEqualTo("{\"target\": \"Inv");
        assertThat(output).contains("(15 visible character(s), 2 reasoning part(s), 3480 reasoning character(s))");
    }

    @Test
    @DisplayName("a cut answer without reasoning logs the warning as it always read")
    void cutAnswerWithoutReasoning_unchangedWarning(CapturedOutput output) {
        assertThat(ModelAnswers.reasoning(response("MAX_TOKENS"))).isEmpty();
        assertThat(ModelAnswers.text(response("MAX_TOKENS"), "AUTOFILE", 512)).isEqualTo("{\"target\": \"Inv");
        // The whole line, word for word what it was before the reasoning figures existed
        assertThat(output).contains("[AUTOFILE] the model stopped at the 512-token answer cap (15 visible character(s)) — a thinking model "
                + "counts its thoughts against that cap: raise openfilz.ai.max-answer-tokens or lower the model's thinking budget");
        assertThat(output).doesNotContain("reasoning part(s)");
    }

    private static ChatResponse response(String finishReason) {
        ChatGenerationMetadata metadata = finishReason == null
                ? ChatGenerationMetadata.NULL
                : ChatGenerationMetadata.builder().finishReason(finishReason).build();
        return new ChatResponse(List.of(new Generation(new AssistantMessage("{\"target\": \"Inv"), metadata)));
    }
}
