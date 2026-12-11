# AI models as an OpenSlice service: plan

Make this API an OpenSlice generic controller, so that customers order AI models through OpenSlice and get a running inference endpoint; then, optionally, publish the catalogued models to OpenSlice's catalog. The design, with the reasons for each choice, is in [`OSL_SERVICE_DESIGN.md`](OSL_SERVICE_DESIGN.md) ("design" below); this plan orders the work into pull requests and lists what must be decided first. It follows the working rules of [`BUG_FIX_PLAN.md`](BUG_FIX_PLAN.md) and the format of [`AUTOML_INTEGRATION_PLAN.md`](AUTOML_INTEGRATION_PLAN.md).

## Goal

On OpenSlice 2026Q2, and on the 2026Q4 line on OpenSlice's `develop` branch:

1. A customer orders "AI model as a service" with a model name, and optionally a version. The order completes when the container serves, and the endpoint is shown on the customer's service.
2. Changing the version of the running service switches to the new model without a gap. Terminating the service, or its end date passing, removes the container.
3. After restarts or lost messages on either side, OpenSlice and this API agree on the state.
4. With the publisher on, a model logged to MLflow appears in OpenSlice's marketplace within minutes as its own orderable service.
5. With both integration flags off, this API behaves exactly as today.

## Current state (2026-11-27)

- **Deployment is asynchronous already.** `POST /aiModel` with `reserved` returns at once; `DeploymentScheduler` builds and starts the container on a background thread, records `active` or `designed`, and publishes `AiModelDomainEvent` (used by the webhooks).
- **A missing end date becomes start + 1 day** (`AiModelLifecycleService.applyDefaultDates`), although the scheduler already handles a null `endDate`.
- **Undeploy is synchronous** (`PATCH` to `inactive`); the scheduler's `scheduleUndeploy` is private.
- **Lookup by name** (`AiModelSpecificationRepository.findByName`) returns an `Optional` and fails when a name has several versions. Nothing calls it.
- **No messaging dependency and no OpenSlice code.** The package is `org.etsi.osl.controllers.tmf915` and the demo Keycloak realm is called `openacross`, but nothing talks to OpenSlice.
- **Nothing watches a container** after it becomes `active`.
- **OpenSlice's side**, read from its code (design 2.3): the controller contract on `CREATE|UPDATE|DELETE/<category>/<version>` with reports on `CATALOG.UPD.RESOURCE`; 2026Q2 derives a service's state from `resourceStatus`, `develop` from the X.731 health pair. Ten points still need a running OpenSlice to confirm (design section 14), which is what V0 is for.

## Decisions (to make before starting)

Options and reasons are in design section 13.

