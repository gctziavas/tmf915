package org.etsi.osl.controllers.tmf915.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.etsi.osl.controllers.tmf915.model.AiModelSpecificationCreate;
import org.etsi.osl.controllers.tmf915.repo.AiModelSpecificationRepository;
import org.etsi.osl.controllers.tmf915.reposervices.AiModelSpecificationRepositoryService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

/** {@code GET /aiModelSpecification?name=…&version=…&lifecycleStatus=…}: exact-match filters (T2). */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class SpecificationFilterHttpTest {

    private static final String PATH = "/tmf-api/AiM/v4/aiModelSpecification";

    @LocalServerPort
    private int port;

    @MockitoBean
    private JwtDecoder jwtDecoder;

    @Autowired
    private AiModelSpecificationRepository repository;

    @Autowired
    private AiModelSpecificationRepositoryService service;

    private final HttpClient client = HttpClient.newHttpClient();
    private final ObjectMapper json = new ObjectMapper();

    @BeforeEach
    void setUp() {
        when(jwtDecoder.decode(anyString())).thenAnswer(inv -> Jwt.withTokenValue(inv.getArgument(0))
                .header("alg", "none").issuedAt(Instant.now()).expiresAt(Instant.now().plusSeconds(300))
                .claim("realm_access", Map.of("roles", List.of("ROLE_USER"))).subject("bob").build());
        repository.deleteAll();
        create("iris", "m-1", "Active");
        create("iris", "m-2", "In study");
        create("wine", "m-3", "Active");
    }

    private void create(String name, String version, String status) {
        AiModelSpecificationCreate spec = new AiModelSpecificationCreate();
        spec.setName(name);
        spec.setVersion(version);
        spec.setLifecycleStatus(status);
        service.createAiModelSpecification(spec);
    }

    private List<String> versions(String query) throws Exception {
        HttpResponse<String> response = client.send(HttpRequest.newBuilder(
                        URI.create("http://localhost:" + port + PATH + query))
                .header("Authorization", "Bearer user").GET().build(), HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(200);
        List<String> versions = new ArrayList<>();
        for (JsonNode spec : json.readTree(response.body())) {
            versions.add(spec.get("version").asText());
        }
        return versions;
    }

    @Test
    void filtersByNameVersionAndStatus() throws Exception {
        assertThat(versions("")).containsExactlyInAnyOrder("m-1", "m-2", "m-3");
        assertThat(versions("?name=iris")).containsExactlyInAnyOrder("m-1", "m-2");
        assertThat(versions("?version=m-3")).containsExactly("m-3");
        assertThat(versions("?name=iris&version=m-2")).containsExactly("m-2");
        assertThat(versions("?name=iris&lifecycleStatus=Active")).containsExactly("m-1");
        assertThat(versions("?name=iris&version=m-3")).isEmpty();
        assertThat(versions("?name=Iris")).isEmpty();
    }

    @Test
    void filtersCombineWithPagingAndFields() throws Exception {
        assertThat(versions("?name=iris&limit=1")).hasSize(1);
        assertThat(versions("?name=iris&offset=1&limit=5")).hasSize(1);
        assertThat(versions("?name=wine&fields=version")).containsExactly("m-3");
    }
}
