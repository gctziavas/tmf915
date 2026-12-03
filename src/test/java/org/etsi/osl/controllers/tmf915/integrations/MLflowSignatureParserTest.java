package org.etsi.osl.controllers.tmf915.integrations;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** The signature-built example must pass MLflow's own input check: a datetime column needs a date. */
class MLflowSignatureParserTest {

    @Test
    void datetimeColumns_getATimestampTheModelAccepts() throws Exception {
        String mlmodel = """
                signature:
                  inputs: '[{"type": "datetime", "name": "timestamp", "required": true}, {"type": "string",
                    "name": "windmill_id", "required": true}, {"type": "float", "name": "wind_speed", "required": true}]'
                """;
        JsonNode row = MLflowSignatureParser.generateInferencePayload(mlmodel).path("dataframe_split").path("data").get(0);
        LocalDateTime.parse(row.get(0).asText());  // throws if not ISO
        assertEquals("sample_string", row.get(1).asText());
        assertEquals(0.0, row.get(2).asDouble());
    }
}
