# Changelog

Client-visible changes. Releases are not tagged yet; everything below is on `main` or on its way there.

## Unreleased

### Changed

- **No MinIO dependency.** S3 access uses the AWS SDK for Java (`software.amazon.awssdk:s3`, path-style, optional `MLFLOW_S3_REGION`) instead of the MinIO client; any S3 service works. The `full` profile's store is silo (`pgsty/silo`, services `silo` and `silo-init`, volume `silo-data`) instead of the MinIO mirrors. Settings are unchanged.
- **Licence:** Apache-2.0 (was GPL-3.0).
- **`inferencePayloadExample`** is the example MLflow logged with the model (`serving_input_example.json`) when there is one; otherwise it is built from the signature, with valid timestamps for datetime columns.

### Added

- **Model download** (TMF 915 extension): `GET /tmf-api/AiM/v4/aiModelSpecification/{id}/artifacts` streams a model's files as a zip, so clients can load the model in their own code without access to MLflow or MinIO. Requires `ROLE_USER`. Answers `404` (unknown id, not downloadable, or opted out), `413` (above `aimodel.artifacts.max-download-bytes`, 2 GB by default) and `503` (storage unavailable), each with a plain-text reason. Downloads are cut off after `aimodel.artifacts.download-timeout` (15 minutes by default). See `docs/INTEGRATION_GUIDE.md` section 5.
- New fields on specifications synced from MLflow: the characteristics `platform` (`mlflow`) and `artifactFormat` (`mlflow-model`), and, for downloadable models, an `attachment` of `@type` `ModelArtifactAttachment` with the download `href`, format, `mimeType` and `size`. Existing specifications get the attachment after the next start.
- **ONNX downloads:** a model logged with an ONNX copy (`log_model(..., extra_files=["model.onnx"])`) is offered in a second format, `onnx`: a second `ModelArtifactAttachment` and `GET …/artifacts?format=onnx`, a zip holding just `model.onnx`, which ONNX Runtime runs in any language. `?format=` names any format a specification offers; an unknown one is `404`, a malformed one `400`. Without `format`, the download is unchanged. See `docs/MODEL_PUBLISHING_GUIDE.md` section 3.
- The MCP tools `listAvailableAiModelSpecifications` and `getAiModelSpecification` return `downloads` for each specification: the formats it can be downloaded in, with `href` and `sizeBytes`. Downloading still needs a token.
- **Docker hosts can be allowed at runtime** (not part of TMF 915): `GET`, `POST` and `DELETE /tmf-api/AiM/v4/admin/dockerHost[/{id}]`, for `ROLE_ADMIN` only (`403` otherwise). Hosts added there are stored in the database (new table `aim915_docker_host`) and accepted in the `dockerHost` characteristic at once, without a restart, alongside `mlflow.docker.host` and `mlflow.docker.allowed-hosts`. `POST` answers `400` for anything but a `tcp://`, `ssh://` or `unix:///` URI and `409` for a host already allowed. Removing a host refuses new deployments there; running models keep running and can still be stopped. The new setting `mlflow.docker.allow-any-host` (default `false`) turns the check off for trusted networks. See `docs/USER_GUIDE.md` section 8.1.
- **Find specifications by name and version:** `GET /aiModelSpecification?name=…&version=…&lifecycleStatus=…`, exact match, combined with AND, together with `fields`, `offset` and `limit`. MCP tool `findAiModelSpecifications(name, version)`. For a model logged to MLflow, `name` is the experiment and `version` the logged model id.
- **Model cards:** a `model_card.json` stored with a model (`artifacts/model_card.json`, or `model_card.json` at the root) fills `modelTrainingData` and `modelEvaluationData`, and adds the characteristics `task`, `targetColumn`, `primaryMetric`, `featureCount`, `inferenceMode` and `automlEngine`. Format: `docs/schemas/model-card-v1.json`. Invalid or oversized cards (over 256 KB) are ignored. See `docs/MODEL_PUBLISHING_GUIDE.md` section 3.
- Publishers can opt a model out of downloads with the MLflow tag `downloadable=false`, or by setting the characteristic `downloadable` to `false` on the specification.

### Fixed

