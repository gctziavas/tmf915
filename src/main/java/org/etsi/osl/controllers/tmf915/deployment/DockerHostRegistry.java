package org.etsi.osl.controllers.tmf915.deployment;

import org.etsi.osl.controllers.tmf915.model.AllowedDockerHost;
import org.etsi.osl.controllers.tmf915.repo.AllowedDockerHostRepository;
import org.etsi.osl.controllers.tmf915.reposervices.ConflictException;
import org.etsi.osl.controllers.tmf915.reposervices.ResourceNotFoundException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * The Docker daemons clients may name in an AiModel's {@code dockerHost} characteristic:
 * <ul>
 *   <li>{@code mlflow.docker.host}, the server's default ({@code default});</li>
 *   <li>{@code mlflow.docker.allowed-hosts} ({@code config});</li>
 *   <li>hosts administrators add at runtime with {@code POST /admin/dockerHost}, stored in the
 *       database ({@code api}).</li>
 * </ul>
 * Without this limit a client could make the server build images, with artifacts fetched using
 * the server's S3 credentials, on any daemon it names. The database is read on every check, so
 * a change applies at once, on every instance of the API.
 *
 * <p>{@code mlflow.docker.allow-any-host=true} turns the check off: every host is accepted.
 * Only for trusted networks where every user may receive every model's files.
 */
@Service
public class DockerHostRegistry {

    public static final String SOURCE_DEFAULT = "default";
    public static final String SOURCE_CONFIG = "config";
    public static final String SOURCE_API = "api";

    private static final Logger log = LoggerFactory.getLogger(DockerHostRegistry.class);

    /** Docker host URIs an administrator may add: what DOCKER_HOST accepts, minus anything unusual. */
    private static final List<Pattern> HOST_FORMATS = List.of(
            Pattern.compile("tcp://[A-Za-z0-9.-]+(:[0-9]{1,5})?"),
            Pattern.compile("ssh://([A-Za-z0-9._-]+@)?[A-Za-z0-9.-]+(:[0-9]{1,5})?"),
            Pattern.compile("unix:///[A-Za-z0-9._/-]+"));

    private final AllowedDockerHostRepository repository;
    private final String defaultHost;
    /** The default host, then {@code mlflow.docker.allowed-hosts}, normalised. Never changes. */
    private final Set<String> configuredHosts;
    private final boolean allowAnyHost;

    /** With the check on ({@code allow-any-host=false}). */
    public DockerHostRegistry(AllowedDockerHostRepository repository, String defaultHost, String allowedHosts) {
        this(repository, defaultHost, allowedHosts, false);
    }

    @Autowired
    public DockerHostRegistry(AllowedDockerHostRepository repository,
                              @Value("${mlflow.docker.host:}") String defaultHost,
                              @Value("${mlflow.docker.allowed-hosts:}") String allowedHosts,
                              @Value("${mlflow.docker.allow-any-host:false}") boolean allowAnyHost) {
        this.repository = repository;
        this.defaultHost = normalise(defaultHost);
        this.configuredHosts = Collections.unmodifiableSet(parseConfigured(defaultHost, allowedHosts));
        this.allowAnyHost = allowAnyHost;
        if (allowAnyHost) {
            log.warn("mlflow.docker.allow-any-host=true: clients may deploy to any Docker host they name, "
                    + "and that host receives the model's files");
        }
    }

    /** Comma-separated list, plus the default host first if one is configured. */
    static Set<String> parseConfigured(String defaultHost, String configured) {
        Set<String> hosts = new LinkedHashSet<>();
        String normalisedDefault = normalise(defaultHost);
        if (normalisedDefault != null) {
            hosts.add(normalisedDefault);
        }
        if (configured != null) {
            Arrays.stream(configured.split(","))
                    .map(DockerHostRegistry::normalise)
                    .filter(Objects::nonNull)
                    .forEach(hosts::add);
        }
        return hosts;
    }

    /**
     * Trims the value and removes characters that have no place in a {@code DOCKER_HOST} URI
     * (shell metacharacters, whitespace). {@code null} for an absent or blank value.
     */
    public static String normalise(String dockerHost) {
        if (dockerHost == null || dockerHost.trim().isEmpty()) {
            return null;
        }
        // Valid Docker hosts are generally tcp://1.2.3.4:2375, unix:///var/run/docker.sock, ssh://user@host
        return dockerHost.trim().replaceAll("[^a-zA-Z0-9://\\.\\-@_]", "");
    }

