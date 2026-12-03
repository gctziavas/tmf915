# Separate image builder and deployment target: plan

**Status:** 2026-12-03. **Done:** `deploymentTarget` is read and validated, and selects the deployer together with `platform` (the contract part of PR 2, see CHANGELOG). **Deferred** until there is a second builder or target: `imageBuilder`, the `ImageBuilder` / `DeploymentTarget` split (PR 1) and KServe (PR 3). Follows the serving-image fix (branch `fix/serving-image-build`), which builds images with `mlflow models generate-dockerfile` plus `mlflow.docker.system-packages`, then `docker build`.

## Goal

Choose **who builds** a model's serving image independently of **who runs** it, for example an MLflow-generated Dockerfile served on KServe:

```
platform          where the model's files come from      mlflow                         (exists, unchanged)
imageBuilder      how the files become a serving image   mlflow-dockerfile              (new)
deploymentTarget  where the image runs                   docker, later kserve           (exists, unused today)
```

## Current state

- **One class does both.** `DeploymentScheduler` picks the first `PlatformDeployer` whose `supports(model)` is true. The only one, `MlflowDeployer`, matches `platform=mlflow` and calls `MlflowModelService.buildAndDeploy…`, which builds the image (`MlflowDeploymentService.buildImageFromUri`) and runs it (`deployContainer`) on the same Docker daemon (`dockerHost`).
- **`deploymentTarget` already exists, unread.** `MlflowModelService` sets `DOCKER` on models it creates, and `EXTERNAL` on records of models already served elsewhere (created `active`, never deployed). Nothing reads it.
- **Build host and run host are the same daemon.** That suits Docker. A cluster target needs the image in a **registry** it can pull from, built on some daemon.

## Design

### The three characteristics on an `aiModel`

| Characteristic | Values | Default when absent | Who may set it |
|---|---|---|---|
| `platform` | `mlflow` | none: required to deploy, as today | client |
| `imageBuilder` | `mlflow-dockerfile` | the platform's default builder (`mlflow` → `mlflow-dockerfile`) | client, among `aimodel.deployment.allowed-builders` |
| `deploymentTarget` | `docker`; later `kserve`; `external` (already served, nothing to do) | `aimodel.deployment.default-target` (`docker`) | client, among `aimodel.deployment.allowed-targets` |

- Values are case-insensitive, so the existing `DOCKER` and `EXTERNAL` keep their meaning.
- **No change for existing clients.** A request with only `platform=mlflow` deploys exactly as today.
- An unknown or disallowed value, or a combination that cannot work (for example `kserve` without a registry configured), is rejected with `400` on create and PATCH. This is the same mechanism and the same wording style as `dockerHost`.
- The resolved values are **recorded** on the model when it deploys, so undeploy and restart recovery use what actually ran, even if the defaults change later.

### Interfaces

`PlatformDeployer`, the scheduler's interface and the documented plugin point (integration guide 8.3), stays as it is. One new implementation, `BuildAndServeDeployer`, composes two new plugin types:

```java
/** Turns a model's files into a serving image. */
public interface ImageBuilder {
    String name();                                        // "mlflow-dockerfile"
    boolean supports(String platform);                    // which sources it can build from
    BuiltImage build(AiModel model, ImageDestination destination) throws IOException;
}

/** Runs a serving image and stops it again. */
public interface DeploymentTarget {
    String name();                                        // "docker", "kserve"
    ImageDestination destinationFor(AiModel model);       // a Docker daemon, or a registry it pulls from
    List<Characteristic> deploy(AiModel model, BuiltImage image) throws IOException;
    void undeploy(AiModel model);
    default void validateCharacteristics(List<Characteristic> c) {}
}

record ImageDestination(String dockerHost, String registry) {}   // registry null: keep it on dockerHost
record BuiltImage(String reference, String dockerHost) {}        // e.g. "m-846ff…" or "registry.example/m-846ff…@sha256:…"
```

`BuildAndServeDeployer.deploy` resolves the builder and the target, asks the target where the image must be, skips the build if the image is already there (as today), builds (and pushes when the destination is a registry), then hands the image to the target. `supports(model)` is true when a builder exists for the model's `platform`. That covers every model `MlflowDeployer` handles today, which it replaces.

The **endpoint contract stays the target's job**. It returns `endpoint`, and the payload example still comes from the MLflow signature. The `docker` target, and a KServe target running the same image as a custom predictor, both serve MLflow's `/invocations`, so `inferencePayloadExample` is unchanged.

### Where today's code goes

| Today | After |
|---|---|
| `MlflowDeploymentService.buildImageFromUri`, `imageExists`, `removeImage` | `MlflowDockerfileBuilder` (`imageBuilder=mlflow-dockerfile`) |
| Model-URI resolution in `MlflowModelService` (logged model / registry version → artifact URI) | `MlflowDockerfileBuilder` |
| `deployContainer`, `checkOwnership`, `stopContainer`, port scan, labels, `serving-base-url`, `allowed-hosts` | `DockerDeploymentTarget` (`deploymentTarget=docker`) |
| `MlflowDeployer.publicReason` | split: build reasons in the builder, run reasons in the target |
| Image clean-up on undeploy ("keep while another model uses it") | the target that ran it asks the builder to release the image |

Settings keep their names (`mlflow.docker.*`) so existing configurations stay valid; new ones go under `aimodel.deployment.*`.

## Pull requests

1. **Refactor, no behaviour change.** Introduce `ImageBuilder`, `DeploymentTarget` and `BuildAndServeDeployer`; move the code per the table; remove `MlflowDeployer`. All existing tests pass unchanged, except those that name the moved classes, which move with them. New tests cover the composition (builder and target called in order; build skipped when the image exists; failure reasons from each side).
2. **Selectable builder and target.** The `imageBuilder` and `deploymentTarget` characteristics: defaults, allow-lists, validation (`400`), recording, case-insensitive legacy values, `external` never deployed. Docs (integration guide 4.2, 8.3 rewritten for the two plugin types; user guide settings), Postman, CHANGELOG.
3. **KServe target** (own plan). Registry settings and push in the builder (`ImageDestination.registry`); an `InferenceService` with the image as a custom predictor container; readiness from its status; `endpoint` from `status.url`; ownership label; undeploy. Needs a cluster with KServe (raw deployment mode is enough). Unit tests against a mocked Kubernetes API; an integration test on a local cluster (kind or k3s).

## Decisions

| # | Decision | Recommendation |
|---|---|---|
| B1 | Names | `imageBuilder`, and reuse `deploymentTarget` (it already exists with this meaning) |
| B2 | Who chooses | The client per model, within operator allow-lists, as with `dockerHost`. Operator defaults keep requests short. |
| B3 | Choice on the specification too | Not now. Later a publisher could suggest a builder (for example a prebuilt image) with a specification characteristic, overridable per model. |
| B4 | Order | After `fix/serving-image-build` is merged, as a separate PR series |