| #   | Decision | Recommendation | **Decision** | Blocks |
| --- | -------- | -------------- | ------------ | ------ |
| O1  | How models appear in OpenSlice's catalog | Generic CFS first (P1–P6); then one published CFS per model name (P7–P8), off by default | — | P7 |
| O2  | How the customer picks a model | Name and version (empty: the newest), or the specification id, which wins | — | P3 |
| O3  | Who ends a deployment | Both: `endOperatingDate` is copied into `endDate`; open-ended when the service has no end date | — | P1 |
| O4  | Messaging stack | Spring JMS with the ActiveMQ client and own DTOs | — | P2 |
| O5  | Category (the controller's address) | A domain the project owns, for example `aimodel.tmf915.6g-xcel.eu` | — | P3 |
| O6  | Changing the model of a running service | Replace: deploy beside the old one, switch once it serves | — | P4 |
| O7  | REST changes to models OpenSlice owns | Refuse with `409` | — | P5 |
| O8  | Inference endpoint access | As is for the trials; a gateway later | — | P6 |
| O9  | Planning (simulation) support | Not in the first version | — | P3 |
| O10 | What a published entry stands for | A model name, with its versions as an `ENUM` | — | P8 |
| O11 | Which specifications are published | By `lifecycleStatus`, default `Active` | — | P8 |
| O12 | How the publisher writes to OpenSlice | REST, with an admin client credential | — | P7 |

## Pull requests

V0, P1 and P2 can start at once. V0's answers must be in before P3's broker tests are final, because they fix the header spelling and the message fixtures. P7 needs the rules exported in V0 and the resource specification id that P3 keeps.

```mermaid
flowchart LR
    V0["V0<br/>checks on a running OpenSlice"] --> P3
    P1["P1<br/>lifecycle changes"] --> P2["P2<br/>link table + report mapping"]
    P2 --> P3["P3<br/>broker, registration,<br/>CREATE + DELETE, reporter"]
    P3 --> P4["P4<br/>UPDATE: replace"]
    P3 --> P5["P5<br/>REST guard, cap"]
    P4 --> P6["P6<br/>end to end, designer guide"]
    P5 --> P6
    P6 --> P7["P7<br/>publisher: shared entries"]
    P7 --> P8["P8<br/>publisher: one CFS per model"]
```

### Milestone 1: an order deploys a model

#### V0: checks on a running OpenSlice

Not code. It answers the open questions of design section 14 before code depends on them, and records real messages as test fixtures. Manual, on a throwaway OpenSlice 2026Q2 stack (OpenSlice's Docker Compose deployment), run beside this API's stack rather than inside it. OpenSlice brings its own Keycloak on port 8080, like this API's stack, so the two need separate ports. On this machine's Docker disk, Keycloak's first start is slow (see the verification outcome in [`MODEL_ARTIFACT_ACCESS_PLAN.md`](MODEL_ARTIFACT_ACCESS_PLAN.md)).

- [ ] **Stack:** OpenSlice 2026Q2 running; versions, ports and the admin login noted here; the Artemis web console reachable.
- [ ] **Messages** (design 14, items 1, 4 and 6): create a test resource specification under a test category in the portal, design an RFS and a CFS on it, and order the CFS with no controller listening. Read the waiting `CREATE` in the Artemis console: header names and spelling, body, `JMSReplyTo`, `JMSCorrelationID`, `JMSExpiration`. Then change a characteristic of the RFS (`UPDATE`) and terminate the service (`DELETE`), and read those messages too.
- [ ] **Portal** (items 3, 7 and 9): does an RFS made from the resource specification get its characteristics and the `resourceSpecificationRef`; does an `ENUM` characteristic show as a choice.
- [ ] **State rules** (item 2): play the controller by `PATCH`ing the resource over OpenSlice's REST API (`/tmf-api/resourceInventoryManagement/v4/resource/{id}`) through each row of design table 7.2, and note the RFS's and the order's state after each. On 2026Q2; also on `develop` if a `develop` stack can be built in reasonable time. If REST updates do not trigger OpenSlice's state rules the way bus updates do, note it and repeat this in P3 with the real controller.
- [ ] **Bundle values and rules** (items 5 and 8): a CFS characteristic `<RFS name>::modelVersion` reaches the RFS at creation, and whether also on day 2; a `SUPERVISION` rule on the CFS can set an RFS characteristic. Design the two rules of design 6.2 in the Blockly editor and export them as JSON, for P6 and P7.
- [ ] **Publisher calls** (item 10): with a confidential client holding `ROLE_ADMIN`, `POST /serviceCatalogManagement/v4/serviceSpecification`, `PATCH /serviceCatalogManagement/v4/serviceCandidate/{id}` with a category, and `POST`/`PATCH /lcmrulesmanagement/v1/lcmRuleSpecification`.
- [ ] **Fixtures:** the recorded `CREATE`, `UPDATE` and `DELETE` messages (body and headers) and a `CATALOG.UPD.RESOURCE` reply in `src/test/resources/osl/`, with host names and ids that identify the test stack replaced.
- [ ] **Outcome:** each answer here and in design section 14. Where an answer differs from the design, the design is changed first, then this plan.

#### P1: lifecycle changes for a controller

Useful without OpenSlice, and no new dependency.

- [ ] **Create path for internal callers** in `AiModelLifecycleService` (design 8.6): takes the end date as given (null stays null), starts now, sets a description; server-owned characteristics are still stripped and validation still runs. REST behaviour is unchanged: an omitted end date still becomes start + 1 day. Tests: an open-ended model deploys and gets no teardown, also after a restart (recovery skips a null `endDate`); a given end date is honoured; the REST default is unchanged.
- [ ] **Undeploy now, asynchronously,** in `DeploymentScheduler`: returns at once, cancels a scheduled deploy, stops a build in progress the way a REST undeploy does today (the outcome is not recorded and the new container is removed), and records `terminated` with its event like `executeUndeploy`. Tests: returns before the undeploy runs; building, active and already terminated models.
- [ ] **Newest version by name:** `findFirstByNameOrderByLastUpdateDesc` replaces the unused `findByName`; a service method on top. Tests: two versions, one, none.
- [ ] **`AiModelChangeGuard`:** an interface with a no-op default bean, asked before a state-changing `PATCH` and before `DELETE /aiModel/{id}`; a refusal becomes `409` through `ApiExceptionHandler`, with the guard's message. Tests with a test guard: `409` and its message; reads and other `PATCH`es unaffected; the no-op guard changes nothing.
- [ ] `mvn clean test` green. No docs: nothing is client-visible yet.

#### P2: link table and report mapping

No broker yet; everything here is unit-tested.

- [ ] **Properties:** `OslControllerProperties` (`osl.controller.*`, design 8.7), validated at startup when enabled (category and version not blank). Every `integrations/osl` bean is conditional on `osl.controller.enabled`; a test asserts that the default context has none of them.
- [ ] **Link table:** `OslResourceLink` and its repository (design 8.2): by resource id with a pessimistic lock, by current or pending `aiModel` id, live links, links whose last report failed.
- [ ] **Wire DTOs** (decision O4): `ResourceCreate`, `ResourceUpdate`, `Resource`, `Characteristic`, `ResourceSpecificationCreate`; lower-case enum values on the wire; unknown properties ignored. Tests: round trip of the V0 fixtures, or of fixtures built from OSOM's code until V0 is done.
- [ ] **Header reader:** accepts `org.etsi.osl.resourceId` and `org_DOT_etsi_DOT_osl_DOT_resourceId` (and the same for the other headers); a missing resource id is an error.
- [ ] **`ResourceReportMapper`** (design 7.2): every row of the table as a test case, plus a pending replacement (serving the old model, the message names both), a failed replacement, a link without an `aiModel` (its failure reason), a deleted `aiModel` (ended), and the failure reason taken from the `aiModel`'s latest note.
- [ ] Docs: `DATABASE_SCHEMA.md` (the new table).

#### P3: messaging, `CREATE` and `DELETE`

After this PR, ordering and terminating work end to end.

- [ ] **Broker connection:** `spring-boot-starter-activemq`, and `activemq-broker` for tests. `OslJmsConfiguration`: connection factory from `spring.activemq.*`, text messages only, no `trust-all`; listener container with concurrency 1–4; a `JmsTemplate` with the request timeout. It connects in the background and keeps retrying, so startup and the REST API never wait for the broker.
- [ ] **Registration:** `ResourceSpecRegistrar` (design 6.1) upserts `AiModelDeployment` before the listeners start and after every reconnect, keeps the returned id (P7 needs it), and parses the reply leniently.
- [ ] **`CREATE`** (design 7.1, 8.3), in `OslRequestListener` and `OslDeploymentService`: dispatch by specification name (unknown: a reply with no body); idempotent by resource id; model resolution (decision O2); the `aiModel` through P1's create path, with `endOperatingDate` and the description; the link saved under the row lock; the first report within `first-report-budget`, otherwise a locally built `Resource` as the reply; expired messages dropped; nothing thrown to the broker.
- [ ] **`DELETE`** (design 7.5): asynchronous undeploy of the current and the pending `aiModel`; an "Undeploying" report and the reply; *ended* once the model is terminated; an unknown resource is answered with an *ended* report.
- [ ] **`UPDATE`,** until P4: reply with the current snapshot and change nothing.
- [ ] **Reporter:** `OslResourceReporter` (design 8.4): one sender thread, a queue keyed by resource id, retry with back-off, the `AiModelDomainEvent` listener (current and pending models only), resync after startup and after every reconnect, and a job for failed reports.
- [ ] **Tests** with an embedded broker (design 12): a fake OpenSlice answers `CATALOG.*`; fixtures are sent with Camel-style headers. Order to serving; build failure; no matching model; a redelivered `CREATE` makes one `aiModel`; `DELETE` while building and while serving; unknown resource; OpenSlice slow to answer (reply after the budget); broker restart and resync; integration off means no connection attempt.
- [ ] **Docs:** `INTEGRATION_GUIDE.md`, a new section "OpenSlice" (what the integration does, the resource specification, enabling it, how state is reported); `USER_GUIDE.md`, configuration and troubleshooting; `docker-compose.yml` passes the settings through; `CHANGELOG.md`.

### Milestone 2: day 2 and safeguards

#### P4: `UPDATE`, replacing the model

- [ ] **Replace** (design 7.4): resolve; the same specification means reply and change nothing; otherwise deploy beside the old one as pending; on `active`, move the link and undeploy the old one; on failure, keep the old one and report the reason. A newer `UPDATE` supersedes a pending one. An `UPDATE` on a failed link deploys afresh.
- [ ] **Tests** with the embedded broker: replace succeeds (one report while both run, one after the switch); replace fails; superseded replace; `DELETE` during a pending replace removes both; an event for the old model after the switch is ignored.
- [ ] Docs: integration guide, the day-2 part.

#### P5: REST guard and capacity cap

- [ ] **`OslChangeGuard`**, implementing P1's interface (design 7.7): `409`, naming the OpenSlice service and order, while a link is live; off when the integration is off.
- [ ] **`max-active-models`** (design 7.6): counts live links with a current or pending `aiModel`, so a replace counts; over it, *failed* with "capacity reached".
- [ ] **Tests:** MockMvc `409` on a state change and on `DELETE`, `200` on reads and on other `PATCH`es; the cap on create and on replace.
- [ ] Docs: user guide (the `409` for OpenSlice-owned models), integration guide, `CHANGELOG.md`.

#### P6: end to end against OpenSlice, designer guide

- [ ] **Designer guide** `docs/OSL_SERVICE_GUIDE.md`, for OpenSlice service designers: the RFS and the CFS step by step (design 6.2), the two LCM rules (the JSON exported in V0, kept in `docs/osl/`), the category, and what customers see.
- [ ] **Script** `scripts/verify_osl_service.py`, configured by environment variables like `verify_model_artifacts.py`: order, wait for `ACTIVE` and `COMPLETED`, call the endpoint, change the version, terminate, check the container is gone; checks the reports and both sides' states along the way.
- [ ] **Run** against OpenSlice 2026Q2, then `develop` if a stack is available. Outcome in "Verification of the whole feature" below.
- [ ] Docs: a README line; integration guide limitations (endpoint without authentication, decision O8; no liveness check); design section 14 updated with the outcome.

### Milestone 3: models published to OpenSlice's catalog (optional)

#### P7: publisher, shared entries

- [ ] **Properties:** `OslPublisherProperties` (design 8.7), conditional on `osl.publisher.enabled`; the application refuses to start with the publisher on and the controller off.
- [ ] **REST client:** `OpenSliceCatalogClient` with `spring-boot-starter-oauth2-client`, a client-credentials token from OpenSlice's Keycloak, and a `RestClient` for `/serviceCatalogManagement/v4` and `/lcmrulesmanagement/v1`. Errors are logged with status and body, secrets never.
- [ ] **State:** `OslCatalogEntry` and its repository (design 6.4.3).
- [ ] **Reconcile job** `CatalogPublisher` (design 6.4.2), at startup and every `interval`: the RFS (referencing the resource specification id that P3 keeps), the two rules from the exported JSON, the generic CFS with the `AiModelDeploymentRFS::` names. Content hashed, written only on change, recreated on `404`; errors per entry, retried at the next run.
- [ ] **Tests** with `MockRestServiceServer`: the first run creates all four entries; a second run writes nothing; changed content updates one; a `404` recreates; a token failure leaves the entries untouched.
- [ ] Docs: `DATABASE_SCHEMA.md`; user guide (the publisher settings, and the client to create in OpenSlice's Keycloak).

#### P8: publisher, one CFS per model name

- [ ] **`CatalogEntryBuilder`** (design 6.4.1): the publishable specifications grouped by name (decisions O10, O11); the CFS's fields and characteristics, with the `ENUM` of versions newest first, `info.metrics` and `info.inputs`.
- [ ] **Publishing:** create the CFS, then set its category through the candidate; update on change; `Obsolete` when no publishable version is left; the rules' `serviceSpecs` kept equal to the published CFSs.
- [ ] **Tests:** builder table tests (one version, several, a new version arrives, the only version becomes `In test`); the publisher with `MockRestServiceServer` (new name, new version, obsolete, rule list).
- [ ] **Manual:** log a model to MLflow; it appears in the OpenSlice marketplace within the expected time; order it; choose another version; move the model to `In test`, and its CFS becomes `Obsolete`. Outcome here.
- [ ] Docs: designer guide (publisher mode), user guide, `CHANGELOG.md`.

## Verification of the whole feature

On OpenSlice 2026Q2 with this API's stack, scripted in P6 and extended in P8:

1. Order the generic CFS with a model name: the order is `COMPLETED`, the CFS shows `status.endpoint`, and `POST /invocations` with `status.inferencePayloadExample` answers.
2. Order with a name that matches nothing: the order is `FAILED`, with the reason on the resource.
3. Change the version: both containers run for a while, then only the new one; `status.endpoint` is updated on the CFS, and the service stays `ACTIVE` throughout.
4. Terminate: the container is removed (and its image, if nothing else uses it); the RFS is `TERMINATED`.
5. End date: an order ending ten minutes ahead ends by itself, and both sides agree.
6. Restart this API during a build: the order still completes. Stop the broker during a build: the report arrives once it is back.
7. `PATCH /aiModel/{id}` to `inactive` for an OpenSlice-owned model: `409`.
8. With the publisher on: a newly logged model appears as its own CFS, and ordering it works as in step 1.
9. With both flags off: `mvn clean test` and the existing verification scripts give the same results as before.

**Outcome:** not run yet.

## Risks and follow-ups

In design sections 14 and 16.

## Working rules

As in [`BUG_FIX_PLAN.md`](BUG_FIX_PLAN.md):

- One PR at a time. Tick its items here when done, with a short outcome, as the other plans do. The owner commits.
- Write the failing test first where an item says how to verify it.
- `mvn clean test` green; the test count only goes up.
- Update the listed docs in the same PR; collect client-visible changes in `CHANGELOG.md` under "Unreleased".
- Manual checks against OpenSlice (V0, P6, P8) run on a throwaway stack, bounded in time and explained before they start; their outcomes are recorded here.
- When a check contradicts the design, change the design first, then this plan.
