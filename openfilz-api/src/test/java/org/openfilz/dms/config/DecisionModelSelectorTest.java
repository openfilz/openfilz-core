package org.openfilz.dms.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.decision.DecisionModel;
import org.springframework.ai.model.ollama.autoconfigure.OllamaApiAutoConfiguration;
import org.springframework.ai.model.ollama.autoconfigure.OllamaDecisionAutoConfiguration;
import org.springframework.ai.model.openai.autoconfigure.OpenAiDecisionAutoConfiguration;
import org.springframework.ai.ollama.OllamaDecisionModel;
import org.springframework.ai.openai.OpenAiDecisionModel;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Spring AI 2.1's decision auto-configurations match a missing {@code spring.ai.model.decision},
 * so they build a {@code DecisionModel} per provider starter unless the selector says {@code none}.
 * Runs the real auto-configurations, with the environment {@link AiModelProviderEnvironmentPostProcessor}
 * produces, to prove the beans are gone and that the test would see them come back.
 */
class DecisionModelSelectorTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(
                    OllamaApiAutoConfiguration.class,
                    OllamaDecisionAutoConfiguration.class,
                    OpenAiDecisionAutoConfiguration.class))
            // A key so the OpenAI client of the witness case builds without reading the machine's environment
            .withPropertyValues("spring.ai.openai.api-key=test-key");

    private ApplicationContextRunner throughThePostProcessor(String... properties) {
        return runner.withPropertyValues(properties)
                .withInitializer(context -> new AiModelProviderEnvironmentPostProcessor()
                        .postProcessEnvironment(context.getEnvironment(), null));
    }

    @Test
    @DisplayName("AI on: the post-processed environment builds no decision model")
    void aiActive_buildsNoDecisionModel() {
        throughThePostProcessor("openfilz.ai.active=true", "openfilz.ai.ollama.chat.enabled=true")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context.getEnvironment().getProperty("spring.ai.model.decision")).isEqualTo("none");
                    assertThat(context.getBeansOfType(DecisionModel.class)).isEmpty();
                });
    }

    @Test
    @DisplayName("AI off: no decision model either")
    void aiInactive_buildsNoDecisionModel() {
        throughThePostProcessor("openfilz.ai.active=false")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context.getEnvironment().getProperty("spring.ai.model.decision")).isEqualTo("none");
                    assertThat(context.getBeansOfType(DecisionModel.class)).isEmpty();
                });
    }

    @Test
    @DisplayName("witness: without the selector both starters build a decision model, so the other cases would see a regression")
    void withoutTheSelector_bothDecisionModelsAreBuilt() {
        runner.run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).hasSingleBean(OllamaDecisionModel.class);
            assertThat(context).hasSingleBean(OpenAiDecisionModel.class);
        });
    }

    @Test
    @DisplayName("an explicit selector still wins (JVM image): ollama builds the Ollama decision model alone")
    void explicitSelector_wins() {
        throughThePostProcessor("openfilz.ai.active=true", "spring.ai.model.decision=ollama")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context.getEnvironment().getProperty("spring.ai.model.decision")).isEqualTo("ollama");
                    assertThat(context).hasSingleBean(OllamaDecisionModel.class);
                    assertThat(context).doesNotHaveBean(OpenAiDecisionModel.class);
                });
    }
}
