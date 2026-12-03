package org.etsi.osl.controllers.tmf915.catalog;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.etsi.osl.controllers.tmf915.artifacts.ArtifactCharacteristics;
import org.etsi.osl.controllers.tmf915.artifacts.ArtifactService;
import org.etsi.osl.controllers.tmf915.mappers.AiModelSpecificationMapper;
import org.etsi.osl.controllers.tmf915.model.AiModelSpecificationCreate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Model cards: a JSON file a publisher stores with the model, describing how it was trained and
 * evaluated (schema {@code docs/schemas/model-card-v1.json}). Platform-neutral: the file is looked
 * for under the specification's primary artifact location, at {@link #PATHS}.
 *
 * <p>A card fills {@code modelTrainingData} (the card's {@code training_data} plus the input
 * columns) and {@code modelEvaluationData} (its {@code evaluation} plus latency, size and
 * limitations), and adds flat characteristics clients can filter on ({@link #CHARACTERISTICS}).
 * A missing card changes nothing; an invalid or oversized one is logged and ignored, and the
 * specification is published without it.
 */
public class ModelCards {

    private static final Logger log = LoggerFactory.getLogger(ModelCards.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    public static final String VERSION = "model-card/1";
    /** MLflow pyfunc keeps a model's artifacts under {@code artifacts/}; other flavours at the root. */
    public static final List<String> PATHS = List.of("artifacts/model_card.json", "model_card.json");
    public static final long MAX_BYTES = 256 * 1024;
    /** Characteristic name, description, and the card's top-level field it comes from. */
    static final List<String[]> CHARACTERISTICS = List.of(
            new String[]{"task", "Learning task (model card)", "task"},
            new String[]{"targetColumn", "Column the model predicts (model card)", "target"},
            new String[]{"inferenceMode", "row: rows are independent; batch: send whole batches (model card)",
                    "inference_mode"},
            new String[]{"automlEngine", "AutoML tool that fitted the model (model card)", "engine"});

    private final ArtifactService artifactService;

    public ModelCards(ArtifactService artifactService) {
        this.artifactService = artifactService;
    }

    /** Adds what the model's card says to {@code specification}, if it has a valid card. Never throws. */
    public void apply(AiModelSpecificationCreate specification) {
        try {
            Optional<byte[]> bytes = artifactService.readSmallFile(
                    AiModelSpecificationMapper.fromCreate(specification), PATHS, MAX_BYTES);
            if (bytes.isEmpty()) {
                return;
            }
            if (bytes.get().length > MAX_BYTES) {
                log.warn("Model card of {} {} is above {} bytes; ignored", specification.getName(),
                        specification.getVersion(), MAX_BYTES);
                return;
            }
            parse(bytes.get()).ifPresentOrElse(card -> fill(specification, card),
                    () -> log.warn("Model card of {} {} is not a {} card; ignored", specification.getName(),
                            specification.getVersion(), VERSION));
        } catch (RuntimeException e) {
            log.warn("Model card of {} {} could not be read: {}", specification.getName(),
                    specification.getVersion(), e.toString());
        }
    }

    /** The card, if it is JSON with {@code card_version} {@link #VERSION} and the two required sections. */
    static Optional<Map<String, Object>> parse(byte[] json) {
        Map<String, Object> card;
        try {
            card = MAPPER.readValue(json, new TypeReference<>() {});
        } catch (Exception e) {
            return Optional.empty();
        }
        if (card == null || !VERSION.equals(card.get("card_version"))
                || !(card.get("training_data") instanceof Map) || !(card.get("evaluation") instanceof Map)) {
            return Optional.empty();
        }
        return Optional.of(card);
    }

    @SuppressWarnings("unchecked")
    static void fill(AiModelSpecificationCreate specification, Map<String, Object> card) {
        Map<String, Object> training = new LinkedHashMap<>((Map<String, Object>) card.get("training_data"));
        if (card.get("input_columns") != null) {
            training.put("input_columns", card.get("input_columns"));
        }
        Map<String, Object> evaluation = new LinkedHashMap<>((Map<String, Object>) card.get("evaluation"));
        for (String key : List.of("model", "latency_ms_row_p95", "size_bytes", "limitations")) {
            if (card.get(key) != null) {
                evaluation.put(key, card.get(key));
            }
        }
        specification.setModelTrainingData(training);
        specification.setModelEvaluationData(evaluation);

        if (specification.getSpecCharacteristic() == null) {
            specification.setSpecCharacteristic(new ArrayList<>());
        }
        var characteristics = specification.getSpecCharacteristic();
        for (String[] c : CHARACTERISTICS) {
            Object value = card.get(c[2]);
            if (value != null) {
                ArtifactCharacteristics.addIfAbsent(characteristics, c[0], c[1], String.valueOf(value));
            }
        }
        if (evaluation.get("metric") != null) {
            ArtifactCharacteristics.addIfAbsent(characteristics, "primaryMetric",
                    "Metric the model was selected on (model card)", String.valueOf(evaluation.get("metric")));
        }
        if (training.get("features") instanceof List<?> features) {
            ArtifactCharacteristics.addIfAbsent(characteristics, "featureCount",
                    "Number of features the model reads (model card)", String.valueOf(features.size()));
        }
        log.info("Model card read for {} {}", specification.getName(), specification.getVersion());
    }
}