- **Model deployments failed at the image build.** The API image installed the newest `mlflow`, and MLflow 3.13 removed the `--enable-mlserver` option the build passed, so every `mlflow models build-docker` call failed (and so did the `virtualenv` retry). The API image now pins `mlflow==3.18.0`, the MLflow server's version (build argument `MLFLOW_VERSION`), and builds images without MLServer, with MLflow's own scoring server: same `/invocations` endpoint, request formats and `{"predictions": …}` response. MLServer's own protocol (`/v2/models/…`), which the API never offered or documented, is not available on newly built images; images built earlier are reused unchanged.
- **Models using LightGBM, XGBoost or other OpenMP libraries crashed when their container started** (`libgomp.so.1: cannot open shared object file`): MLflow's `python:<version>-slim` base image lacks `libgomp1`. Images are now built from `mlflow models generate-dockerfile` plus the Debian packages in the new setting `mlflow.docker.system-packages` (default `libgomp1`), then `docker build`.

- **Tokens from the demo Keycloak realm had no `sub` claim**, so the server could not tell who downloaded a model (the log said `user=null`). Keycloak 25 and later add `sub` through the `basic` client scope, which the client `osapiWebClientId` in `docker/keycloak/openslice-realm.json` did not list; it now does. The API also falls back to `preferred_username` for tokens without `sub`, from any Keycloak. An existing stack keeps the realm it imported (Keycloak skips realms that exist): add the scope in the Keycloak admin console (realm `openslice`, Clients, `osapiWebClientId`, Client scopes, Add client scope, `basic`, as Default).
- MLflow classic Model Registry: versions whose `source` is a full URI (for example `s3://mlflow/…`) were never catalogued, because the artifact check prefixed the bucket a second time (`s3://mlflow/s3://mlflow/…`) and always found nothing.

- **`PATCH` erased lists the client did not send**, on both `aiModel` and `aiModelSpecification`. A PATCH of, say, `description` or `state` emptied `note` (including deployment failure reasons), `software`, `relatedParty`, `attachment`, `constraint` and every other list attribute that was left out. Now an omitted list is kept, a sent list replaces the stored one, and `[]` clears it. `serviceCharacteristic` and `specCharacteristic` still merge by `name`. Data already erased by earlier PATCHes cannot be restored by this fix.

### Changed

- **`deploymentTarget` selects where a model is served**, separately from `platform`, which now only says where its files come from (`mlflow`). Absent, it is `docker`, so requests and stored models without it behave as before. Values are case-insensitive (`DOCKER` and `EXTERNAL`, written by earlier versions, keep their meaning). An unknown value is rejected with `400` naming the available targets, and so is requesting `reserved` for a model whose target is `external` (served elsewhere), which before stayed `reserved` for good. For deployer authors: `PlatformDeployer` has a new default method `deploymentTarget()` (`docker`), and `supports` should check the target too.

- Image builds have a configurable limit, `mlflow.docker.build-timeout-minutes` (default 20; before, a fixed 10 minutes). Images with AutoML libraries took 7 to 11 minutes in testing.

- **The catalog waits until a logged model is complete.** A model is published only once MLflow reports it ready, and one minute after that (`aimodel.catalog.sync.settle-ms`), so metrics linked right after `log_model` are in its catalog entry; before, a sync tick in between created the entry without them, for good. New models therefore appear one to two minutes after logging instead of up to one. Models MLflow reports as still being written (a script stopped during `log_model`) or as failed are not published. Classic Model Registry versions are unaffected.
- The catalog sync is now platform-neutral (`CatalogSyncService` with one `CatalogSource` per platform). For operators: its schedule settings are `aimodel.catalog.sync.interval-ms` and `aimodel.catalog.sync.full-interval-ms`; the old `mlflow.sync.interval-ms` and `mlflow.sync.full-interval-ms` are still read when the new ones are unset. Its log lines start with `Catalog sync (mlflow…)` instead of `MLflow sync`. API clients see no change.

- `INTEGRATION_GUIDE.md`: sections 5 to 8 are now 6 to 9 (new section 5, "Using a model as a library").
- The `mlflow.s3-endpoint-url`, `s3-access-key` and `s3-secret-key` settings in `application.yml` now take effect; before, only the `MLFLOW_S3_*` environment variables did. Environment variables still win.
- A `PATCH` of a specification can no longer remove or replace its download attachments.
- Download attachments name their format: `href` ends in `?format=<attachmentType>` and `name` is `<name>-<version>-<format>.zip`, also on specifications catalogued earlier (set whenever a specification is read or stored). The link without `format` still works.
