package org.etsi.osl.controllers.tmf915.api;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.etsi.osl.controllers.tmf915.deployment.DockerHostEntry;
import org.etsi.osl.controllers.tmf915.deployment.DockerHostRegistry;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.support.ServletUriComponentsBuilder;

import java.util.List;

/**
 * Administration of the Docker hosts clients may name in an AiModel's {@code dockerHost}
 * characteristic (not part of TMF 915). Changes apply at once, without a restart. Requires
 * {@code ROLE_ADMIN}.
 */
@RestController
@RequestMapping("${openapi.aiManagement.base-path:/tmf-api/AiM/v4}/admin/dockerHost")
@PreAuthorize("hasAuthority('ROLE_ADMIN')")
@Tag(name = "admin", description = "Server administration (ROLE_ADMIN), not part of TMF 915")
public class DockerHostAdminController {

    /** Body of {@code POST /admin/dockerHost}. */
    public record DockerHostRequest(String host, String description) {
    }

    private final DockerHostRegistry registry;

    public DockerHostAdminController(DockerHostRegistry registry) {
        this.registry = registry;
    }

    @Operation(summary = "List the Docker hosts clients may deploy to",
            description = "The default host (mlflow.docker.host), hosts from mlflow.docker.allowed-hosts, "
                    + "then hosts added through this API, each with its source.")
    @GetMapping(produces = "application/json")
    public List<DockerHostEntry> list() {
        return registry.list();
    }

    @Operation(summary = "Allow a Docker host",
            description = "From now on clients may name it in the dockerHost characteristic. 400: not a tcp://, "
                    + "ssh:// or unix:/// URI; 409: already allowed.")
    @PostMapping(consumes = "application/json", produces = "application/json")
    public ResponseEntity<DockerHostEntry> add(@RequestBody DockerHostRequest request, Authentication authentication) {
        DockerHostEntry added = registry.add(request.host(), request.description(), authentication.getName());
        return ResponseEntity.created(ServletUriComponentsBuilder.fromCurrentRequest()
                        .path("/{id}").buildAndExpand(added.id()).toUri())
                .body(added);
    }

    @Operation(summary = "Stop allowing a Docker host added through this API",
            description = "Models already running there keep running and can still be stopped; new deployments "
                    + "there are refused. 404: unknown id (hosts from configuration have none).")
    @DeleteMapping("/{id}")
    public ResponseEntity<Void> remove(@PathVariable String id, Authentication authentication) {
        registry.remove(id, authentication.getName());
        return ResponseEntity.noContent().build();
    }
}
