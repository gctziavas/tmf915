# AI models as an OpenSlice service: design

**Status:** draft for review, 2026-11-27. **Targets:** OpenSlice 2026Q2 (the current release) and the 2026Q4 line on OpenSlice's `develop` branch.

This document designs how a customer orders an AI model through [OpenSlice](https://osl.etsi.org/) and gets a running inference endpoint, with this API doing the deployment. It covers the OpenSlice catalog entries, the messages between OpenSlice and this API, the states each side reports, and the code this API needs. The pull requests will follow in a separate plan.

## 1. Summary

- This API becomes an OpenSlice **generic controller**: the component OpenSlice's orchestrator (OSOM) hands a resource to when a service needs one. The TMF 915 REST API, the MLflow catalog sync and the Docker deployment stay as they are.
- OpenSlice gets **one resource specification**, `AiModelDeployment`. A service designer wraps it once in a resource-facing service (RFS) and a customer-facing service (CFS), "AI model as a service". The customer picks the model with order characteristics (`modelName`, `modelVersion`).
- On an order, OSOM sends a `CREATE` message. This API creates an `aiModel` in state `reserved` and reports progress to OpenSlice's resource inventory. When the container serves, the resource reports *available*, the service becomes `ACTIVE`, the order `COMPLETED`, and the endpoint appears on the customer's service.
- Terminating the service in OpenSlice sends `DELETE`, which undeploys the model. Changing the model of a running service sends `UPDATE`, which deploys the new model next to the old one and switches over once it serves.
- Optionally, a **catalog publisher** keeps one CFS per catalogued model name in OpenSlice's catalog, so a model logged to MLflow appears in the OpenSlice marketplace without anyone designing it (6.4, decision O1). It comes after the controller works end to end.
- The new code lives in `integrations/osl` and is off by default (`osl.controller.enabled=false`, `osl.publisher.enabled=false`). Existing code changes in four places: open-ended deployments, an undeploy that can be requested asynchronously, a "newest version" lookup, and a guard against REST changes to models OpenSlice owns.

## 2. Background

### 2.1 This API today

- **Catalog:** [`CatalogSyncService`](../src/main/java/org/etsi/osl/controllers/tmf915/catalog/CatalogSyncService.java) turns MLflow models into `aiModelSpecification` entries once a minute. A logged model (MLflow 3) is catalogued with its experiment name as `name` and its MLflow model id (`m-846ff…`) as `version`; a registry model with the registered name and the version number.
- **Deploy:** `POST /aiModel` with `state: reserved` makes [`DeploymentScheduler`](../src/main/java/org/etsi/osl/controllers/tmf915/deployment/DeploymentScheduler.java) build the image (if needed) and start a container on a background thread. On success the model becomes `active` with the characteristics `endpoint`, `inferencePayloadExample`, `deployedAt` and others. On failure it becomes `designed`, with a note giving a short reason and a reference id ([deployment flow](AI_MODEL_DEPLOYMENT_FLOW.md#4-lifecycle-finalization--reversion-strategy)).
- **End:** at `endDate` (default: start + 1 day) the container is removed and the model becomes `terminated`. `PATCH` with `state: inactive` does the same at once.
- **Events:** every recorded change publishes an `AiModelDomainEvent`, which [`WebhookDispatcher`](../src/main/java/org/etsi/osl/controllers/tmf915/integrations/hub/WebhookDispatcher.java) turns into TMF Hub notifications.
- **Recovery:** on startup, `reserved` models are re-scheduled and teardowns of `active` models re-armed.
- **Not watched:** a container that dies after the model became `active` goes unnoticed.

### 2.2 How OpenSlice fulfils a service

```mermaid
flowchart LR
    O["Service order<br/>TMF 641"] --> CFS["CFS<br/>customer-facing service"]
    CFS -->|"bundles"| RFS["RFS<br/>resource-facing service"]
    RFS -->|"resourceSpecificationRef"| RS["Resource specification<br/>category + version"]
    RFS -.->|"supporting resource"| R["Resource<br/>TMF 639 inventory"]
    R -->|"CREATE / UPDATE / DELETE<br/>on category/version"| C["Controller"]
    C -->|"CATALOG.UPD.RESOURCE<br/>state + characteristics"| R
    R -.->|"state derived,<br/>characteristics copied"| RFS
```

- A **CFS** is what the customer orders; usually a bundle of other services. An **RFS** is a service realised by a resource; it references a **resource specification**.
- A resource specification is registered by the controller that realises it. Its `(category, version)` is the controller's address: OSOM sends requests to the queue `CREATE/<category>/<version>`, with no registry of controllers in between.
- On an order, OSOM creates the services in state `RESERVED` and a resource for each RFS. For a resource specification that is not an NFV descriptor, a Kubernetes custom resource (`_CR_SPEC`), a METRICO query or a Chronos reservation, it sends `CREATE` to the controller and waits 20 s for a reply.
- OpenSlice's TMF API derives the RFS's state from its resources every time a resource changes, and copies the resource's characteristics onto the RFS once the RFS is `ACTIVE`.
- OSOM checks every 30 s, without a time limit, whether the RFS is `ACTIVE` or `TERMINATED`. Every 20 s it evaluates the orders in progress: all services `ACTIVE` completes an order item; any `INACTIVE` fails it.
- Day 2: a changed characteristic of a running RFS reaches the controller as `UPDATE`; termination as `DELETE`.

### 2.3 What this design was checked against

| Source | Version read |
|---|---|
| OpenSlice documentation, [osl.etsi.org/documentation/latest](https://osl.etsi.org/documentation/latest/) | 2026Q2 |
| `org.etsi.osl.osom`, `org.etsi.osl.tmf.api`, `org.etsi.osl.model.tmf` | tag `2026Q2` (`d9b003b`, `f557a33`, `4ea2df0`) and `develop` (`903cd3d`, `7b2f4dc`, `fb49d0f`) |
| Reference controller [`org.etsi.osl.examples.gcontroller`](https://labs.etsi.org/rep/osl/code/addons/org.etsi.osl.examples.gcontroller) and its guide `docs/creating-an-openslice-controller.md` | `develop`, `5f4e545` (2026-10-25) |

Where the guide and the code disagree, this design follows the code (section 11).

## 3. Goals and non-goals

**Goals**

- A customer orders a catalogued model in OpenSlice, sees the order complete, and finds the endpoint on their service.
- Terminating the service in OpenSlice, or its end date passing, removes the container.
- The model of a running service can be changed without a gap in serving.
- OpenSlice and this API agree on the state after restarts or lost messages on either side.
- This API keeps working on its own when the integration is off or OpenSlice is unreachable.
- Optionally, models reach OpenSlice's catalog without anyone designing a service for each (6.4).

**Non-goals**

- No change to how models reach the catalog (MLflow sync) or how they are served (Docker).
- No OpenSlice planning (simulation) support in the first version (decision O9).
- No authentication on the inference endpoint, an existing limitation (decision O8).
- No entry per model *version* in the OpenSlice catalog; published entries are per model name (decision O10).
- No replicas, scaling or GPU selection.

## 4. Options considered

| Option | How | Verdict |
|---|---|---|
| **A. This API as a generic controller** | Register a resource specification, take `CREATE`/`UPDATE`/`DELETE` from the bus, report to the inventory | **Chosen.** It is the extension point OpenSlice provides for "any other resource". It keeps the MLflow catalog and Docker deployment, and leaves ordering, inventory and termination to OpenSlice. |
| B. LCM rules call the REST API | A `PRE_PROVISION` or `AFTER_ACTIVATION` rule sends `POST /aiModel` | A rule runs once and cannot follow a build that takes minutes, so the service would not wait for the endpoint. Teardown needs a second rule, and a Keycloak token would live inside the rule. |
| C. CRIDGE with a Kubernetes custom resource | For example a KServe `InferenceService` through `_CR_SPEC` | No code here, but it bypasses this API and its MLflow catalog, and it needs Kubernetes; models are served on Docker today. |

## 5. Architecture

### 5.1 Components

```mermaid
flowchart LR
    Customer(["Customer"])
    subgraph OSL["OpenSlice"]
        Portal["Portal<br/>TMF 641"] --> OSOM["OSOM<br/>orchestrator"]
        OSOM <--> TMFAPI["TMF API<br/>catalog + inventory"]
    end
    BUS[("Artemis broker<br/>:61616")]
    subgraph T915["This API"]
        CTRL["integrations/osl<br/>controller"]
        LC["AiModelLifecycleService"]
        SCH["DeploymentScheduler"]
        SYNC["CatalogSyncService"]
        DB[("MySQL<br/>aiModel, osl_resource_link")]
    end
    MLF[("MLflow + MinIO")]
    DOCK["Docker host<br/>model containers"]

    Customer --> Portal
    OSOM -->|"CREATE / UPDATE / DELETE"| BUS
    BUS --> CTRL
    CTRL -->|"CATALOG.UPDADD.RESOURCESPEC<br/>CATALOG.UPD.RESOURCE"| BUS
    BUS --> TMFAPI
    CTRL --> LC --> SCH --> DOCK
    SCH -.->|"AiModelDomainEvent"| CTRL
    SYNC --> MLF
    LC --- DB
    CTRL --- DB
    Customer -.->|"POST /invocations"| DOCK
```

### 5.2 Who owns what

| Concern | Owner |
|---|---|
| Ordering, order state, service inventory, service end dates | OpenSlice |
| Which models exist | This API, from MLflow. OpenSlice sees one generic resource specification. |
| Building and running containers | This API |
| The state of a deployment | This API. OpenSlice mirrors it through the resource this API reports. |
| Which OpenSlice resource is which `aiModel` | This API, table `osl_resource_link` (8.2) |

## 6. Design time

### 6.1 The resource specification

The controller registers it at every start, as an upsert on `CATALOG.UPDADD.RESOURCESPEC` keyed by name, category and version:

| Field | Value |
|---|---|
| `name` | `AiModelDeployment` |
| `category` | `osl.controller.category`, for example `aimodel.tmf915.6g-xcel.eu` (decision O5) |
| `version` | `1.0.0`: the version of this contract, not of this API |
| `@type` | `LogicalResourceSpecification` |
| `lifecycleStatus` | `Active` |

Characteristics:

| Name | Direction | Type | Default | Meaning |
|---|---|---|---|---|
| `Kind` | fixed | TEXT | the category | Lets OpenSlice copy the outputs onto the RFS without a prefix (6.3) |
| `modelName` | input | TEXT | empty | `aiModelSpecification` name: the MLflow experiment (logged models) or registered model name |
| `modelVersion` | input | TEXT | empty | `aiModelSpecification` version. Empty: the most recently catalogued version of `modelName`. |
| `aiModelSpecificationId` | input | TEXT | empty | An exact specification id. When set, `modelName` and `modelVersion` are ignored. For tools that already browsed this API's catalog. |
| `status.aiModelId` | output | TEXT | | The `aiModel` behind this resource; `GET /aiModel/{id}` shows the rest |
| `status.aiModelSpecificationId` | output | TEXT | | The specification actually deployed |
| `status.modelVersion` | output | TEXT | | The version actually deployed, which resolves an empty `modelVersion` |
| `status.endpoint` | output | TEXT | | The inference URL (`…/invocations`) |
| `status.inferencePayloadExample` | output | LONGTEXT | | An example request body |
| `status.deployedAt` | output | TEXT | | When the container started |
| `status.infoMessage` | output | TEXT | | What the controller last did, or why it failed |

Inputs are `configurable: true`; outputs are `configurable: false` with no default, as OpenSlice's guide asks, so that the portal knows to show them.

Two rules keep the two sides from fighting:

- **Outputs start with `status.`**, as in OpenSlice's own controllers, and the controller never writes an input. A resolved value goes into its `status.` twin (`modelVersion` → `status.modelVersion`). The inputs on the resource then always equal the RFS's, so OpenSlice never sees a difference to send back as `UPDATE`.
- **Server-owned details stay inside.** `containerId`, `imageName`, `hostPort` and `dockerHost` are not exposed, and none of them can be set from OpenSlice.

### 6.2 Service specifications in OpenSlice

Without the catalog publisher, an OpenSlice service designer creates these once, by hand, and a short designer guide ships with the code. With the publisher on, it creates them itself (6.4) and nothing here is done by hand.

```mermaid
flowchart TB
    subgraph OSLCAT["OpenSlice service catalog"]
        CATEG["Category: AI services"] --> CFS["CFS: AI model as a service<br/>bundle<br/>modelName, modelVersion, aiModelSpecificationId<br/>LCM rules: AFTER_ACTIVATION, SUPERVISION"]
    end
    CFS -->|"serviceSpecRelationship"| RFS["RFS: AiModelDeploymentRFS<br/>same three inputs"]
    RFS -->|"resourceSpecificationRef"| RS["Resource specification<br/>AiModelDeployment<br/>registered by this API"]
    subgraph TCAT["This API's catalog"]
        S1["aiModelSpecification<br/>jamming-classifier, m-846f…"]
        S2["aiModelSpecification<br/>jamming-classifier, m-91ab…"]
    end
    RS -.->|"modelName + modelVersion<br/>resolved at CREATE"| S2
```

- **RFS `AiModelDeploymentRFS`:** resource-facing, with `resourceSpecificationRef` to `AiModelDeployment` and the characteristics `modelName`, `modelVersion`, `aiModelSpecificationId`. The names must match the resource specification's: names are how OpenSlice moves values. The RFS has either no `Kind` or `Kind` equal to the category. OpenSlice's helper for this, `POST /serviceSpecification/specFromResourceSpec/{id}`, copies the characteristics, but in 2026Q2 it builds the `resourceSpecificationRef` without attaching it to the new RFS. Without the reference OSOM does not route orders to the controller, so the designer checks it and adds it if missing.
- **CFS `AI model as a service`:** a bundle related to the RFS, with the same three inputs as configurable characteristics, in a category of a catalog the customers see. A product offering on top is optional.
- **LCM rules on the CFS:** `AFTER_ACTIVATION` copies `status.endpoint`, `status.inferencePayloadExample`, `status.modelVersion` and `status.infoMessage` from the RFS to the CFS. `SUPERVISION` does the same (to pick up a new endpoint after a model change) and copies the three inputs from the CFS down to the RFS when the customer changes them. This is the pattern of OpenSlice's "Calculator as a Service" example.

### 6.3 How values travel

```mermaid
flowchart LR
    OI["Order item<br/>modelName = jamming-classifier"] -->|"same name"| RFSV["RFS"]
    RFSV -->|"same name as the<br/>resource specification"| RES["Resource"]
    RES -->|"CREATE body"| CT["Controller"]
    CT --> AIM["aiModel<br/>reserved, then active"]
    AIM -->|"status.* in each report"| RES
    RES -->|"copied while ACTIVE"| RFSV
    RFSV -->|"LCM rule"| CFSV["CFS<br/>status.endpoint"]
```

- **Order to RFS:** OSOM copies an order characteristic onto a child service when the names match, first as `<child spec name>::<name>`, then as `<name>` (`CreateReservedService`).
- **RFS to resource:** OSOM copies the RFS characteristics whose names match the resource specification's, fills the rest from the specification's defaults, and copies the RFS start and end dates into `startOperatingDate` and `endOperatingDate` (`GCOrchestrationService`).
- **Resource to RFS:** the TMF API merges each report into the resource by characteristic name and ignores fields left unset. When the RFS becomes `ACTIVE` it copies all resource characteristics onto the RFS, and later only the changed ones. Names stay as they are when the RFS has no `Kind` or the same `Kind`; otherwise they get the prefix `<Kind>.<resource name>.` (`ServiceRepoService.copyCharacteristicsFromResource`).
- **RFS to CFS:** only through the LCM rule. OpenSlice does not copy a child's characteristics up by itself.

### 6.4 Publishing models to the OpenSlice catalog (optional)

With `osl.publisher.enabled=true`, this API keeps OpenSlice's service catalog in step with its own: every model name with a publishable version gets a CFS in a chosen category. A model logged to MLflow then appears in the OpenSlice marketplace a few minutes after it is catalogued here, without anyone designing it. The publisher is off by default and comes after the controller works end to end (P7, P8). It needs the controller, because the shared RFS references the controller's resource specification.

#### 6.4.1 What gets published

```mermaid
flowchart TB
    subgraph TCAT["This API's catalog"]
        A1["jamming-classifier<br/>m-846f…"]
        A2["jamming-classifier<br/>m-91ab…"]
        B1["traffic-forecaster<br/>3"]
        X1["anomaly-detector<br/>m-77c0…, In test"]
    end
    subgraph OSLCAT["OpenSlice catalog: category AI models"]
        C1["CFS jamming-classifier<br/>modelVersion: m-91ab… (default), m-846f…"]
        C2["CFS traffic-forecaster<br/>modelVersion: 3"]
        CG["CFS Any catalogued model<br/>name and version typed by the customer"]
    end
    RFS["RFS AiModelDeploymentRFS<br/>shared"]
    RS["Resource spec AiModelDeployment"]
    RULES["LCM rules, shared<br/>AFTER_ACTIVATION, SUPERVISION"]

    A1 --> C1
    A2 --> C1
    B1 --> C2
    C1 -->|"bundle"| RFS
    C2 -->|"bundle"| RFS
    CG -->|"bundle"| RFS
    RFS --> RS
    RULES -.->|"serviceSpecs"| C1
    RULES -.->|"serviceSpecs"| C2
    RULES -.->|"serviceSpecs"| CG
```

`anomaly-detector` is not published: its only version is `In test` (decision O11).

| Entry | How many | Content |
|---|---|---|
| RFS `AiModelDeploymentRFS` | one | As in 6.2. The publisher sets the `resourceSpecificationRef` itself, so the portal helper's missing reference does not matter. |
| LCM rules | two (`AFTER_ACTIVATION`, `SUPERVISION`) | Designed once in OpenSlice's Blockly editor, exported as JSON and kept in this repository (P6). The publisher creates them and keeps their `serviceSpecs` list equal to the published CFSs. |
| CFS "Any catalogued model" | one | The generic CFS of 6.2 |
| CFS per model name | one per name with a publishable version | Below |

A CFS for one model name:

| Field or characteristic | Value |
|---|---|
| `name` | The model name, for example `jamming-classifier` |
| `description` | The newest version's description, then "Published by the TMF 915 API from its catalog; changes made here are overwritten." |
| `version` | The newest version |
| `isBundle`, `serviceSpecRelationship` | `true`, the shared RFS |
| `lifecycleStatus` | `Active`; `Obsolete` once the name has no publishable version left |
| `AiModelDeploymentRFS::modelName` | Fixed (not configurable): the model name |
| `AiModelDeploymentRFS::modelVersion` | Configurable, `ENUM`: the publishable versions, newest first, the newest as default |
| `info.metrics`, `info.inputs` | Not configurable: the newest version's metrics and input columns, so customers can compare models in the portal |
| `status.endpoint`, `status.inferencePayloadExample`, `status.modelVersion`, `status.infoMessage` | Not configurable, no default: filled by the rules (7.3) |

The `AiModelDeploymentRFS::` names make OSOM copy the values into the RFS's `modelName` and `modelVersion` when it creates the RFS (6.3), so choosing the model needs no rule. The published generic CFS uses the same prefixed names, so one pair of rules serves every published CFS.

#### 6.4.2 How it publishes

```mermaid
sequenceDiagram
    autonumber
    participant S as Catalog sync
    participant P as Publisher
    participant DB as osl_catalog_entry
    participant K as OpenSlice Keycloak
    participant API as OpenSlice TMF API (REST)

    S->>S: a new aiModelSpecification is catalogued
    Note over P: at startup, then every 5 minutes
    P->>DB: what was published, with content hashes
    P->>P: group publishable specifications by name,<br/>build the wanted CFS for each
    P->>K: client-credentials token
    alt name not published yet
        P->>API: POST serviceSpecification (the CFS)
        API-->>P: specification id, service candidate id
        P->>API: PATCH serviceCandidate: category
        P->>API: PATCH lcmRuleSpecification: serviceSpecs + the new CFS
    else content hash changed
        P->>API: PATCH serviceSpecification
    else no publishable version left
        P->>API: PATCH serviceSpecification: lifecycleStatus Obsolete
    end
    P->>DB: ids, hash, time, error if any
```

- **Reconcile, not events.** Comparing the two catalogs on a timer also repairs what a missed event, a restart or an OpenSlice outage left behind. A new model appears in OpenSlice within the catalog sync interval plus the publisher interval (about six minutes with the defaults).
- **Writes only on change.** The publisher hashes the content it wants for each entry and writes only when the hash differs from the last one it published, so OpenSlice is not flooded with change notifications.
- **This API owns the entries.** Edits made in OpenSlice last until the entry next changes here, then are overwritten. An entry deleted in OpenSlice (`404` on update) is created again.
- **Never deleted.** A model name with no publishable version left becomes `Obsolete`, because running services and past orders reference its CFS.
- **REST, not the bus (decision O12).** Categories (through the specification's service candidate) and LCM rules can only be written over REST, and specification writes there need `ROLE_ADMIN`. So the publisher uses REST for everything, with one credential. The bus queue `CATALOG.UPDADD.SERVICESPEC` is not usable anyway: in 2026Q2 and on `develop` its route passes three arguments to a two-argument method, and its add path generates a new id, so it is not an idempotent upsert.
- **Not through an organisation party.** OpenSlice files a new specification into the category named after an `ORGANIZATION` related party, but OSOM treats a specification with such a party as a partner's service and forwards its orders. The publisher sets the category through the candidate instead.
- **Which specifications are publishable:** `lifecycleStatus` in `osl.publisher.lifecycle-statuses` (default `Active`, decision O11), so models published as `In test` stay out of the marketplace.

#### 6.4.3 State

`osl_catalog_entry`, primary key (`kind`, `entry_key`):

| Column | Type | Meaning |
|---|---|---|
| `kind` | varchar(32) | `RFS`, `RULE_AFTER_ACTIVATION`, `RULE_SUPERVISION`, `CFS_GENERIC` or `CFS_MODEL` |
| `entry_key` | varchar(255) | The model name for `CFS_MODEL`; the kind otherwise |
| `osl_id` | varchar(64) | The specification or rule id in OpenSlice |
| `candidate_id` | varchar(64), nullable | The specification's service candidate, which carries the category |
| `content_hash` | char(64) | SHA-256 of the content last published |
| `published_at` | timestamp | |
| `last_error` | varchar(1000), nullable | Why the last attempt failed; retried at the next run |

#### 6.4.4 Classes

In `integrations/osl/publisher`, conditional on `osl.publisher.enabled=true`:

| Class | Does |
|---|---|
| `OslPublisherProperties` | The `osl.publisher.*` settings (8.7) |
| `OpenSliceCatalogClient` | REST client for OpenSlice's TMF API, with a client-credentials token from OpenSlice's Keycloak (Spring Security's OAuth2 client) |
| `CatalogEntryBuilder` | A pure function from the specifications of one name to the wanted CFS, and the shared entries; tested from the tables in 6.4.1 |
| `CatalogPublisher` | The reconcile job (6.4.2) |
| `OslCatalogEntry` | The entity and its repository (6.4.3) |

## 7. Run time

### 7.1 From order to endpoint

```mermaid
sequenceDiagram
    autonumber
    actor U as Customer
    participant OSOM
    participant TMF as OpenSlice TMF API
    participant C as Controller (this API)
    participant L as Lifecycle and scheduler
    participant D as Docker

    U->>OSOM: order the CFS (modelName, modelVersion)
    OSOM->>TMF: CFS and RFS, state RESERVED
    OSOM->>TMF: create the resource for the RFS
    OSOM->>C: CREATE/category/1.0.0<br/>ResourceCreate + resource, service and order ids
    C->>C: resolve the specification, check the cap
    C->>L: create aiModel (reserved, end = endOperatingDate)
    C->>C: save the link resourceId to aiModelId
    C->>TMF: CATALOG.UPD.RESOURCE: deploying
    TMF-->>C: Resource
    C-->>OSOM: reply: Resource (accepted)
    L->>D: build the image if needed, run the container
    L-->>C: AiModelDomainEvent: active
    C->>TMF: CATALOG.UPD.RESOURCE: serving + status.*
    TMF->>TMF: RFS ACTIVE, status.* copied onto the RFS
    Note over OSOM: 30 s check sees the RFS ACTIVE<br/>20 s order check: COMPLETED
    OSOM->>OSOM: CFS ACTIVE, AFTER_ACTIVATION copies status.endpoint
    U->>D: POST /invocations
```

- **Reply in time.** Creating the `aiModel` only writes a row and schedules the build, so the reply goes out well inside OSOM's 20 s. The build takes minutes and runs on the scheduler, as it does for REST clients.
- **A missing reply ends the order item.** If the reply does not come or is not a `Resource`, OSOM terminates the RFS with "Requesting Controller to deploy resource failed".

### 7.2 Reporting state

OpenSlice's two lines read different fields to decide the RFS's state. 2026Q2 reads `resourceStatus`. `develop` reads the ITU-T X.731 pair `operationalState` and `administrativeState` ("health"). Every report sets both, so that either version reaches the same state:

| This API | Reported as | `resourceStatus` | `operationalState` / `administrativeState` | `usageState` | RFS on 2026Q2 | RFS on `develop` | Order item |
|---|---|---|---|---|---|---|---|
| `aiModel` `reserved` (building, starting) | deploying | `reserved` | not set | `idle` | RESERVED | RESERVED (health pending) | in progress |
| `active` | serving | `available` | `enable` / `unlocked` | `active` | ACTIVE | ACTIVE (up) | COMPLETED |
| `designed` after a failed deployment; or no model could be resolved; or the cap is reached | failed | `alarm` | `disable` / `unlocked` | `idle` | INACTIVE | INACTIVE (down) | FAILED |
| `terminated`, or the `aiModel` is gone | ended | `suspended` | `disable` / `shutdown` | `idle` | TERMINATED | TERMINATED (gone) | (already finished) |

**Why not "held" while building.** The `develop` guide says to report HELD (`enable`/`locked`) as soon as a request is accepted. In the `develop` code, though, a HELD resource makes the RFS `INACTIVE`, and the order check that runs every 20 s fails any order item with an `INACTIVE` service. An image build takes minutes, so the order would fail while the build is still running. Leaving the pair unset (health *pending*) with `resourceStatus=reserved` keeps the RFS `RESERVED` on both lines. This is to be raised with the OpenSlice maintainers (section 14).

**Why `suspended` at the end.** 2026Q2 terminates the RFS only when all its resources are `suspended`; `unknown` (the `develop` guide's choice) leaves it as it is. `develop` terminates on `shutdown`, whatever the status.

```mermaid
stateDiagram-v2
    direction LR
    [*] --> Deploying: CREATE accepted
    [*] --> Failed: no matching model, or cap reached
    Deploying --> Serving: container runs
    Deploying --> Failed: build or start fails
    Serving --> Serving: UPDATE, replaced (7.4)
    Deploying --> Ended: DELETE
    Serving --> Ended: DELETE, or end date in this API
    Failed --> Deploying: UPDATE, retried
    Failed --> Ended: DELETE
    Ended --> [*]
```

**Every report is a snapshot.** A report is computed when it is sent, from the current `aiModel` and link, not from the event that caused it. A repeated, late or reordered report cannot move OpenSlice backwards, and resending is always safe, which the resync relies on (8.4).

### 7.3 Showing the endpoint to the customer

The `status.*` values land on the RFS (6.3). The customer looks at the CFS, so the CFS's LCM rules copy them up: once in `AFTER_ACTIVATION`, and again in `SUPERVISION` whenever they change (a model change gives a new endpoint). Clients that keep the endpoint should read `status.endpoint` again after a change.

### 7.4 Changing the model of a running service

```mermaid
sequenceDiagram
    autonumber
    actor U as Customer
    participant OSL as OpenSlice
    participant C as Controller
    participant L as Lifecycle

    U->>OSL: change modelVersion on the CFS
    OSL->>OSL: SUPERVISION rule copies it to the RFS
    OSL->>C: UPDATE (ResourceUpdate with the new modelVersion)
    C->>C: resolve: same specification as now? then reply and stop
    C->>L: create aiModel B (reserved), link.pending = B
    C->>OSL: report: serving A, "Deploying B, A still serving"
    C-->>OSL: reply: Resource
    alt B becomes active
        L-->>C: AiModelDomainEvent: B active
        C->>C: link.current = B, pending cleared
        C->>L: undeploy A
        C->>OSL: report: serving B, new status.endpoint
        OSL->>OSL: SUPERVISION rule copies the endpoint to the CFS
    else B fails
        L-->>C: AiModelDomainEvent: B designed
        C->>C: pending cleared
        C->>OSL: report: serving A, "Change to B failed: reason (reference)"
    end
```

- The old model serves until the new one does. The cost is two containers for the length of the build.
- An `UPDATE` that arrives while a change is pending supersedes it: the pending `aiModel` is removed and the newer request is deployed.
- If the new model fails, the service stays `ACTIVE` on the old one. `status.modelVersion` always shows what actually serves.
- An `UPDATE` for a resource whose deployment failed starts a fresh deployment of the requested model.
- Events for an `aiModel` that is neither the link's current nor its pending one (such as the old model being undeployed) are ignored.

### 7.5 Ending a deployment

```mermaid
sequenceDiagram
    autonumber
    participant OSL as OpenSlice
    participant C as Controller
    participant L as Lifecycle and scheduler

    alt terminated in OpenSlice: by a user, an order with action delete, or the service's end date
        OSL->>C: DELETE
        C->>L: undeploy the current and any pending aiModel, asynchronously
        C->>OSL: report: "Undeploying"
        C-->>OSL: reply: Resource
        L-->>C: AiModelDomainEvent: terminated
        C->>OSL: report: ended
    else end date reached in this API
        L->>L: endDate: undeploy, state terminated
        L-->>C: AiModelDomainEvent: terminated
        C->>OSL: report: ended
        OSL->>OSL: RFS TERMINATED
    end
```

- **Both sides can end it.** The controller copies `endOperatingDate` into the `aiModel`'s `endDate`, so the model stops on time even if OpenSlice is down at that moment. Whichever side acts first, the other finds the work done: a `DELETE` for an ended deployment reports *ended* again (decision O3).
- **Open-ended when the service is.** With no end date on the service, the `aiModel` gets none either. That needs a change, since a missing `endDate` becomes start + 1 day today (8.6).
- **Undeploy runs on the scheduler** for `DELETE`, because `docker stop` alone can take ten seconds and the reply has a 20 s budget.
- **A `DELETE` for an unknown resource** is answered with an *ended* report for that resource id, so OpenSlice can finish.

### 7.6 Failures

| Situation | The controller | OpenSlice sees |
|---|---|---|
| `resourceSpecification.name` is not `AiModelDeployment` | Replies with no body | RFS `TERMINATED`, "Requesting Controller to deploy resource failed" |
| No specification matches the inputs | Creates no `aiModel`; saves the link with the reason; reports *failed* | RFS `INACTIVE`, order item `FAILED`, reason in the resource's `status.infoMessage` |
| `osl.controller.max-active-models` reached | Same, with "capacity reached" | Same |
| Build or container start fails | The `aiModel` becomes `designed` (as today); reports *failed* with the note's reason and reference id | Same |
| Broker unreachable when a report is due | Retries with back-off; resyncs on reconnect (8.4) | The report arrives late but correct |
| OpenSlice slow to answer the first report | Replies after at most 10 s anyway, with a locally built `Resource`; the report goes to the retry queue | The order proceeds |
| This API down when OSOM sends `CREATE` | Back up, it drops any `CREATE` whose `JMSExpiration` has passed | OSOM's 20 s timeout terminates the RFS; nothing is deployed |
| Database down | Replies with no body | RFS `TERMINATED` |
| A container dies after serving | Not detected today | RFS stays `ACTIVE` (follow-up: liveness) |

### 7.7 Changes made through the REST API

A REST client could undeploy or delete an `aiModel` that an OpenSlice customer is using. While a link is live, a `PATCH` that changes the state and a `DELETE /aiModel/{id}` return `409 Conflict` and name the OpenSlice service. Reads and downloads stay allowed. An operator ends such a model by terminating the service in OpenSlice (decision O7). With the integration off, the guard is off too, so operators can clean up.

## 8. Inside this API

### 8.1 The `integrations/osl` package

Every bean in it is conditional on `osl.controller.enabled=true`. With the flag off, nothing connects to a broker and nothing else changes.

```mermaid
flowchart TB
    subgraph PKG["integrations/osl"]
        LIS["OslRequestListener<br/>CREATE / UPDATE / DELETE"]
        SVC["OslDeploymentService<br/>resolve, create, replace, end"]
        REP["OslResourceReporter<br/>one sender thread, retry, resync"]
        MAP["ResourceReportMapper<br/>link + aiModel to report"]
        REG["ResourceSpecRegistrar"]
        LINK[("OslResourceLink<br/>+ repository")]
        DTO["Wire DTOs"]
        CFG["OslControllerProperties<br/>OslJmsConfiguration"]
    end
    BUS[("Broker")]
    LC["AiModelLifecycleService"]
    SPECS["AiModelSpecificationRepositoryService"]
    EV["AiModelDomainEvent"]

    BUS --> LIS --> SVC
    SVC --> LC
    SVC --> SPECS
    SVC --> LINK
    SVC --> REP
    EV --> REP
    REP --> MAP
    REP --> LINK
    REP --> BUS
    REG --> BUS
```

| Class | Does |
|---|---|
| `OslControllerProperties` | The `osl.controller.*` settings (8.7) |
| `OslJmsConfiguration` | ActiveMQ client (OpenWire, as OpenSlice uses), listener container, a `JmsTemplate` with a 20 s receive timeout. Connects and reconnects in the background, so startup and the REST API never wait for the broker. |
| `ResourceSpecRegistrar` | Builds `AiModelDeployment` (6.1) and upserts it before the listeners start, and again after every reconnect |
| `OslRequestListener` | Three `@JmsListener` methods. Reads the headers in both spellings (9.2), parses the body, dispatches by specification name, returns the reply. |
| `OslDeploymentService` | The decisions: idempotent create, model resolution, cap, replace, end |
| `ResourceReportMapper` | A pure function from (link, `aiModel`) to a report: section 7.2 in one place, tested from that table |
| `OslResourceReporter` | Sends reports in order on one thread, retries, listens to `AiModelDomainEvent`, resyncs live links |
| `OslResourceLink` | The link entity and its repository (8.2) |
| Wire DTOs | `ResourceCreate`, `ResourceUpdate`, `Resource`, `Characteristic`, `ResourceSpecificationCreate`: only the fields used, unknown properties ignored (decision O4) |

The catalog publisher's classes are listed in 6.4.4.

### 8.2 The link table

`osl_resource_link`, created by Hibernate (`ddl-auto: update`) like the other tables, and added to [the schema document](DATABASE_SCHEMA.md).

| Column | Type | Meaning |
|---|---|---|
| `resource_id` | varchar(64), primary key | OpenSlice's resource id (`org.etsi.osl.resourceId`). Every report for this deployment goes to it. |
| `service_id` | varchar(64) | The RFS |
| `service_order_id` | varchar(64) | The order |
| `ai_model_id` | varchar(64), nullable | The `aiModel` serving, or being deployed, for this resource |
| `pending_ai_model_id` | varchar(64), nullable | The replacement being deployed (7.4) |
| `requested` | JSON | The inputs as last received |
| `failure_reason` | varchar(1000), nullable | Why there is no `aiModel` (no matching model, cap) |
| `ended_at` | timestamp, nullable | When the deployment ended. A link with this set is closed. |
| `last_report_at`, `last_report_ok` | timestamp, boolean | For the resync of failed reports |
| `created_at`, `updated_at` | timestamp | |

A table rather than characteristics on the `aiModel`: the controller looks links up by OpenSlice resource id on every message and by `aiModel` id on every event, and characteristics live in a JSON column that cannot be queried that way. It also keeps the `aiModel` a plain TMF 915 resource. For people browsing this API, the `aiModel`'s `description` says "OpenSlice service `<id>`, order `<id>`".

### 8.3 Handling a message

1. **Dispatch by specification name.** Only `AiModelDeployment` is handled; anything else gets a reply with no body (7.6).
2. **Idempotent by resource id.** A `CREATE` for a resource id that already has a link deploys nothing new: it reports the current snapshot and replies. A redelivered or retried message cannot start a second container.
3. **One message at a time per resource.** The listener locks the link row (`SELECT … FOR UPDATE`) for the whole message, so a `CREATE`, `UPDATE` and `DELETE` for the same resource never interleave. Messages for different resources run in parallel (listener concurrency 1 to 4).
4. **Answer in time.** The listener does database work and scheduling only. Builds and undeploys run on the scheduler. The first report gets at most 10 s; after that the listener replies with a locally built `Resource` and leaves the report to the retry queue.
5. **Choose, never describe.** Input values are trimmed and length-checked, and they only select a specification from this API's catalog. Nothing from a message reaches Docker.
6. **Never throw to the broker.** An error becomes a *failed* report plus a reply, so OSOM is not left waiting and the message is not redelivered in a loop. Only when nothing can be recorded (database down) does the listener reply with no body.

### 8.4 Reporting

- **Triggers:** the listener (the first report for each message, sent synchronously because its result is the reply), `AiModelDomainEvent` for an `aiModel` that is a link's current or pending one, and the resync.
- **One sender thread** with a queue keyed by resource id. A newer request for a resource replaces one still waiting, since both would send the same snapshot.
- **The message:** a partial `ResourceUpdate` with the state fields and the `status.*` characteristics, to `CATALOG.UPD.RESOURCE` with the headers `resourceId` and `triggerServiceActionQueue=false`. The second header stops OpenSlice from treating the controller's own write as a day-2 change and sending it back as `UPDATE`.
- **Retry:** after 1 s, 5 s and 30 s, then every 5 minutes, with `last_report_ok=false` in between.
- **Resync:** the snapshot of every live link is sent after startup and after every reconnect. A job every 10 minutes resends links whose last report failed.

### 8.5 Startup

```mermaid
sequenceDiagram
    autonumber
    participant App as This API
    participant B as Broker
    participant TMF as OpenSlice TMF API

    App->>App: REST API, catalog sync, deployment recovery (as today)
    App->>B: connect (in the background, retried)
    App->>B: CATALOG.UPDADD.RESOURCESPEC: AiModelDeployment
    B->>TMF: upsert the resource specification
    App->>B: start the CREATE, UPDATE and DELETE listeners
    App->>B: resync: the snapshot of every live link
    Note over App: recovered builds finish later<br/>and report through events
```

Registration comes first, so that the specification in OpenSlice matches the code before any request is handled.

### 8.6 Changes to existing code

| Where | Change | Why |
|---|---|---|
| [`AiModelLifecycleService`](../src/main/java/org/etsi/osl/controllers/tmf915/deployment/AiModelLifecycleService.java) | A create method for the controller: takes the end date as given (null stays null, no start + 1 day) and sets the description. Server-owned characteristics are still stripped and validation still runs. | 7.5 |
| `AiModelLifecycleService` | A guard on state-changing `PATCH` and on `DELETE`, through an interface (`AiModelChangeGuard`) that the `osl` package implements, so the core does not depend on it. | 7.7 |
| [`DeploymentScheduler`](../src/main/java/org/etsi/osl/controllers/tmf915/deployment/DeploymentScheduler.java) | A public "undeploy now, asynchronously" method. `scheduleUndeploy` exists but is private. | 7.5 |
| [`AiModelSpecificationRepository`](../src/main/java/org/etsi/osl/controllers/tmf915/repo/AiModelSpecificationRepository.java) | `findFirstByNameOrderByLastUpdateDesc`, for an empty `modelVersion`. The existing `findByName` returns an `Optional` and fails when a name has several versions; it has no callers and is replaced. For the publisher: the specifications with a given set of `lifecycleStatus` values. | 6.1, 6.4 |
| `pom.xml` | `spring-boot-starter-activemq`; `activemq-broker` for tests; `spring-boot-starter-oauth2-client` for the publisher | 8.1, 12, 6.4 |
| Docs | [Integration guide](INTEGRATION_GUIDE.md): an OpenSlice section. [User guide](USER_GUIDE.md): configuration. [Schema](DATABASE_SCHEMA.md): the new table. New `OSL_SERVICE_GUIDE.md` for OpenSlice designers (RFS, CFS, LCM rules). `CHANGELOG.md`. | |

### 8.7 Configuration

```yaml
osl:
  controller:
    enabled: false                    # off by default: no broker connection
    category: aimodel.tmf915.example.org   # the controller's address (decision O5)
    version: 1.0.0                    # the contract version (6.1)
    max-active-models: 10             # live OpenSlice deployments, pending replacements included
    request-timeout: 20s              # outbound requests to OpenSlice
    first-report-budget: 10s          # 8.3, rule 4
  publisher:                          # 6.4; needs the controller
    enabled: false
    base-url: https://openslice-host/tmf-api
    token-uri: https://openslice-host/auth/realms/openslice/protocol/openid-connect/token
    client-id: tmf915-publisher
    client-secret: ${OSL_PUBLISHER_CLIENT_SECRET}
    category-id: ""                   # an existing OpenSlice service category
    lifecycle-statuses: Active        # decision O11
    interval: 5m

spring:
  activemq:
    broker-url: tcp://openslice-host:61616
    user: ${OSL_BROKER_USER}
    password: ${OSL_BROKER_PASSWORD}
```

`status.endpoint` is the address the deployer reports today, so the Docker host must be reachable from wherever OpenSlice customers call the model.

## 9. Wire contract

### 9.1 Queues

| Queue | Direction | Body | Headers |
|---|---|---|---|
| `CATALOG.UPDADD.RESOURCESPEC` | this API → OpenSlice, request-reply | `ResourceSpecificationCreate` | `aname`, `aversion`, `acategory` |
| `CREATE/<category>/<version>` | OSOM → this API, request-reply | `ResourceCreate` | ids (9.2) |
| `UPDATE/<category>/<version>` | OSOM → this API, request-reply | `ResourceUpdate`: the current resource with the changed service values | ids |
| `DELETE/<category>/<version>` | OSOM → this API, request-reply | `ResourceUpdate`: the current resource | ids |
| `CATALOG.UPD.RESOURCE` | this API → OpenSlice, request-reply | `ResourceUpdate`, partial | `resourceId`, `triggerServiceActionQueue=false` |
| `CREATE\|UPDATE\|DELETE/<category>/<version>/PLANNING` | OSOM → controller | | Not consumed in the first version (O9) |

Replies to OSOM go to `JMSReplyTo` with the request's `JMSCorrelationID`; a `@JmsListener` method's return value does both. The reply is the `Resource` that `CATALOG.UPD.RESOURCE` returned.

### 9.2 Headers on requests from OSOM

OSOM sets `org.etsi.osl.resourceId`, `org.etsi.osl.serviceId`, `org.etsi.osl.serviceOrderId` and `org.etsi.osl.prefixName`. It sends through Apache Camel, whose JMS component by default writes a `.` in a property name as `_DOT_`, because JMS property names must be Java identifiers. A client that is not Camel therefore sees `org_DOT_etsi_DOT_osl_DOT_resourceId`. The listener accepts both spellings. The first contract test against a real broker confirms which one arrives.

### 9.3 Examples

A `CREATE` body (abridged):

```json
{
  "name": "AiModelDeployment-6f0c2a8e-…",
  "category": "aimodel.tmf915.example.org",
  "resourceVersion": "1.0.0",
  "startOperatingDate": "2026-12-01T09:00:00Z",
  "endOperatingDate": "2026-12-08T09:00:00Z",
  "resourceSpecification": { "id": "…", "name": "AiModelDeployment", "version": "1.0.0" },
  "resourceCharacteristic": [
    { "name": "Kind", "valueType": "TEXT", "value": { "value": "aimodel.tmf915.example.org" } },
    { "name": "modelName", "valueType": "TEXT", "value": { "value": "jamming-classifier" } },
    { "name": "modelVersion", "valueType": "TEXT", "value": { "value": "" } },
    { "name": "aiModelSpecificationId", "valueType": "TEXT", "value": { "value": "" } }
  ]
}
```

A *serving* report:

```json
{
  "resourceStatus": "available",
  "operationalState": "enable",
  "administrativeState": "unlocked",
  "usageState": "active",
  "resourceCharacteristic": [
    { "name": "status.aiModelId", "valueType": "TEXT", "value": { "value": "3f2c9a1b-…" } },
    { "name": "status.aiModelSpecificationId", "valueType": "TEXT", "value": { "value": "9d41…" } },
    { "name": "status.modelVersion", "valueType": "TEXT", "value": { "value": "m-846ff5a9b35e…" } },
    { "name": "status.endpoint", "valueType": "TEXT", "value": { "value": "http://10.0.0.5:5101/invocations" } },
    { "name": "status.inferencePayloadExample", "valueType": "LONGTEXT", "value": { "value": "{\"dataframe_split\": {…}}" } },
    { "name": "status.deployedAt", "valueType": "TEXT", "value": { "value": "2026-12-01T09:03:12Z" } },
    { "name": "status.infoMessage", "valueType": "TEXT", "value": { "value": "Serving jamming-classifier m-846ff5a9b35e" } }
  ]
}
```

Enum values are lower case on the wire (`enable`, `unlocked`, `available`), as OpenSlice's model serialises them.

## 10. Security

- **The broker is the trust boundary.** Whoever can send to `CREATE/<category>/<version>` can start containers on the Docker host; the bus carries no token. Keep the broker on OpenSlice's internal network, do not keep the credentials of OpenSlice's examples (`artemis`/`artemis`), and give this API its credentials through the environment.
- **Messages choose; they never describe.** OpenSlice can only pick a specification from this API's catalog. No Docker host, image, port or command comes from a message, and the server-owned characteristics stay server-owned.
- **Text messages only.** Bodies are JSON. No Java object messages are accepted, so the ActiveMQ client's `trust-all` package setting, which the reference controller turns on, stays off.
- **A cap on containers.** `max-active-models` bounds how many containers OpenSlice orders can start. A request over it fails with a reason instead of filling the host.
- **The inference endpoint is unauthenticated, as today.** Through OpenSlice it is handed to every customer who orders. Acceptable on a trial network; a gateway with tokens is a follow-up (O8).
- **REST cannot pull a customer's model** away from under OpenSlice (7.7).
- **The publisher holds an OpenSlice admin credential**, because specification writes need `ROLE_ADMIN`. Use a dedicated confidential client in OpenSlice's Keycloak, and only when the publisher is on. What it writes comes from this API's own catalog; nothing in a message from OpenSlice reaches it.

## 11. Compatibility: OpenSlice 2026Q2 and `develop`

| Aspect | 2026Q2 (released) | `develop` (2026Q4 line) | This design |
|---|---|---|---|
| RFS state from its resources | `resourceStatus`: all `available` → ACTIVE; any `alarm` → INACTIVE; any `reserved` or `standby` → RESERVED; all `suspended` → TERMINATED; `unknown` → unchanged | Health: all up → ACTIVE; any down, held or gone → INACTIVE; all gone → TERMINATED; any pending → RESERVED (an ACTIVE service stays ACTIVE) | Every report sets both fields (7.2) |
| What to report when a request is accepted | | Guide: HELD | Health left unset (7.2) |
| What to report at teardown | | Guide: `resourceStatus=unknown` with `shutdown` | `suspended` with `shutdown`, which 2026Q2 needs |
| Queues, headers, payloads, characteristic copying, the 20 s and 30 s timings | Same | Same | |

## 12. Testing

| Level | What | How |
|---|---|---|
| Unit | `ResourceReportMapper` over every `aiModel` state and link state (the 7.2 table as test data); headers in both spellings; model resolution (id; name and version; name only; no match); the cap | JUnit, in `mvn test` |
| Spring, with a broker | The three verbs against an embedded ActiveMQ broker. A fake OpenSlice consumes `CATALOG.*` and answers. Fixtures of `CREATE`/`UPDATE`/`DELETE`, built from OSOM's code and sent with Camel-style headers. Asserts the replies and reports; a redelivered `CREATE` creates no second `aiModel`; replace; `DELETE` during a pending replace; broker restart and resync. | In `mvn test`, no Docker; the deployer is mocked |
| Integration | A real OpenSlice 2026Q2 (its Docker Compose deployment): register, design RFS and CFS, order, wait for ACTIVE, call the endpoint, change the version, terminate. Then the same against `develop`. Fixtures re-recorded from the real broker. | By hand, scripted like [`scripts/verify_model_artifacts.py`](../scripts/verify_model_artifacts.py) |

## 13. Decisions

| # | Decision | Options | Recommendation | **Decision** |
|---|---|---|---|---|
| O1 | How models appear in OpenSlice's catalog | (a) one generic CFS, designed by hand / (b) (a) plus one published CFS per model name (6.4) / (c) one published CFS per model version | **(a) first, then (b)** as a second step, off by default. (a) needs no OpenSlice admin rights and is enough to prove the flow; (b) needs an admin credential and REST access to OpenSlice. (c) floods the catalog, since the AutoML work adds a version per run. One generic resource specification in every case. | — |
| O2 | How the customer picks a model | Name and version / specification id / both | **Both.** Name and version (empty: newest) for people, the id for tools; the id wins. | — |
| O3 | Who ends a deployment | OpenSlice only (`DELETE`) / this API (`endDate`) / both | **Both.** `endOperatingDate` is copied into `endDate`; whichever acts first wins. The model stops on time even if OpenSlice is down. Open-ended when the service has no end date. | — |
| O4 | Messaging stack | Spring JMS with the ActiveMQ client and own DTOs / Apache Camel with OpenSlice's model library, as the reference controller does | **Spring JMS with own DTOs** (about five small classes). OpenSlice's library is a `2026Q4-SNAPSHOT` from ETSI's GitLab registry, built for Spring Boot 3, and brings JPA entities; Camel is a large new dependency for five queues. Costs: no `applyHealth` helper (the 7.2 table replaces it) and the `_DOT_` header spelling to handle (9.2). Revisit if OpenSlice is to ship this controller. | — |
| O5 | Category | A domain the project owns, e.g. `aimodel.tmf915.6g-xcel.eu` / under `osl.etsi.org` | **A domain the project owns.** Not `osl.etsi.org` without ETSI's agreement ([open-source roadmap](OPEN_SOURCE_ROADMAP.md), names). It is the controller's address, so changing it later means redesigning every RFS. | — |
| O6 | Changing the model of a running service | Replace (new beside old) / redeploy in place / refuse | **Replace.** No gap in serving, and a failed change leaves the old model serving. Cost: two containers during the build. | — |
| O7 | REST changes to models OpenSlice owns | Allow, and OpenSlice follows / refuse with `409` | **Refuse** state changes and deletes, so there is one place to end a customer's service. | — |
| O8 | Inference endpoint for OpenSlice customers | As is, on a trusted network / a gateway with tokens first | **As is** for the 6G-XCEL trials; the gateway is a follow-up. | — |
| O9 | OpenSlice planning (simulation) | Not supported / report estimates | **Not supported** in the first version. OSOM's planner then has no figures from this controller. | — |
| O10 | What a published entry stands for | A model name, versions as a choice / a model version | **A model name**, with its publishable versions as an `ENUM` choice, the newest as default. | — |
| O11 | Which specifications are published | All / by `lifecycleStatus` / by an opt-in tag | **By `lifecycleStatus`**, default `Active`, configurable. | — |
| O12 | How the publisher writes to OpenSlice | REST with an admin client credential / the bus where possible, REST for the rest | **REST for everything.** Categories and rules need it anyway, and the bus upsert is not usable (6.4.2). | — |

## 14. Risks and open questions

| Risk | Mitigation |
|---|---|
| OpenSlice changes its state rules again (2026Q2 to `develop` already did) | Both fields in every report; the mapping in one class with table tests; integration tests against both lines |
| Header spelling or reply correlation differs from what Spring JMS assumes | Both spellings accepted; a contract test against a real broker is the first step of the messaging PR |
| Lost messages or restarts on either side | Snapshot reports, resync, idempotent `CREATE` |
| Long or stuck builds | Builds are already asynchronous. OSOM's wait has no time limit, so a slow build only takes long; a failed one reports *failed*. |
| Docker host fills up | The cap; image reuse as today |
| A container dies after serving | Not detected; the RFS stays `ACTIVE` (follow-up: liveness) |
| The CFS rules are designed wrongly | The designer guide gives the exact rules; the integration test covers the replace path |

**To verify on a running OpenSlice** (before or during the messaging PR):

1. Which header spelling arrives (9.2), and that a Spring JMS reply reaches OSOM's Camel request.
2. On `develop`: leaving health unset while building keeps the order in progress (7.2). On 2026Q2: `suspended` terminates the RFS.
3. Whether the portal copies the resource specification's characteristics into an RFS created from it, or the designer adds them by hand.
4. That terminating a service, including by its end date, reaches the controller as `DELETE`.
5. That an LCM rule on the CFS can set the RFS's characteristics during `SUPERVISION`, as the Calculator example does.
6. That a `CREATE` nobody consumed in time expires (Camel normally gives a request-reply message a time to live equal to its timeout).
7. Whether an RFS made with the portal's "from resource specification" helper has the resource specification reference (6.2).
8. That a CFS characteristic `AiModelDeploymentRFS::modelVersion` reaches the RFS's `modelVersion` at creation (6.4.1), and whether OpenSlice also passes it down on day 2 (the action `EVALUATE_CHILD_CHARACTERISTIC_CHANGED` suggests so; then the `SUPERVISION` rule need not copy inputs).
9. That the portal shows an `ENUM` characteristic as a choice.
10. That `PATCH /serviceCandidate/{id}` with a `category`, and `POST`/`PATCH` of LCM rules, work with a client-credentials token holding `ROLE_ADMIN`.

**To raise with the OpenSlice maintainers:**

- On `develop`, a resource reported HELD makes its RFS `INACTIVE`, and the order check then fails the order item, while the guide and its `KubernetesCluster` example report HELD during provisioning.
- `AutomaticallyHandleAction` checks `startsWith("status.")` on a characteristic's value, not its name.
- The message-bus documentation lists the headers of `CATALOG.UPD.RESOURCE` as `resourceid, propagateToSO`; the code reads `resourceId` and `triggerServiceActionQueue`.
- The `CATALOG.UPDADD.SERVICESPEC` route calls `updateOrAddServiceSpecification` with three arguments (`serviceSpecId`, `forceId`, body); the method takes two, and its add path ignores the given id.
- `specFromResourceSpec` builds a `ResourceSpecificationRef` and never attaches it to the RFS it creates.

## 15. Delivery outline

[`OSL_SERVICE_PLAN.md`](OSL_SERVICE_PLAN.md) breaks these into pull requests with checklists.

```mermaid
flowchart LR
    V0["V0<br/>checks on a running OpenSlice"] --> P3
    P1["P1<br/>lifecycle changes"] --> P2["P2<br/>link table + report mapping"]
    P2 --> P3["P3<br/>broker, registration,<br/>CREATE + DELETE, reporter"]
    P3 --> P4["P4<br/>UPDATE: replace"]
    P3 --> P5["P5<br/>REST guard, cap"]
    P4 --> P6["P6<br/>end to end against OpenSlice,<br/>designer guide, docs"]
    P5 --> P6
    P6 --> P7["P7<br/>publisher: shared entries"]
    P7 --> P8["P8<br/>publisher: one CFS per model"]
```

| PR | Content |
|---|---|
| V0 | Not code: the checks of section 14 on a running OpenSlice, and fixtures of real messages for the tests. Can run alongside P1 and P2. |
| P1 | Open-ended create path for the controller, asynchronous undeploy-now, newest-version lookup, the `AiModelChangeGuard` interface (no-op). Useful without OpenSlice. |
| P2 | `OslResourceLink`, `ResourceReportMapper`, properties. No broker yet. |
| P3 | Broker connection, specification registration, `CREATE` and `DELETE`, reporter, resync, embedded-broker tests. After this, an order and a termination work end to end. |
| P4 | `UPDATE` with replace (7.4) |
| P5 | The `409` guard (7.7) and the cap |
| P6 | Runs against OpenSlice 2026Q2 and `develop`; the designer guide; the docs in 8.6 |
| P7 | Publisher, shared entries: REST client and token, `osl_catalog_entry`, the RFS, the two rules, the generic CFS, the reconcile job |
| P8 | Publisher, one CFS per model name: grouping, the `ENUM` of versions, category, `Obsolete`, adding CFSs to the rules |

## 16. Follow-ups (not designed here)

- **Liveness:** watch containers after they serve (inspect the container or probe the endpoint) and report *failed* or *serving*.
- **Planning support:** consume the `/PLANNING` queues and report build time and cost estimates, measured from past builds.
- **Product offerings:** publish a TMF 620 product offering for each published CFS, for OpenSlice's product portal.
- **A gateway with tokens** in front of the inference endpoints.
- **Metrics through METRICO:** inference latency and request counts through Prometheus and TMF 628, so LCM rules can act on them, for example to change versions.
- **Accounting:** record the OpenSlice customer on the `aiModel` (`relatedParty`).
- **Upstream contribution** of the controller, which depends on the licence decision in the [open-source roadmap](OPEN_SOURCE_ROADMAP.md).
