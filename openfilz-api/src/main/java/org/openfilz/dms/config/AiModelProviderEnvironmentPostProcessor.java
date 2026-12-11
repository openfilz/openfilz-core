package org.openfilz.dms.config;

import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.core.env.ConfigurableEnvironment;
import org.openfilz.dms.service.ai.OpenAiBaseUrls;
import org.springframework.core.env.MapPropertySource;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Derives Spring AI's model selectors from {@code openfilz.ai.active} and the per-provider
 * OpenFilz switches, so that {@code openfilz.ai.active} is the single switch for the feature.
 * <p>
 * Spring AI 2.0 removed the per-provider {@code spring.ai.<provider>.chat.enabled} flags. A
 * provider's auto-configuration is now gated on a single selector — {@code spring.ai.model.chat}
 * and {@code spring.ai.model.embedding} — whose value is the provider name, or {@code none} to
 * disable it. Those conditions are {@code matchIfMissing = true}, so leaving the selectors unset
 * with both the Ollama and OpenAI starters on the classpath would instantiate <em>both</em>
 * providers' models.
 * <p>
 * The rules applied here:
 * <ul>
 *   <li>{@code openfilz.ai.active=false} (default) — every selector is {@code none}. Nothing is
 *       built, which matches the rest of the feature: every AI bean is conditional on that flag.</li>
 *   <li>{@code openfilz.ai.active=true} — chat and embedding resolve independently from the
 *       {@code openfilz.ai.<provider>.<kind>.enabled} switches ({@code OLLAMA_CHAT_ENABLED},
 *       {@code ANTHROPIC_CHAT_ENABLED}, {@code GOOGLE_CHAT_ENABLED}, {@code OPENAI_CHAT_ENABLED}, …).
 *       Chat priority when several are enabled: Ollama &gt; Anthropic &gt; Google &gt; OpenAI;
 *       embedding is Ollama/OpenAI only (Anthropic has no embeddings API and the pgvector schema
 *       is pinned to 768 dims). When a kind has no switch set it falls back to Ollama, whose
 *       defaults point at a stock local install (localhost:11434, qwen2.5, nomic-embed-text) —
 *       so turning the feature on is enough.</li>
 *   <li>When no chat switch is set but {@code openfilz.ai.fallback.chain} is, the chain's first
 *       entry names the chat provider. A provider listed in the chain is already usable as a
 *       fallback — the chain builds its clients programmatically, bypassing auto-configuration —
 *       so requiring a second switch just to make the same provider the <em>primary</em> was
 *       redundant. Setting a chain is now enough.</li>
 *   <li>An explicitly-set {@code spring.ai.model.*} property always wins — the escape hatch for
 *       providers OpenFilz exposes no switch for.</li>
 * </ul>
 * The chain's first entry supplies the primary's <em>model</em> as well as its provider, so
 * {@code AI_FALLBACK_CHAIN} is the single source of truth and reordering it does what it looks
 * like it does. That is done by contributing {@code openfilz-internal.ai.chat-model.<selector>},
 * which application.yml consults as a nested placeholder default:
 * <pre>
 *   model: ${GOOGLE_CHAT_MODEL:${openfilz-internal.ai.chat-model.google-genai:gemini-3.6-flash}}
 * </pre>
 * Spring's own precedence then resolves it: an explicit {@code <PROVIDER>_CHAT_MODEL} wins, the
 * chain supplies the value when that is unset, and the hard-coded default applies when there is no
 * chain either. Overriding the property directly from here would not work — this processor's
 * property source is added last, so application.yml would shadow it — and the placeholder always
 * resolving to a value is exactly why "the operator chose this" cannot otherwise be told apart
 * from "nobody set it".
 * <h2>The one-pair setup: {@code openfilz.ai.model} + {@code openfilz.ai.api-key}</h2>
 * {@code OPENFILZ_AI_MODEL=provider:model} and {@code OPENFILZ_AI_API_KEY} configure a deployment's
 * model with two variables instead of the switch + key + model + insights-model set. They are
 * translated with the same nested-placeholder technique:
 * <ul>
 *   <li>{@code google|gemini|google-genai}, {@code anthropic|claude}, {@code openai}
 *       ({@code openai-compatible}) or {@code ollama} names the <em>chat</em> provider and model:
 *       {@code openfilz-internal.ai.chat-model.<selector>} = model and
 *       {@code openfilz-internal.ai.api-key.<selector>} = key, which application.yml consults
 *       after the explicit vendor variables ({@code GOOGLE_API_KEY}, {@code GOOGLE_CHAT_MODEL}, ...),
 *       so those still win. The chain and the insights model read their keys through the same
 *       {@code spring.ai.<provider>.api-key} properties, so the derived key reaches them too.</li>
 *   <li>{@code openfilz-cloud} (or {@code openfilz_cloud}) is the managed gateway, which serves
 *       document insights and smart filing only (it refuses tools and streaming, so it can never be
 *       the chat model): {@code openfilz-internal.ai.insights-model} = {@code openfilz-cloud:<model>}
 *       and {@code openfilz-internal.ai.cloud-api-key} = key. The chat selector then becomes
 *       {@code none} (never the Ollama default) unless an explicit switch or a chain with a
 *       non-managed entry names a chat provider.</li>
 *   <li>Anything else (unknown provider, no {@code ':'}, empty model) is ignored here, where no
 *       logger exists yet; {@code AiFallbackValidator} warns about it at startup
 *       ({@link #invalidModelReason(String)}).</li>
 * </ul>
 * Chat selector precedence: explicit {@code spring.ai.model.chat} &gt; a
 * {@code <PROVIDER>_CHAT_ENABLED} switch &gt; {@code openfilz.ai.model} &gt; the fallback chain's first
 * entry &gt; Ollama ({@code none} instead when the model is {@code openfilz-cloud}, or when
 * {@code openfilz.ai.ollama-default=false}: a deployment that ships no local Ollama says so, and
 * "nothing configured" then means "no chat model" rather than a localhost that answers nobody). The
 * chain still
 * supplies the <em>fallbacks</em> when the model names the primary; it just no longer names it.
 * {@code openfilz.ai.model} never implies {@code openfilz.ai.active}: the feature's master switch
 * stays {@code OPENFILZ_AI_ACTIVE} (native images compile the provider auto-configurations in only
 * when it is on at build time), and with the feature off nothing is derived from the model.
 * <p>
 * The ordering matters: the switches read here come from {@code application.yml}, so this has to
 * run after {@code ConfigDataEnvironmentPostProcessor} has contributed the config data — otherwise
 * every switch would read as absent.
 */
@Order(Ordered.LOWEST_PRECEDENCE)
public class AiModelProviderEnvironmentPostProcessor implements EnvironmentPostProcessor {

    private static final String PROPERTY_SOURCE_NAME = "openfilzAiModelProviders";

    private static final String AI_ACTIVE = "openfilz.ai.active";
    private static final String CHAT_SELECTOR = "spring.ai.model.chat";
    private static final String EMBEDDING_SELECTOR = "spring.ai.model.embedding";
    private static final String FALLBACK_ENABLED = "openfilz.ai.fallback.enabled";
    private static final String FALLBACK_CHAIN = "openfilz.ai.fallback.chain";
    /**
     * {@code OPENFILZ_AI_OLLAMA_DEFAULT} (default true): whether "no chat provider configured" means
     * the local Ollama. False = {@code none}. Chat only: the embedding fallback is unchanged.
     */
    static final String OLLAMA_DEFAULT = "openfilz.ai.ollama-default";

    /**
     * Prefix of the chain-derived model properties application.yml falls back to. Deliberately
     * outside the {@code openfilz.*} namespace bound by {@code @ConfigurationProperties}, so it
     * can never be mistaken for user-facing configuration or trip unknown-field binding.
     */
    private static final String DERIVED_CHAT_MODEL = "openfilz-internal.ai.chat-model.";

    /** The single model / key pair ({@code OPENFILZ_AI_MODEL} / {@code OPENFILZ_AI_API_KEY}). */
    static final String MODEL = "openfilz.ai.model";
    static final String API_KEY = "openfilz.ai.api-key";

    /** Per-selector API key application.yml falls back to after the vendor variable. */
    static final String DERIVED_API_KEY = "openfilz-internal.ai.api-key.";
    /** Insights model application.yml falls back to after {@code OPENFILZ_AI_INSIGHTS_MODEL}. */
    static final String DERIVED_INSIGHTS_MODEL = "openfilz-internal.ai.insights-model";
    /** Gateway tenant key application.yml falls back to after {@code OPENFILZ_AI_CLOUD_API_KEY}. */
    static final String DERIVED_CLOUD_API_KEY = "openfilz-internal.ai.cloud-api-key";

    /**
     * The deployment's OpenAI endpoint in the form the OpenAI SDK expects, which application.yml
     * consults ahead of {@code OPENAI_BASE_URL} for {@code spring.ai.openai.base-url}. The variable
     * is commonly given as the bare platform host ({@code https://api.openai.com}: the compose
     * files' own default); handed over as it is, Spring AI's OpenAI beans post to
     * {@code https://api.openai.com/chat/completions} and get a 404. See {@link OpenAiBaseUrls}.
     */
    static final String DERIVED_OPENAI_BASE_URL = "openfilz-internal.ai.openai-base-url";
    private static final String OPENAI_BASE_URL = "OPENAI_BASE_URL";

    /** Canonical provider token of the managed gateway (same as {@code AiFallbackChain.OPENFILZ_CLOUD}). */
    static final String OPENFILZ_CLOUD = "openfilz-cloud";

    /**
     * Model kinds OpenFilz never uses; left enabled they would build clients we don't need.
     * <p>
     * {@code decision} arrived with Spring AI 2.1: its Ollama and OpenAI auto-configurations
     * ({@code OllamaDecisionAutoConfiguration}, {@code OpenAiDecisionAutoConfiguration}) match a
     * missing selector, so without this entry every deployment, AI on or off, built two
     * {@code DecisionModel}s nobody calls, and a native image compiled them in. Should a
     * decision-based category classifier ever ship, it builds its model programmatically, like the
     * personal chat models, and this selector stays {@code none}. An explicit value still wins on a
     * JVM image; on a native image the selector is frozen at {@code process-aot}.
     */
    private static final String[] UNUSED_SELECTORS = {
            "spring.ai.model.image",
            "spring.ai.model.moderation",
            "spring.ai.model.audio.speech",
            "spring.ai.model.audio.transcription",
            "spring.ai.model.decision"
    };

    private static final String NONE = "none";
    private static final String OLLAMA = "ollama";
    private static final String OPENAI = "openai";
    private static final String TRANSFORMERS = "transformers";
    private static final String ANTHROPIC = "anthropic";
    private static final String GOOGLE_GENAI = "google-genai";

    /**
     * Chat providers in priority order when several are enabled at once. Ollama first keeps the
     * historical "Ollama wins ties" contract (and it stays the fallback when nothing is enabled,
     * since its defaults target a stock local install).
     */
    private static final String[][] CHAT_PROVIDERS = {
            {"openfilz.ai.ollama.chat.enabled", OLLAMA},
            {"openfilz.ai.anthropic.chat.enabled", ANTHROPIC},
            {"openfilz.ai.google.chat.enabled", GOOGLE_GENAI},
            {"openfilz.ai.openai.chat.enabled", OPENAI},
    };

    /**
     * Embedding providers in priority order: the in-process one (ONNX Runtime inside the API,
     * {@link TransformersEmbeddingConfig}) wins when enabled — a deployment that turns it on means
     * it — then Ollama, then OpenAI (also the door to any OpenAI-compatible embedding server such
     * as TEI, through the base URL). Anthropic has no embeddings API, and the pgvector schema is
     * pinned to the 768-dim output of the models these are configured with.
     */
    private static final String[][] EMBEDDING_PROVIDERS = {
            {"openfilz.ai.transformers.embedding.enabled", TRANSFORMERS},
            {"openfilz.ai.ollama.embedding.enabled", OLLAMA},
            {"openfilz.ai.openai.embedding.enabled", OPENAI},
    };

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        boolean aiActive = environment.getProperty(AI_ACTIVE, Boolean.class, false);
        Map<String, Object> selectors = new LinkedHashMap<>();
        ModelChoice model = aiActive ? parseModel(environment.getProperty(MODEL)) : null;
        if (model != null) {
            contributeModel(environment, selectors, model);
        }

        putIfAbsent(environment, selectors, CHAT_SELECTOR, aiActive
                ? chatProvider(environment, selectors, model)
                : NONE);
        putIfAbsent(environment, selectors, EMBEDDING_SELECTOR, aiActive
                ? provider(environment, EMBEDDING_PROVIDERS)
                : NONE);
        for (String unused : UNUSED_SELECTORS) {
            putIfAbsent(environment, selectors, unused, NONE);
        }

        String openAiBaseUrl = environment.getProperty(OPENAI_BASE_URL);
        if (openAiBaseUrl != null && !openAiBaseUrl.isBlank()) {
            selectors.put(DERIVED_OPENAI_BASE_URL, OpenAiBaseUrls.deployment(openAiBaseUrl));
        }

        if (!selectors.isEmpty()) {
            environment.getPropertySources().addLast(new MapPropertySource(PROPERTY_SOURCE_NAME, selectors));
        }
    }

    /**
     * The chat provider: an explicit switch first, then {@code openfilz.ai.model}, then the fallback
     * chain's first entry, then Ollama; {@code none} instead of Ollama when the model is the managed
     * gateway, which cannot serve chat. Switches keep precedence so an existing deployment that sets
     * both is unaffected.
     */
    private String chatProvider(ConfigurableEnvironment environment, Map<String, Object> selectors,
                                ModelChoice model) {
        for (String[] candidate : CHAT_PROVIDERS) {
            if (environment.getProperty(candidate[0], Boolean.class, false)) {
                return candidate[1];
            }
        }
        if (model != null && !model.managed()) {
            return model.selector();
        }
        ChainChoice fromChain = firstChainEntry(environment);
        if (fromChain != null) {
            // Contributed even when an explicit spring.ai.model.chat wins the selector below: the
            // property is only ever read for whichever provider is actually auto-configured.
            selectors.put(DERIVED_CHAT_MODEL + fromChain.selector(), fromChain.model());
            return fromChain.selector();
        }
        if (model != null) {
            // openfilz-cloud: the operator chose the managed gateway, which refuses tools and
            // streaming. Falling back to a local Ollama nobody deployed would only fail per request.
            return NONE;
        }
        // Nothing configured: Ollama, whose defaults target a stock local install, so
        // `openfilz.ai.active=true` alone is a working setup — unless the deployment says it ships
        // no Ollama, in which case there is no server chat model (per-user keys or a model set at
        // runtime by an administrator may still serve the chat).
        return environment.getProperty(OLLAMA_DEFAULT, Boolean.class, true) ? OLLAMA : NONE;
    }

    /**
     * Contribute what {@code openfilz.ai.model} / {@code openfilz.ai.api-key} imply, as nested
     * placeholder defaults (see the class Javadoc for why properties cannot be overridden directly).
     * Contributed whichever provider ends up selected: a property is only ever read for the provider
     * actually configured, and a switch naming the same provider then picks the model up.
     */
    private void contributeModel(ConfigurableEnvironment environment, Map<String, Object> selectors,
                                 ModelChoice model) {
        String apiKey = environment.getProperty(API_KEY);
        boolean hasKey = apiKey != null && !apiKey.isBlank();
        if (model.managed()) {
            selectors.put(DERIVED_INSIGHTS_MODEL, OPENFILZ_CLOUD + ':' + model.model());
            if (hasKey) {
                selectors.put(DERIVED_CLOUD_API_KEY, apiKey.trim());
            }
            return;
        }
        selectors.put(DERIVED_CHAT_MODEL + model.selector(), model.model());
        if (hasKey && !OLLAMA.equals(model.selector())) {
            selectors.put(DERIVED_API_KEY + model.selector(), apiKey.trim());
        }
    }

    /** What {@code openfilz.ai.model} names: a Spring AI selector (or the managed gateway) and a model. */
    record ModelChoice(String selector, String model) {
        boolean managed() {
            return OPENFILZ_CLOUD.equals(selector);
        }
    }

    /**
     * Parse {@code provider:model}; null when blank or unusable. Only the first {@code ':'} separates,
     * so Ollama tags ({@code ollama:qwen2.5:1.5b}) survive.
     */
    static ModelChoice parseModel(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String trimmed = value.trim();
        int separator = trimmed.indexOf(':');
        if (separator <= 0) {
            return null;
        }
        String selector = modelSelector(trimmed.substring(0, separator));
        String model = trimmed.substring(separator + 1).trim();
        return selector == null || model.isEmpty() ? null : new ModelChoice(selector, model);
    }

    private static String modelSelector(String provider) {
        return switch (provider.trim().toLowerCase(java.util.Locale.ROOT)) {
            case "google", "gemini", "google-genai" -> GOOGLE_GENAI;
            case "anthropic", "claude" -> ANTHROPIC;
            case "openai", "openai-compatible", "openai_compatible" -> OPENAI;
            case "ollama" -> OLLAMA;
            case "openfilz-cloud", "openfilz_cloud" -> OPENFILZ_CLOUD;
            default -> null;
        };
    }

    /**
     * Why a configured {@code openfilz.ai.model} is ignored, or null when it is usable or unset.
     * For the startup warning: this post-processor runs before logging is set up.
     */
    public static String invalidModelReason(String value) {
        if (value == null || value.isBlank() || parseModel(value) != null) {
            return null;
        }
        String trimmed = value.trim();
        int separator = trimmed.indexOf(':');
        if (separator <= 0) {
            return "expected 'provider:model', e.g. google:gemini-3.6-flash";
        }
        String provider = trimmed.substring(0, separator).trim();
        if (modelSelector(provider) == null) {
            return "unknown provider '" + provider + "' (expected google, anthropic, openai, ollama or openfilz-cloud)";
        }
        return "no model after the provider, e.g. " + provider + ":<model>";
    }

    /** The provider selector and model named by one chain entry. */
    private record ChainChoice(String selector, String model) {}

    /**
     * Selector named by the first usable {@code provider:model} entry of the fallback chain, or
     * null when failover is off, unset, or the chain names nothing we recognise.
     * <p>
     * Parsed by hand rather than through the bound {@code AiProperties}: an EnvironmentPostProcessor
     * runs long before any bean exists. The chain binds a comma-separated string to a list, so the
     * raw property is read the same way here.
     */
    private ChainChoice firstChainEntry(ConfigurableEnvironment environment) {
        if (!environment.getProperty(FALLBACK_ENABLED, Boolean.class, false)) {
            return null;
        }
        String chain = environment.getProperty(FALLBACK_CHAIN);
        if (chain == null || chain.isBlank()) {
            return null;
        }
        for (String entry : chain.split(",")) {
            int separator = entry.indexOf(':');
            if (separator <= 0 || separator == entry.length() - 1) continue;
            String selector = switch (entry.substring(0, separator).trim().toLowerCase(java.util.Locale.ROOT)) {
                case "google", "google-genai", "gemini" -> GOOGLE_GENAI;
                case "anthropic", "claude" -> ANTHROPIC;
                case "openai", "openai-compatible", "openai_compatible" -> OPENAI;
                default -> null;
            };
            String model = entry.substring(separator + 1).trim();
            if (selector != null && !model.isEmpty()) {
                return new ChainChoice(selector, model);
            }
        }
        return null;
    }

    private String provider(ConfigurableEnvironment environment, String[][] candidates) {
        for (String[] candidate : candidates) {
            if (environment.getProperty(candidate[0], Boolean.class, false)) {
                return candidate[1];
            }
        }
        // Fallback when no switch is set: Ollama, whose defaults target a stock local install,
        // so `openfilz.ai.active=true` alone is a working setup.
        return OLLAMA;
    }

    private void putIfAbsent(ConfigurableEnvironment environment, Map<String, Object> selectors,
                             String key, String value) {
        if (environment.getProperty(key) == null) {
            selectors.put(key, value);
        }
    }
}