    /** Whether a client may name this host. Absent or blank is allowed: it means the default host. */
    public boolean isAllowed(String requested) {
        String host = normalise(requested);
        return allowAnyHost || host == null || configuredHosts.contains(host) || repository.existsByHost(host);
    }

    /** Every allowed host: the default, then configured ones, then those added through the API, oldest first. */
    public List<DockerHostEntry> list() {
        List<DockerHostEntry> entries = new ArrayList<>();
        entries.add(new DockerHostEntry(null, defaultHost, null, SOURCE_DEFAULT, null, null));
        configuredHosts.stream()
                .filter(h -> !h.equals(defaultHost))
                .forEach(h -> entries.add(new DockerHostEntry(null, h, null, SOURCE_CONFIG, null, null)));
        if (allowAnyHost) {
            entries.add(new DockerHostEntry(null, "*", "mlflow.docker.allow-any-host=true: every host is accepted",
                    SOURCE_CONFIG, null, null));
        }
        repository.findAllByOrderByAddedAtAsc().forEach(h -> entries.add(entry(h)));
        return entries;
    }

    /**
     * Allows a host from now on.
     *
     * @throws IllegalArgumentException if it is not a {@code tcp://}, {@code ssh://} or
     *                                  {@code unix:///} URI, or the description is too long
     * @throws ConflictException        if the host is allowed already
     */
    public DockerHostEntry add(String host, String description, String addedBy) {
        String value = host == null ? "" : host.trim();
        if (value.length() > AllowedDockerHost.MAX_HOST_LENGTH
                || HOST_FORMATS.stream().noneMatch(p -> p.matcher(value).matches())) {
            throw new IllegalArgumentException("Not a Docker host URI: '" + abbreviate(value) + "'. Use tcp://host:port, "
                    + "ssh://user@host[:port] or unix:///path/to/docker.sock (at most "
                    + AllowedDockerHost.MAX_HOST_LENGTH + " characters).");
        }
        String text = description == null || description.isBlank() ? null : description.trim();
        if (text != null && text.length() > AllowedDockerHost.MAX_DESCRIPTION_LENGTH) {
            throw new IllegalArgumentException("description is longer than "
                    + AllowedDockerHost.MAX_DESCRIPTION_LENGTH + " characters");
        }
        if (value.equals(defaultHost)) {
            throw new ConflictException("'" + value + "' is already allowed: it is the server's default Docker host "
                    + "(mlflow.docker.host).");
        }
        if (configuredHosts.contains(value)) {
            throw new ConflictException("'" + value + "' is already allowed by mlflow.docker.allowed-hosts.");
        }
        if (repository.existsByHost(value)) {
            throw new ConflictException("'" + value + "' is already allowed. GET /admin/dockerHost lists it.");
        }
        AllowedDockerHost saved;
        try {
            saved = repository.save(new AllowedDockerHost(UUID.randomUUID().toString(), value, text, addedBy, Instant.now()));
        } catch (DataIntegrityViolationException e) {
            // Added by someone else since the check above.
            throw new ConflictException("'" + value + "' is already allowed. GET /admin/dockerHost lists it.");
        }
        log.info("Docker host {} allowed by {} (id {})", value, addedBy, saved.getId());
        return entry(saved);
    }

    /**
     * Stops allowing a host added through the API. Models already running there keep running and
     * can still be stopped; new deployments there are refused.
     *
     * @throws ResourceNotFoundException for an unknown id, including hosts from configuration
     */
    public DockerHostEntry remove(String id, String removedBy) {
        AllowedDockerHost host = repository.findById(id).orElseThrow(() -> new ResourceNotFoundException(
                "No Docker host with id '" + abbreviate(id) + "'. Hosts from configuration (mlflow.docker.host, "
                        + "mlflow.docker.allowed-hosts) have no id: remove them by changing the configuration."));
        repository.delete(host);
        log.info("Docker host {} no longer allowed: removed by {} (id {}, added by {})",
                host.getHost(), removedBy, host.getId(), host.getAddedBy());
        return entry(host);
    }

    private static DockerHostEntry entry(AllowedDockerHost h) {
        return new DockerHostEntry(h.getId(), h.getHost(), h.getDescription(), SOURCE_API, h.getAddedBy(),
                h.getAddedAt() == null ? null : h.getAddedAt().toString());
    }

    /** Client input echoed in a message: at most 100 characters. */
    private static String abbreviate(String value) {
        return value.length() <= 100 ? value : value.substring(0, 100) + "…";
    }
}
