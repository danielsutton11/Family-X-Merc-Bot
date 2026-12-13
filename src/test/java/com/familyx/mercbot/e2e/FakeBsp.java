package com.familyx.mercbot.e2e;

import com.familyx.mercbot.bsp.BspClient;
import com.familyx.mercbot.config.BotProperties;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * A pretend Battle Stats Predictor, so the tests never send keys to (or wait on) the real site.
 * With nothing set, every key has no subscription and every prediction fails, as BSP does for an
 * unknown key.
 */
public class FakeBsp extends BspClient {

    /** Keys with an active subscription. */
    public final Map<String, Subscription> subscriptions = new ConcurrentHashMap<>();
    /** Predicted total battle stats, by target Torn ID. */
    public final Map<Long, Long> predictions = new ConcurrentHashMap<>();

    public FakeBsp(ObjectMapper mapper, BotProperties props) {
        super(mapper, props);
    }

    public void reset() {
        subscriptions.clear();
        predictions.clear();
    }

    @Override
    public Optional<Subscription> subscription(String apiKey) {
        return Optional.ofNullable(subscriptions.get(apiKey));
    }

    @Override
    public Optional<Prediction> predict(String apiKey, long targetId) {
        Long tbs = predictions.get(targetId);
        return tbs == null ? Optional.empty() : Optional.of(new Prediction(tbs, 0, 1));
    }
}
