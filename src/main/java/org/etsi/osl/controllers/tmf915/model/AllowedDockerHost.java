package org.etsi.osl.controllers.tmf915.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;

import java.time.Instant;

/**
 * A Docker daemon an administrator allowed at runtime ({@code POST /admin/dockerHost}), in
 * addition to {@code mlflow.docker.host} and {@code mlflow.docker.allowed-hosts}. Not part of
 * TMF 915.
 */
@Entity
@Table(name = "aim915_docker_host", uniqueConstraints = @UniqueConstraint(columnNames = "host"))
public class AllowedDockerHost {

    public static final int MAX_HOST_LENGTH = 255;
    public static final int MAX_DESCRIPTION_LENGTH = 500;

    @Id
    private String id;

    @Column(nullable = false, length = MAX_HOST_LENGTH)
    private String host;

    @Column(length = MAX_DESCRIPTION_LENGTH)
    private String description;

    private String addedBy;

    private Instant addedAt;

    protected AllowedDockerHost() {
    }

    public AllowedDockerHost(String id, String host, String description, String addedBy, Instant addedAt) {
        this.id = id;
        this.host = host;
        this.description = description;
        this.addedBy = addedBy;
        this.addedAt = addedAt;
    }

    public String getId() {
        return id;
    }

    public String getHost() {
        return host;
    }

    public String getDescription() {
        return description;
    }

    public String getAddedBy() {
        return addedBy;
    }

    public Instant getAddedAt() {
        return addedAt;
    }
}
