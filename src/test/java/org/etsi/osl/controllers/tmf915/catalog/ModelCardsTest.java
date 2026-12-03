package org.etsi.osl.controllers.tmf915.catalog;

import org.etsi.osl.controllers.tmf915.artifacts.ArtifactCharacteristics;
import org.etsi.osl.controllers.tmf915.artifacts.ArtifactService;
import org.etsi.osl.controllers.tmf915.model.AiModelSpecificationCreate;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Model cards ({@code docs/schemas/model-card-v1.json}) mapped to the TMF fields. */
class ModelCardsTest {

    private final ArtifactService artifacts = mock(ArtifactService.class);
    private final ModelCards cards = new ModelCards(artifacts);

    private static byte[] fixture(String name) throws IOException {
        try (InputStream in = ModelCardsTest.class.getResourceAsStream("/model-cards/" + name)) {
            return in.readAllBytes();
        }
    }

    private static AiModelSpecificationCreate specification() {
        AiModelSpecificationCreate spec = new AiModelSpecificationCreate();
        spec.setName("breast_cancer-label");
        spec.setVersion("m-1");
        return spec;
    }

    private static Optional<String> characteristic(AiModelSpecificationCreate spec, String name) {
        return ArtifactCharacteristics.value(spec.getSpecCharacteristic(), name);
    }

    @Test
    @SuppressWarnings("unchecked")
    void validCardFillsTrainingAndEvaluationData() throws IOException {
        when(artifacts.readSmallFile(any(), eq(ModelCards.PATHS), eq(ModelCards.MAX_BYTES)))
                .thenReturn(Optional.of(fixture("valid.json")));
        AiModelSpecificationCreate spec = specification();

        cards.apply(spec);

        Map<String, Object> training = (Map<String, Object>) spec.getModelTrainingData();
        assertThat(training).containsEntry("dataset", "breast_cancer").containsEntry("train_rows", 455)
                .containsKey("input_columns").containsKey("features");
        Map<String, Object> evaluation = (Map<String, Object>) spec.getModelEvaluationData();
        assertThat((Map<String, Object>) evaluation.get("test")).containsEntry("f1_macro", 0.96);
        assertThat(evaluation).containsEntry("model", "lgbm").containsEntry("latency_ms_row_p95", 12.5);
        assertThat(characteristic(spec, "task")).contains("classification");
        assertThat(characteristic(spec, "targetColumn")).contains("label");
        assertThat(characteristic(spec, "primaryMetric")).contains("f1_macro");
        assertThat(characteristic(spec, "featureCount")).contains("2");
        assertThat(characteristic(spec, "inferenceMode")).contains("row");
        assertThat(characteristic(spec, "automlEngine")).contains("flaml");
    }

    @Test
    void noCardChangesNothing() {
        when(artifacts.readSmallFile(any(), any(), any(Long.class))).thenReturn(Optional.empty());
        AiModelSpecificationCreate spec = specification();

        cards.apply(spec);

        assertThat(spec.getModelTrainingData()).isNull();
        assertThat(spec.getModelEvaluationData()).isNull();
        assertThat(spec.getSpecCharacteristic()).isNullOrEmpty();
    }

    @Test
    void otherVersionsAndInvalidJsonAreIgnored() throws IOException {
        for (byte[] bytes : List.of(fixture("other-version.json"), "{not json".getBytes(), "[]".getBytes(),
                "{\"card_version\":\"model-card/1\"}".getBytes())) {
            when(artifacts.readSmallFile(any(), any(), any(Long.class))).thenReturn(Optional.of(bytes));
            AiModelSpecificationCreate spec = specification();

            cards.apply(spec);

            assertThat(spec.getModelTrainingData()).isNull();
            assertThat(spec.getModelEvaluationData()).isNull();
        }
    }

    @Test
    void oversizedCardIsIgnored() {
        byte[] big = new byte[(int) ModelCards.MAX_BYTES + 1];
        when(artifacts.readSmallFile(any(), any(), any(Long.class))).thenReturn(Optional.of(big));
        AiModelSpecificationCreate spec = specification();

        cards.apply(spec);

        assertThat(spec.getModelTrainingData()).isNull();
    }

    @Test
    void storageErrorsNeverStopTheSpecification() {
        when(artifacts.readSmallFile(any(), any(), any(Long.class))).thenThrow(new IllegalStateException("boom"));
        AiModelSpecificationCreate spec = specification();

        cards.apply(spec);

        assertThat(spec.getModelTrainingData()).isNull();
        verify(artifacts).readSmallFile(any(), any(), any(Long.class));
    }
}
