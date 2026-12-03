package org.etsi.osl.controllers.tmf915.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.etsi.osl.controllers.tmf915.deployment.DockerHostRegistry;
import org.etsi.osl.controllers.tmf915.repo.AllowedDockerHostRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

/** {@code /admin/dockerHost}: administrators manage, at runtime, the Docker hosts clients may deploy to. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"mlflow.docker.host=unix:///var/run/docker.sock", "mlflow.docker.allowed-hosts=tcp://10.0.0.5:2375"})
@ExtendWith(OutputCaptureExtension.class)
class DockerHostAdminHttpTest {

    private static final String PATH = "/tmf-api/AiM/v4/admin/dockerHost";

    @LocalServerPort
    private int port;

    /** Token "admin" has ROLE_USER and ROLE_ADMIN (like the realm's admin user); token "user" only ROLE_USER. */
    @MockitoBean
    private JwtDecoder jwtDecoder;

    @Autowired
    private AllowedDockerHostRepository repository;

    @Autowired
    private DockerHostRegistry registry;

    private final HttpClient client = HttpClient.newHttpClient();
    private final ObjectMapper json = new ObjectMapper();

    @BeforeEach
    void setUp() {
        when(jwtDecoder.decode(anyString())).thenAnswer(inv -> {
            String token = inv.getArgument(0);
            List<String> roles = token.equals("admin") ? List.of("ROLE_USER", "ROLE_ADMIN") : List.of("ROLE_USER");
            return Jwt.withTokenValue(token)
                    .header("alg", "none")
                    .issuedAt(Instant.now())
                    .expiresAt(Instant.now().plusSeconds(300))
                    .claim("realm_access", Map.of("roles", roles))
                    .subject(token.equals("admin") ? "alice" : "bob")
                    .build();
        });
        repository.deleteAll();
    }

    private HttpResponse<String> send(String method, String path, String token, String body) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path));
        if (token != null) {
            request.header("Authorization", "Bearer " + token);
        }
        if (body != null) {
            request.header("Content-Type", "application/json");
        }
        request.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void withoutToken_is401() throws Exception {
        assertEquals(401, send("GET", PATH, null, null).statusCode());
        assertEquals(401, send("POST", PATH, null, "{\"host\":\"tcp://10.0.0.7:2375\"}").statusCode());
    }

    @Test
    void withoutRoleAdmin_is403_andChangesNothing() throws Exception {
        assertEquals(403, send("GET", PATH, "user", null).statusCode());
        assertEquals(403, send("POST", PATH, "user", "{\"host\":\"tcp://10.0.0.7:2375\"}").statusCode());
        assertEquals(403, send("DELETE", PATH + "/any", "user", null).statusCode());
        assertEquals(0, repository.count());
        assertFalse(registry.isAllowed("tcp://10.0.0.7:2375"));
    }

    @Test
    void list_showsConfiguredHostsAndTheirSource() throws Exception {
        HttpResponse<String> response = send("GET", PATH, "admin", null);

        assertEquals(200, response.statusCode());
        JsonNode list = json.readTree(response.body());
        assertEquals(2, list.size(), response.body());
        assertEquals("unix:///var/run/docker.sock", list.get(0).get("host").asText());
        assertEquals("default", list.get(0).get("source").asText());
        assertEquals("tcp://10.0.0.5:2375", list.get(1).get("host").asText());
        assertEquals("config", list.get(1).get("source").asText());
    }

    @Test
    void addListRemove_takesEffectWithoutRestart(CapturedOutput output) throws Exception {
        HttpResponse<String> created = send("POST", PATH, "admin",
                "{\"host\":\"tcp://10.0.0.7:2375\",\"description\":\"GPU node\"}");

        assertEquals(201, created.statusCode(), created.body());
        JsonNode entry = json.readTree(created.body());
        String id = entry.get("id").asText();
        assertEquals("tcp://10.0.0.7:2375", entry.get("host").asText());
        assertEquals("GPU node", entry.get("description").asText());
        assertEquals("api", entry.get("source").asText());
        assertEquals("alice", entry.get("addedBy").asText());
        assertTrue(entry.get("addedAt").asText().endsWith("Z"), entry.toString());
        assertEquals(PATH + "/" + id, URI.create(created.headers().firstValue("Location").orElseThrow()).getPath());
        assertTrue(registry.isAllowed("tcp://10.0.0.7:2375"));
        assertTrue(output.getOut().contains("tcp://10.0.0.7:2375") && output.getOut().contains("alice"),
                "who allowed which host is logged");

        JsonNode list = json.readTree(send("GET", PATH, "admin", null).body());
        assertEquals(3, list.size());
        assertEquals(id, list.get(2).get("id").asText());

        assertEquals(204, send("DELETE", PATH + "/" + id, "admin", null).statusCode());
        assertFalse(registry.isAllowed("tcp://10.0.0.7:2375"));
        assertEquals(404, send("DELETE", PATH + "/" + id, "admin", null).statusCode());
    }

    @Test
    void add_duplicate_is409() throws Exception {
        assertEquals(201, send("POST", PATH, "admin", "{\"host\":\"tcp://10.0.0.7:2375\"}").statusCode());

        HttpResponse<String> again = send("POST", PATH, "admin", "{\"host\":\"tcp://10.0.0.7:2375\"}");
        HttpResponse<String> configured = send("POST", PATH, "admin", "{\"host\":\"tcp://10.0.0.5:2375\"}");

        assertEquals(409, again.statusCode());
        assertTrue(again.body().contains("already allowed"), again.body());
        assertEquals(409, configured.statusCode());
        assertEquals(1, repository.count());
    }

    @Test
    void add_invalidHost_is400WithTheReason() throws Exception {
        HttpResponse<String> response = send("POST", PATH, "admin", "{\"host\":\"http://10.0.0.7:2375\"}");
        HttpResponse<String> missing = send("POST", PATH, "admin", "{\"description\":\"no host\"}");

        assertEquals(400, response.statusCode());
        assertTrue(response.body().contains("tcp://"), response.body());
        assertEquals(400, missing.statusCode());
        assertEquals(0, repository.count());
    }
}
