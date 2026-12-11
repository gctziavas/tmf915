# ConversaML AutoML to TMF 915: integration plan

Take a [ConversaML](https://github.com/gctziavas/ConversaML) run (intent-driven, automated feature engineering), hand its engineered dataset to an established **AutoML tool** (AutoGluon first) that picks and tunes a model, log the result to MLflow, and let this API publish it as an `aiModelSpecification` that clients can deploy, call and download. ConversaML engineers the features; it does not become an AutoML tool.

This plan lists what exists on both sides, what is missing, the decisions to make first, and the pull requests in order. PRs marked **C** land in ConversaML, PRs marked **T** in this repository. It follows the working rules of [`BUG_FIX_PLAN.md`](BUG_FIX_PLAN.md) and the format of [`MODEL_ARTIFACT_ACCESS_PLAN.md`](MODEL_ARTIFACT_ACCESS_PLAN.md).

## Goal

A user states an intent in ConversaML, for example "classify the jamming type in `label`, tree models only, under 10 ms per row". Then:

1. ConversaML engineers and selects features, as it does today.
2. ConversaML exports an **engineered dataset package**: the train and test splits with the selected features, a manifest (task, target, metric, constraints) and the **replayable feature pipeline** that turns raw rows into those features.
3. An **AutoML runner**, in its own environment, maps the manifest onto the AutoML tool's settings, trains on the training split, scores the test split once, and logs the winner to the MLflow server this API watches, **bundled with the feature pipeline**. The bundle takes the **raw** input columns, not the engineered ones.
4. About a minute later it is an `aiModelSpecification`, with its metrics, training data and evaluation in TMF 915 fields.
5. A client deploys it with `POST /aiModel`, sends raw rows to `/invocations`, and gets the same predictions the runner computed locally.

## Why the feature pipeline must travel with the dataset

The engineered dataset is enough to **train** a model, but not to **use** it. The model expects columns such as `rssi_iqr` that exist only because ConversaML's agents wrote code to compute them. A client holding a new raw row cannot produce them. So the package carries the feature pipeline, and the deployed bundle runs it before the AutoML model: raw row → ConversaML features → AutoGluon prediction. Without it, every client would have to reimplement LLM-written feature code (decision M2).

## Non-goals

- **No AutoML inside ConversaML.** Model search is the tool's job; ConversaML only maps its intent onto the tool's settings.
- **No new TMF 915 resources.** Monitor, rule, alarm and AI contract stay `501`. Drift monitoring and automatic retraining are follow-ups.
- **Tasks:** classification and regression on tabular data only. Neural-network models in the AutoML tool are off by default, because they bring PyTorch into the serving image.
- **No ONNX for bundled models.** The feature pipeline is arbitrary Python, and an AutoGluon ensemble does not convert. Bundled models are offered as `mlflow-model` only.
- **No push into this API.** The catalog stays pull-based from MLflow. The runner writes to MLflow and only *reads* this API (to find and optionally deploy its model).
- **No change to the paper's results.** Everything new is off by default. A ConversaML run with default settings produces the same artefacts as before.

## Current state (2026-11-27)

### What already fits

- **This API needs nothing per model.** Any MLflow 3 logged model in its tracking server, with artifacts in the configured MinIO bucket, becomes a specification ([publishing guide, checklist](MODEL_PUBLISHING_GUIDE.md#1-checklist)). Deployment uses `mlflow models build-docker`, so any model `mlflow models serve` can serve works.
- **The dataset export mostly exists.** The synthesiser already uploads the selected splits (`data/train_final.parquet`, `data/test_final.parquet`), `intent.json` and `feature_report.json` to MinIO `experiments/<id>/`. Missing: a manifest an AutoML tool can act on, and the feature pipeline.
- **ConversaML's fit/apply contract** ([`docs/fit-apply-contract.md`](https://github.com/gctziavas/ConversaML/blob/paper/tmlcn/docs/fit-apply-contract.md)) already has the shape inference needs. Each transforming stage registers `fit(train) -> params` and `apply(df, params) -> df`. The pipeline runs them on every split and rejects an `apply` that computes statistics from the frame it is given. It exists only on branch `paper/tmlcn`, 33 commits ahead of `main`.
- **AutoGluon is already wired** in ConversaML as an experiment baseline (`experiments/baselines/autogluon.py`), and the repository already runs tools with conflicting dependencies in their own environment (`.venv-autofe` for tsfresh and OpenFE).
- **ConversaML's typed `ModelIntent`** (`task`, `model_family`, `interpretability`, `max_features`, `forbidden_columns`) maps onto AutoML settings directly.
- **Shared storage.** Both use S3-compatible MinIO. ConversaML keeps datasets and run artefacts in buckets `datasets/` and `experiments/`. This API reads model files only under `aimodel.artifacts.allowed-locations` (`s3://mlflow/` by default), which is where the MLflow server puts them.

### Gaps

| # | Area | ConversaML today | This API today | Gap |
|---|---|---|---|---|
| G1 | **Feature pipeline** | `fit`/`apply` are run in-process and discarded. Neither their source nor the fitted `params` is saved: `preparation_log.json` and `feature_log.json` hold descriptions only (`log_transform` stores `{}` as params). Other column changes run outside fit/apply: the generator's deterministic fallback features, unlogged-feature detection, array-column drop and split propagation. | n/a | **Blocker.** A model trained on the engineered dataset cannot be served on new raw data. |
| G2 | **Handoff** | Selected splits are exported, but with no manifest (task, metric, column types, constraints, which split is held out). | n/a | Nothing an AutoML tool can consume without hand-written glue. |
| G3 | **AutoML and tracking** | AutoGluon runs only inside the experiment harness. No MLflow. | Discovers MLflow 3 logged models. | No runner that trains on a package, bundles the result and logs it. |
| G4 | **Catalog metadata** | Rich: intent, feature lineage, raw-floor verdict, leakage checks, constraint violation rate (CVR). | Maps params, tags (flattened into one string) and metrics whose names contain `accuracy`, `f1`, `r2`, `score` and a few others (hard-coded). `modelTrainingData` and `modelEvaluationData` exist as JSON columns but are never filled. | Training data, evaluation protocol and lineage do not reach the catalog. Metrics such as latency, model size or CVR are filtered out. |
| G5 | **Catalog lookup** | n/a | `GET /aiModelSpecification` supports only `fields`, `offset` and `limit`. | A publisher cannot find "its" specification by version without paging the whole catalog. |
| G6 | **Sync timing** | n/a | A model is published as soon as *any* artifact file exists (`hasArtifacts`), regardless of the logged model's status. The entry is never updated afterwards. | Metrics logged right after `log_model`, or a model still uploading, can be missing from the catalog for good. |
| G7 | **Serving** | n/a | Image build and inference verified for scikit-learn models (`scripts/verify_model_artifacts.py`). | Not verified for a pyfunc model with `code_paths`, AutoGluon and smolagents dependencies, or string and array-valued input columns. The signature parser turns unknown types into `"sample_string"`. |
| G8 | **Automation access** | n/a | The demo realm has one user, used with the password grant. | No service-account client for an automated publisher. |

## Design

### End to end

```mermaid
flowchart LR
    subgraph CML["ConversaML"]
        FE["feature loop<br/>(unchanged)"] --> RF["raw floor"] --> PKG["export package<br/>(new)"]
    end
    PKG -->|"train/test parquet, manifest,<br/>feature pipeline (MinIO)"| RUN["AutoML runner (new)<br/>own environment<br/>AutoGluon adapter"]
    RUN -->|"one run; winner:<br/>pyfunc log_model"| MLF[("MLflow + MinIO<br/>s3://mlflow/")]
    MLF -->|"sync, ~1 min"| SPEC["aiModelSpecification<br/>+ model card fields"]
    RUN -.->|"find by version,<br/>optional deploy"| SPEC
    SPEC --> AIM["aiModel → /invocations<br/>(raw rows in)"]
```

### Changes in ConversaML

```
ingest → intent → examiner → preparer → generator ⇄ selector → evaluator   (feature loop, unchanged)
                                                                   │
                         raw_floor (moved out of the synthesiser) ◀┘
                                │
                             package (export) → synthesiser → END

fe-automl <experiment_id | package path>                                    (separate command and environment)
```

- **ConversaML ends at the dataset package.** The runner is a separate command in its own virtual environment, as `.venv-autofe` is for tsfresh and OpenFE, so AutoGluon's dependency pins cannot move the frozen pipeline. ConversaML itself gains no MLflow or AutoML dependency.
- **The runner works on any package**, so a finished run can be trained again with other settings, or with a second tool, without rerunning the LLM stages.
- **The raw floor becomes its own node** before the export. Today it runs inside the synthesiser, after the point where the package needs the final feature set.
- **The `package` node is skipped unless enabled** (`export_package`, default `false`). New state fields are declared on `FEPipelineState`: an undeclared field (`raw_floor`) was once silently discarded by LangGraph on every run.

### The feature pipeline (closes G1)

A run's feature pipeline is an ordered list of **steps**. Replaying them on raw rows gives the columns of the exported dataset.

| Step kind | Produced by | Recorded as |
|---|---|---|
| `fit_apply` | preparer `register_transform`, generator `register_features` (`new_columns_only`) | Source of `fit`, `apply` and the helpers and imports they use; `params`; authorised imports; input and output columns |
| `builtin` | generator fallback features, unlogged-feature detection, array-column drop, `_sanitise_dataframe`; split propagation if still reachable under the contract (to be audited in C1b) | Name, version and parameters of a function in `conversaml-runtime` |
| `select` | selector, plus `_screen_selected_features` in the evaluator node | Final ordered feature list |
| `raw_floor` | `_enforce_raw_floor` | If raw won, the pipeline is the raw columns only, and the card says so |

The evaluator's `encode_pair` one-hot encoding is ConversaML's scoring rule, not part of the export: AutoGluon handles categorical columns itself, and better for tree models.

**Capturing the source.** Functions defined in the smolagents sandbox reach the host as callables without source. The executor is wrapped so that every code block it runs is recorded. At registration, the definitions are extracted from those blocks with `ast`: `import`, `def`, `class`, and top-level assignments of literal constants, keeping the last definition of each name. Nothing else is replayed, in particular no call to `get_dataframe`.

**Checked, not trusted** (the contract's own rule). At registration, the step is replayed in a fresh executor with round-tripped `params` on the first 1,024 rows of each split. The result must equal what the pipeline kept; the prefix test already established that a prefix gives the same values. On a mismatch, a missing name or unserialisable `params` (for example a function defined in the sandbox), registration fails with a message for the agent, which then retries through self-correction like any other contract violation.

**Replay runtime.** `conversaml-runtime` is a separately installable distribution (its own `pyproject.toml`) without ConversaML's LLM stack: pandas, numpy, joblib, and smolagents for the interpreter. The runner's environment and the serving image install it, not ConversaML. `fit_apply` steps run in smolagents' `LocalPythonExecutor`, pinned to the training version, with the same import allow-list and IO guard (decision M3).

**Across environments.** `params` are fitted in ConversaML's environment and loaded in the runner's and the serving image's. They are stored as numpy arrays and plain Python where possible (joblib only as a fallback), with the pandas and numpy versions recorded, and the runner repeats the parity check in its own environment.

**Package-time parity.** The `package` node replays the whole pipeline on the raw test split without its target. The result must equal the exported `test.parquet` features (same columns, order and dtypes; floats within 1e-6). If it does not, the package is marked not publishable, with the reason.

**Row independence.** The prefix test admits causal lags and trailing windows, which need earlier rows. A single-row request cannot compute them. `package` compares `transform(df.iloc[[i]])` with `transform(df).iloc[i]` on a sample of rows. If they differ, the package is marked `inference_mode=batch`, with the history length found (decision M9).

### The engineered dataset package (closes G2)

Written to MinIO next to the run's other artefacts:

```
experiments/<experiment_id>/automl_input/
    manifest.json        schema version; task, target, primary metric; intent constraints;
                         column types (numeric / categorical / array); split, seed, row counts;
                         source dataset digest; raw-floor verdict; replay latency; inference_mode;
                         publishable (and why not)
    train.parquet        selected features + target; categoricals left as categoricals
    test.parquet         same columns; held out: the tool neither trains nor tunes on it
    feature_pipeline/    raw columns → the columns above
        pipeline.json    ordered steps, column contracts, allow-lists, versions, code hashes
        steps/…, params/…
    feature_card.json    feature lineage, leakage checks, CVR: the features half of the model card
```

The manifest is the contract between ConversaML and any AutoML tool. Its JSON Schema lives in ConversaML (`docs/schemas/automl-package-v1.json`). New typed intent fields feed it, so they can be checked deterministically like the existing ones: `automl_metric` (default macro-F1 for classification, the harness's metric, and R² for regression), `max_inference_latency_ms`, `max_model_size_mb` and `min_score`.

### The AutoML runner (closes G3)

`fe-automl` reads a package, validates the manifest, and drives the tool through an **adapter**, so that a second tool is one class:

```python
class AutoMLAdapter(Protocol):
    name: str
    def fit(self, train: pd.DataFrame, manifest: Manifest, work_dir: Path) -> None: ...
    def predict(self, X: pd.DataFrame) -> np.ndarray: ...
    def leaderboard(self) -> pd.DataFrame: ...
    def export(self, bundle_dir: Path) -> list[str]: ...   # writes the model files, returns pip requirements
```

**Manifest to AutoGluon** (`TabularPredictor` and `fit`; check the names against the pinned AutoGluon 1.x version):

| Manifest | AutoGluon |
|---|---|
| task, target | `problem_type` (`binary`, `multiclass`, `regression`), `label` |
| `automl_metric` | `eval_metric` (`f1_macro`, `r2`, …) |
| `model_family: tree_based` | `included_model_types`: GBM, CAT, XGB, RF, XT |
| `linear` | LR |
| `neural_network` | NN_TORCH, FASTAI (adds PyTorch to the serving image) |
| `any` or none | defaults, minus neural networks unless allowed |
| `interpretability: high` | one model: no bagging, stacking or weighted ensemble |
| `max_inference_latency_ms` | `infer_limit` per row, **minus the replay latency** measured by `package` |
| `max_model_size_mb` | checked after fitting; then a deployment clone, `refit_full` or a lighter preset |
| run settings | `presets`, `time_limit` |

**Protocol:**

- Fit on the training split only; AutoGluon's own validation and bagging stay inside it. Score the test split **once**, after fitting.
- Shrink before bundling: keep only the models needed for prediction (deployment clone).
- **Implausibility guard:** a validation score of 0.999 or more holds publication for human approval. The leak checks upstream are evidence of leakage, never proof of its absence.
- **Optional raw arm** (`--compare-raw`): fit the same tool, with the same settings, on the raw columns. That is the honest floor for an external tool, and it answers the paper's question directly: does ConversaML improve AutoGluon?
- **Reproducibility:** with a `time_limit` budget, the result depends on the machine. The runner records versions, settings, hardware and the full leaderboard. The paper's comparisons stay on the experiment harness.
- Output: `automl_report.json` (leaderboard, settings, versions, test scores, latency p50/p95 for 1 and 1,000 rows including replay, size), written next to the package.

### What is logged to MLflow

The runner logs; ConversaML does not talk to MLflow.

| MLflow item | Content | Effect in this API |
|---|---|---|
| Experiment | `catalog_name` (decision M6) | The specification's `name`. Each new runner invocation's model is a new `version` of it. |
| Run, one per invocation | Params: intent fields, LLM model per agent, ConversaML git commit, dataset, tool, tool version, presets, time limit. Tag `conversaml.experiment_id`, link to the MinIO run folder. `mlflow.log_input` with the dataset's digest and schema, no rows. Leaderboard, `automl_report.json` and the package manifest as run artifacts. | Not read |
| Leaderboard models | Stay inside the AutoGluon predictor. **Never logged as separate models**: this API publishes every logged model. | None |
| The bundle: `mlflow.pyfunc.log_model` | Layout below; signature on the **raw** input columns, **no input example**, pinned `pip_requirements`. Params `config.version` (for example "ConversaML + AutoGluon WeightedEnsemble_L2 on 23 engineered features, run exp_FedJam_…") and `config.model`. Tags `downloadable` and `conversaml.*`. | One specification: description from `config.version`, `inferencePayloadExample` from the signature |
| Metrics, linked with `model_id`, logged right after `log_model` | `test_macro_f1`, `test_accuracy`, `val_macro_f1`, `test_r2`, `test_rmse`, …; also `inference_latency_ms_p95`, `model_size_bytes`, `cvr` | Shown as `metric_*`. The last three only after T4. |

Before logging, the runner loads the saved bundle with `mlflow.pyfunc.load_model` from the local directory and checks that it predicts like the in-process model on a test sample.

**Model directory** (the logged model's artifact directory, which is what clients download):

```
MLmodel                          pyfunc; signature: raw columns → prediction
python_model.pkl                 ConversaMLModel
code/conversaml_runtime/         replay runtime, no LLM dependencies
artifacts/feature_pipeline/      copied from the package
artifacts/predictor/             AutoGluon deployment clone
artifacts/model_card.json
requirements.txt, python_env.yaml, conda.yaml
```

```python
class ConversaMLModel(mlflow.pyfunc.PythonModel):
    def load_context(self, context):
        self.pipeline = FeaturePipeline.load(context.artifacts["feature_pipeline"])
        self.model = TabularPredictor.load(context.artifacts["predictor"])   # per adapter

    def predict(self, context, model_input, params=None):
        return self.model.predict(self.pipeline.transform(model_input))
```

Exact paths are checked against MLflow 3.18 in C2b. T3 reads the card from wherever that check finds it.

### Model card v1 (closes G4)

A JSON file in the model directory, assembled by the runner: the package's `feature_card.json` plus the model half. It is a contract of **this API**, not of ConversaML: any publisher may include one. It holds no data rows.

```json
{
  "schemaVersion": "1",
  "producer": { "name": "ConversaML", "version": "0.2.0", "commit": "…", "llmModels": { "generator": "ollama/qwen3:14b" } },
  "task": { "type": "classification", "target": "label", "primaryMetric": "macro_f1" },
  "trainingData": {
    "dataset": "fedjam", "source": "s3://datasets/fedjam/", "digest": "…",
    "rows": { "train": 40000, "test": 10000 }, "split": "stratified 80/20", "seed": 0,
    "inputColumns": [ { "name": "rssi_mean", "type": "double" } ],
    "features": [ { "name": "rssi_iqr", "origin": "generator", "description": "…", "importance": 0.12 } ]
  },
  "evaluation": {
    "protocol": "AutoGluon validation within train; test scored once",
    "validation": { "macro_f1": 0.91 }, "test": { "macro_f1": 0.90, "accuracy": 0.93 },
    "rawFloor": { "winner": "engineered", "raw": 0.84, "engineered": 0.91 },
    "rawArm": { "test": { "macro_f1": 0.86 } },
    "leakage": { "cvr": 0.0, "checks": ["forbidden_columns", "name_lineage", "value_reconstruction"] },
    "automl": { "engine": "autogluon", "version": "1.x", "presets": "medium_quality", "timeLimitS": 1800, "winner": "WeightedEnsemble_L2", "leaderboard": [] }
  },
  "inference": { "mode": "row", "historyRows": 0, "latencyMs": { "p50": 2.1, "p95": 3.4 }, "sizeBytes": 1840000 }
}
```

T3 maps `trainingData` to `modelTrainingData`, `evaluation` to `modelEvaluationData`, and a few values to flat, filterable `specCharacteristic` entries: `producer`, `task`, `targetColumn`, `primaryMetric`, `featureCount`, `inferenceMode`.

## Decisions (to make before starting)

| #   | Decision | Options | Recommendation | **Decision** | Blocks |
| --- | -------- | ------- | -------------- | ------------ | ------ |
| M1  | Where the ConversaML work starts | Branch from `paper/tmlcn` / merge `paper/tmlcn` into `main` first | Branch from `paper/tmlcn` (the fit/apply contract is only there), after tagging the frozen campaign commit. All new behaviour is off by default and checked by a parity test (C0). | — | C0 |
| M2  | What the endpoint accepts | Raw columns (the bundle runs the feature pipeline) / engineered features (AutoGluon model alone; clients engineer) | **Raw.** Otherwise every client must reimplement LLM-written feature code, and `inferencePayloadExample` would describe columns clients do not have. This decision sizes milestone 1: with engineered features only, the package needs no feature pipeline, and the model is usable only by clients that can run ConversaML. | — | C1a |
| M3  | How feature code is replayed | smolagents `LocalPythonExecutor`, pinned / plain CPython `exec` / translate to scikit-learn transformers | **The same interpreter.** The code was validated under its semantics, which differ from CPython (it implements `return` inside `try` as an exception), and the import allow-list and IO guard keep applying to code nobody reviewed. Cost: smolagents in the serving image, and an AST interpreter is slower than CPython. | — | C1a |
| M4  | AutoML tool (first adapter) | AutoGluon Tabular / FLAML / H2O AutoML / auto-sklearn | **AutoGluon.** Generally among the strongest on tabular benchmarks; handles categoricals natively; has a latency constraint (`infer_limit`); already wired in ConversaML's experiments. Costs: a large install and serving image (neural networks off by default, deployment clone), and results depend on the time budget. It has no MLflow flavor, which does not matter because the bundle is a pyfunc model anyway. FLAML as a light second adapter if image size or build time becomes the problem. H2O needs a JVM in the serving image; auto-sklearn is unmaintained. | — | C2a |
| M5  | Which models become catalog entries | The bundle only / several leaderboard models | **The bundle only**, one per runner invocation. The leaderboard is a run artifact. | — | C3 |
| M6  | Catalog name | Given per run, default `<dataset>-<target>` / per ConversaML experiment id | **Given per run, with that default.** Stable across runs, so a retrain is a new version of the same name. An experiment id would create one catalog name per run. | — | C3 |
| M7  | Downloadable by default | `true` / `false` | **`false`, opt in per run.** The bundle holds values fitted on training data (category lists, quantiles) and unreviewed code. ConversaML's premise is that data-derived content leaves only on purpose. Deployment is unaffected. | — | C3 |
| M8  | Input example | None / synthetic from the examiner's statistics / real rows | **None.** This API builds the example request from the signature alone. Real rows would copy training data into MinIO and the download. | — | C2b |
| M9  | Features that need earlier rows | Refuse to publish / publish marked batch-only / stateful serving | **Publish, marked** `inference_mode=batch` in the card, the description and a tag, with the history length. Stateful serving is a follow-up. | — | C1c |
| M10 | Where training and evaluation metadata go | Model card mapped to TMF fields / MLflow tags / nowhere | **Model card** (above). Tags are flattened into one string here and are size-limited in MLflow. | — | C3, T3 |
| M11 | Where the feature list goes | TMF `featureSpecification` / inside `modelTrainingData` | **Inside `modelTrainingData`.** TMF `featureSpecification` describes service features, not model inputs. Revisit if OpenSlice wants it there. | — | T3 |
| M12 | When the runner may publish | Always / when the checks pass / never without a human | **When the checks pass:** package publishable, parity in the runner's environment, no implausibility flag, `min_score` met; and only with `--publish` (otherwise it asks). | — | C3 |
| M13 | How the runner authenticates to this API | Demo user with the password grant / service-account client in the realm | **Service-account client** (T6) for anything beyond a laptop; the demo user is fine for C4 during development. | — | C4 |
| M14 | Where the runner lives | ConversaML repository, own environment / separate repository / launched by this API | **ConversaML repository, own virtual environment** (as `.venv-autofe`): it shares the runtime, the package schema and the tests, and AutoGluon's pins cannot touch the frozen pipeline. Not this API: it catalogues and deploys models; it does not train them. | — | C2a |

## Pull requests

Milestones 1 and 2 can overlap: the runner (C2a) can be built against packages without a feature pipeline, then bundled once C1c lands. T1, T2, T4 and T6 do not depend on ConversaML and can start any time.

```mermaid
flowchart LR
    C0 --> C1a --> C1b --> C1c --> C2b
    C0 --> C2a --> C2b --> C3 --> C4
    C3 -. "card schema" .-> T3
    T1 --> C4
    T2 --> C4
    T5 --> C4
    T6 -.-> C4
    T4
```

### Milestone 0: groundwork

#### C0: flags, runner environment, parity guard

- [ ] Runner environment `.venv-automl`, with its own requirements (autogluon.tabular without neural networks, mlflow, `conversaml-runtime`). ConversaML's base dependencies unchanged.
- [ ] Runner settings: MLflow tracking URI, `MLFLOW_S3_ENDPOINT_URL`, `AWS_ACCESS_KEY_ID`/`AWS_SECRET_ACCESS_KEY` (the MLflow server and MinIO this API uses), this API's URL; flags `--catalog-name`, `--downloadable`, `--publish`.
- [ ] State field `export_package` (default `false`), declared on `FEPipelineState`.
- [ ] Test: a run with default settings produces the same graph path and the same artefacts as before (harness parity, like `tests/test_harness_parity.py`).

### Milestone 1: the package can be replayed on new data

#### C1a: record `fit_apply` steps, replay-checked at registration

- [ ] Executor wrapper that records every executed code block; `ast`-based extraction of imports, definitions and literal constants.
- [ ] `TransformStep` (kind, stage, source, params, allow-list, input and output columns, `new_columns_only`), stored in `preparation_log` and `feature_log` under `steps`.
- [ ] Registration-time replay in a fresh executor on 1,024-row prefixes, with round-tripped `params`; failures as `TransformRejected` messages for the agent.
- [ ] Tests: every knowledge-base recipe registers and replays (extend `tests/test_kb_recipes_fit_apply.py`); a helper defined in an earlier step is captured; a sandbox function inside `params` is rejected with a usable message; a forbidden call inside a replayed `apply` is still blocked; the IO guard applies during replay.

#### C1b: every other column change becomes a step

- [ ] `builtin` steps in `conversaml-runtime` for the generator's post-processing (`_apply_fallback_features`, unlogged-feature detection, array-column drop, `_sanitise_dataframe`). Audit whether `_try_propagate_feature` is still reachable under the contract. If it is, a column that only propagation can produce is not replayable: exclude it from selection, or mark the run not publishable.
- [ ] `select` step from the final list after `_screen_selected_features`; `raw_floor` swap recorded.
- [ ] Raw floor moved out of `synthesiser_node` into its own node, same behaviour.
- [ ] Test: for each stage, replaying its steps on its input equals its output, including a run where raw wins.

#### C1c: `conversaml-runtime` and the `package` node

- [ ] `conversaml-runtime` as its own distribution: `FeaturePipeline.save(dir)` / `load(dir)` / `transform(raw_df)`. Test that it installs and imports in a clean environment without ConversaML's other dependencies.
- [ ] `package` node: writes the package to MinIO; package-time parity; row-independence check and `inference_mode` / `historyRows`; replay latency measured; `publishable` with a reason.
- [ ] `ModelIntent` fields `automl_metric`, `max_inference_latency_ms`, `max_model_size_mb`, `min_score`, with aliases in `from_json`; JSON Schema `docs/schemas/automl-package-v1.json`.
- [ ] Explicit executor limits for serving (operation cap, maximum rows per request), with a clear error when exceeded.
- [ ] Tests on synthetic frames with numeric, categorical, string and array-valued columns; a lag feature yields `batch`; the manifest validates against the schema.

### Milestone 2: AutoML on the package

#### C2a: runner and AutoGluon adapter

- [ ] `fe-automl <experiment_id | path>` in `.venv-automl`: reads the package from MinIO or a directory, validates the manifest, maps it to AutoGluon settings (table above), fits on train, scores test once, writes `automl_report.json` next to the package.
- [ ] Adapter interface; AutoGluon adapter; deployment clone; implausibility guard; `--compare-raw`.
- [ ] Tests (fitting tests marked `slow`): manifest validation; the mapping (`linear` gives only LR, `interpretability: high` no ensemble, latency budget minus replay latency); the test split is not read before scoring (spy); unsupported tasks are refused with a reason.

#### C2b: the bundle, checked in the runner's environment

- [ ] pyfunc bundle: feature pipeline plus predictor; `code_paths` with `conversaml-runtime`; raw-column signature; no input example; `pip_requirements` pinned to the exact versions in the runner's environment.
- [ ] Parity in this environment: replay on raw test equals the package's `test.parquet` features. End-to-end latency (p50/p95, 1 and 1,000 rows) and size measured and checked against the manifest's limits.
- [ ] Local `mlflow.pyfunc.load_model` predicts like the in-process model; confirm the MLflow 3.18 paths of `artifacts/` and `code/`.

### Milestone 3: published to the catalog

#### C3: MLflow logging, model card, publish gate

- [ ] One run per invocation in experiment `catalog_name`, as in the table above; the bundle with `config.version`, `config.model`, tags, and metrics with `model_id` immediately after `log_model`, before any slow step.
- [ ] Model card assembled from `feature_card.json` and the model half; JSON Schema committed in **this** repository (`docs/schemas/model-card-v1.json`) so T3 and C3 test against the same file.
- [ ] Gate per M12; outcome written back to the package (`publish_result.json`: experiment, run id, model id, or the reason it was not published), so ConversaML's UI can show it.
- [ ] Tests against a local file or SQLite tracking store (no server): exactly one logged model per invocation; card valid against the schema; each failed check blocks publication with its reason.

#### T1: publish only complete logged models — done, uncommitted

- [x] Skip logged models whose status is not READY, and check again on the next search. Checked against MLflow 3.18 in a container: the REST API reports `LOGGED_MODEL_PENDING` (from `initialize_logged_model` until `log_model` finalizes the model), `LOGGED_MODEL_READY` and `LOGGED_MODEL_UPLOAD_FAILED`; searches return pending models. Generic, not MLflow-specific: `DiscoveredModel` has `status` (`READY`/`PENDING`/`FAILED`) and `readyAtMs`, and its short constructor means ready since creation, so other sources and tests are unchanged. The sync skips non-ready models without the 10-minute back-off (the status comes with every search), before any database or storage access, and logs each change of status once (info for pending, warning for failed). Unknown or missing statuses count as ready, as before. Registry versions are not affected: the protobuf `ModelVersion` reads an unset status as `PENDING_REGISTRATION`, so reading it would hold every registry version back.
- [x] `aimodel.catalog.sync.settle-ms` (default 60000), measured from `readyAtMs`. Linking a metric does **not** change `last_updated_timestamp_ms` (checked with 3.18); MLflow sets it when the model is finalized, so the MLflow source uses it (falling back to the creation time) and the wait counts from the end of `log_model`, also after a slow upload. Negative values count as `0`; above the 5-minute incremental overlap, the API warns at startup.
- [x] Tests: 11 new (453 in total, `mvn clean test` green). `CatalogSyncServiceTest`: pending skipped without storage or database access, then published after settling with no back-off; failed never published, and published if it later turns ready; settle counted from ready, not creation; a source without status settles from creation; no ready time and `settle-ms=0` publish at once. `MlflowCatalogSourceTest`: the status mapping (including none and `UNSPECIFIED`), ready time from the last update else the creation, the same on incremental searches, registry versions ready without a ready time. `MlflowCatalogSyncIntegrationTest` runs with `settle-ms=0`.
- [x] Docs: publishing guide (timings, a note on logging metrics right after `log_model`, two troubleshooting rows), user guide (settings table, troubleshooting), integration guide 8.1 (`status`, `readyAtMs`), `application.yml` comment, `CHANGELOG.md`.

#### T2: filter specifications by name and version — done (2026-12-03)

- [x] `GET /aiModelSpecification?name=…&version=…&lifecycleStatus=…`, exact match, combinable with `fields`, `offset`, `limit` (TMF 630 attribute filtering).
- [x] MCP tool `findAiModelSpecifications(name, version)`.
- [x] Tests (controller and MCP); Postman request; user guide and integration guide.

#### T3: model card to TMF fields — done (2026-12-03)

The card format is the runner's (`model-card/1`, snake_case, `docs/schemas/model-card-v1.json`, copied from tmf915-autofe-integration `schemas/`), not the draft in the card section above; the mapping is in the publishing guide. Postman request for the filter not added.


- [x] Generic card parsing in `catalog/` (schema version check, 256 KB cap); where to find the file is per platform (MLflow: the locations C2b confirmed, for pyfunc and for flavors with `extra_files`), read through `ArtifactStore`.
- [x] Mapping as in the card section; an invalid or oversized card is logged and ignored, and the specification is still published.
- [x] Tests against `docs/schemas/model-card-v1.json` fixtures: valid, invalid, oversized, absent.
- [x] Docs: publishing guide section "Describe training and evaluation (model card)"; integration guide on the filled fields; `DATABASE_SCHEMA.md` if anything changes.

#### T4: configurable metric filter

- [ ] `aimodel.catalog.metrics.include`: list of substrings or patterns, defaulting to today's list, `*` for all (with a cap on the count).
- [ ] Tests; publishing guide table updated.

### Milestone 4: deployed from the catalog, end to end

#### T5: serving bundled models

- [ ] Integration test (profile `integration`): `build-docker --enable-mlserver` on a bundle with `code_paths`, AutoGluon and smolagents; the image builds and `/invocations` answers raw rows.
- [ ] `MLflowSignatureParser`: correct placeholders for string, boolean and array-valued columns (array → list of numbers), instead of `"sample_string"`.
- [ ] Record image build time and size in the user guide. AutoGluon images are the main unknown: if they are too large or slow, restrict the model types further or add the FLAML adapter (M4). Fix what fails (`env-manager` choice, missing system packages such as `libgomp`).

#### T6 (optional): service-account client for publishers

- [ ] Confidential client with a service account holding `ROLE_USER` in `docker/keycloak/openacross-realm.json`; client-credentials example in the integration guide.

#### C4: catalog round trip from the runner

- [ ] Small client for this API (token, base URL): wait for the specification by `version == model_id` (T2), add its `id` and `href` to `publish_result.json`, show the link in ConversaML's UI.
- [ ] Optional `--deploy`: `POST /aiModel` in state `reserved`, wait for `active`, send a few test rows held in memory to `/invocations`, compare with local predictions, stop the model afterwards unless asked to keep it.
- [ ] Failure messages that name the likely cause (wrong MLflow server, bucket outside `allowed-locations`, image build failed with the note's reference).

## Verification of the whole feature

A script in this repository, `scripts/verify_automl_publish.py`, modelled on `scripts/verify_model_artifacts.py` and run against a throwaway Compose stack:

1. Run ConversaML headless on a small public dataset (`adult` for classification, `california_housing` for regression) with a local model and package export enabled; then `fe-automl --publish` on the result.
2. The specification appears with name `catalog_name`, the `metric_*` values from the AutoML report, and filled `modelTrainingData` and `modelEvaluationData`.
3. Deploy it; raw test rows sent to `/invocations` give the same predictions as the bundle loaded locally.
4. With `--downloadable`: the zip from `GET /aiModelSpecification/{id}/artifacts` loads with `mlflow.pyfunc.load_model` and gives the same predictions. Without it: `404` with the publisher's reason.
5. A second runner invocation with the same `catalog_name` (other settings, same package) appears as a new version; the first is unaffected.
6. The same ConversaML run with default settings reproduces the campaign artefacts (C0 parity).

## Risks

| Risk | Mitigation |
|---|---|
| LLM-written code runs in a serving container | Replay in the same sandbox with the allow-list and IO guard (M3); code hashes in `pipeline.json`; downloads off by default (M7). Model endpoints are already unauthenticated and should stay on trusted networks ([integration guide](INTEGRATION_GUIDE.md#43-wait-for-the-result)). |
| AutoGluon serving images are large and slow to build | Neural networks off by default, deployment clone, measured in T5; FLAML adapter as the fallback (M4). The build runs on a scheduler thread, and a failure sets the model back to `designed` with a reason, so it does not block the API. |
| Fitted `params` do not load in another environment | Stored as arrays and plain Python where possible, versions recorded, parity repeated in the runner's environment and checked again end to end (C4). |
| Replay through an AST interpreter is slow | Replay latency measured in the package and subtracted from AutoGluon's `infer_limit`; end-to-end latency checked before publishing, not after. |
| Training and serving environments drift | Exact version pins, Python version in `python_env.yaml`, parity checks in C2b and C4. |
| Work on ConversaML disturbs the paper | Flags off by default, the runner and its dependencies in a separate environment, C0 parity test, branch from a tagged frozen commit (M1). |
| Catalog fills with versions | One bundle per invocation (M5), stable `catalog_name` (M6); retiring old versions is a follow-up. |
| Train-derived values leave with the model | `params` and the predictor contain fitted statistics and category values of allowed columns (forbidden columns are already excluded from features). Downloads off by default; the card lists no rows; no input example (M8). |

## Follow-ups (not planned)

- **Second adapter** (FLAML, or another tool), and a comparison of tools on the same packages.
- **UI action** in ConversaML to launch the runner on a finished run and follow its progress.
- **Closed loop:** implement TMF 915 Monitor and AI contract (today `501`) to track live accuracy and drift, and trigger a ConversaML run and a runner invocation when a contract is violated.
- **Publisher-set lifecycle:** read a `lifecycleStatus` tag, so challengers can be published as `In test` and promoted by `PATCH`; retire the previous version on promotion.
- **Stateful serving** for `inference_mode=batch` models.
- **More tasks:** time series, anomaly detection.
- **Probabilities:** a pyfunc `predict` parameter to return class probabilities.
- **ConversaML's intent agent looks up the catalog** through the MCP server before training, to see whether a model for this dataset and target already exists.

## Working rules

- One PR at a time. Tick its items here when done, with a short outcome, as the other plans do. The owner commits.
- **This repository:** failing test first where an item says how to verify it; `mvn clean test` green and the test count only goes up; docs updated in the same PR; client-visible changes in `CHANGELOG.md` under "Unreleased".
- **ConversaML:** `pytest` green (slow tests deselected by default, run with `-m slow` when the machine is idle; tests that fit AutoGluon are `slow`); `ruff` clean, F841 included; the runner's dependencies only in `.venv-automl`; C0 parity test green in every PR.
- The package schema and the model card schema change only together with a version bump and tests on both sides.
