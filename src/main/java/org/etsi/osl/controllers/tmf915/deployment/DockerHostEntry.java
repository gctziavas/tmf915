package org.etsi.osl.controllers.tmf915.deployment;

/**
 * One Docker host clients may name in the {@code dockerHost} characteristic, as
 * {@code GET /admin/dockerHost} lists it.
 *
 * @param id          set for hosts added through the API, the id to {@code DELETE}; {@code null}
 *                    for hosts from configuration, which only a configuration change removes
 * @param host        the Docker host URI; {@code null} for the default entry when
 *                    {@code mlflow.docker.host} is empty (the API server's local Docker socket)
 * @param source      {@code default} ({@code mlflow.docker.host}), {@code config}
 *                    ({@code mlflow.docker.allowed-hosts}) or {@code api}
 * @param addedAt     ISO-8601 instant, for {@code api} entries
 */
public record DockerHostEntry(String id, String host, String description, String source,
                              String addedBy, String addedAt) {
}
