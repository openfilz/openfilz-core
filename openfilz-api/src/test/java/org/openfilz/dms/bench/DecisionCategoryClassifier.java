package org.openfilz.dms.bench;

import org.openfilz.dms.service.insight.CategoryClassifier;
import org.openfilz.dms.service.insight.CategoryTaxonomy.Category;
import org.springframework.ai.decision.DecisionModel;
import org.springframework.ai.decision.DecisionPrompt;
import org.springframework.ai.decision.DecisionResponse;
import org.springframework.ai.decision.answer.ChoiceAnswer;
import org.springframework.ai.decision.question.ChoiceQuestion;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * A category classifier on a Spring AI {@link DecisionModel}: one choice question whose options are
 * the closed list, each with its description, answered with a probability per option. Bench only
 * ({@link CategoryClassifierBenchmark}); nothing in the product builds it.
 * <p>
 * A refusal answers {@value #REFUSED}, which never matches a label, so the benchmark counts it as a
 * miss. An error is left to the caller.
 */
final class DecisionCategoryClassifier implements CategoryClassifier {

    static final String REFUSED = "refused";
    private static final String QUESTION = "category";

    private final DecisionModel model;
    private final String name;
    private final ChoiceQuestion question;
    private final int maxChars;

    DecisionCategoryClassifier(DecisionModel model, String name, List<Category> categories, int maxChars) {
        this.model = model;
        this.name = name;
        this.maxChars = maxChars;
        Map<String, String> options = new LinkedHashMap<>();
        for (Category category : categories) {
            options.put(category.key(), describe(category));
        }
        this.question = ChoiceQuestion.builder()
                .text("What kind of document is this?")
                .options(options)
                .build();
    }

    @Override
    public String name() {
        return name;
    }

    @Override
    public CategoryPrediction classify(UUID documentId, String fileName, String text) {
        String head = text == null ? "" : text.length() > maxChars ? text.substring(0, maxChars) : text;
        DecisionResponse response = model.call(DecisionPrompt.builder()
                .text("File name: " + (fileName == null ? "" : fileName) + "\n" + head)
                .question(QUESTION, question)
                .build());
        if (response.isRefused(QUESTION)) {
            return new CategoryPrediction(REFUSED, 0, List.of());
        }
        ChoiceAnswer answer = response.getChoice(QUESTION);
        List<CategoryPrediction.Scored> ranked = new ArrayList<>();
        for (String option : answer.getRankedOptions()) {
            Double p = answer.getProbability(option);
            ranked.add(new CategoryPrediction.Scored(option, p == null ? 0 : p));
        }
        Double confidence = answer.getConfidence();
        return new CategoryPrediction(answer.getValue(), confidence == null ? 0 : confidence, ranked);
    }

    /** The description and examples the chat prompt shows for the kind; the key alone when nobody described it. */
    private static String describe(Category category) {
        StringBuilder text = new StringBuilder(category.description().isEmpty() ? category.key() : category.description());
        if (!category.examples().isEmpty()) {
            text.append(" (e.g. ").append(String.join(", ", category.examples())).append(')');
        }
        return text.toString();
    }
}
