package org.etsi.osl.controllers.tmf915.deployment;

import org.etsi.osl.controllers.tmf915.reposervices.ResourceNotFoundException;
import org.etsi.osl.controllers.tmf915.model.AiModel;
import org.etsi.osl.controllers.tmf915.model.AiModelCreate;
import org.etsi.osl.controllers.tmf915.model.AiModelSpecification;
import org.etsi.osl.controllers.tmf915.model.AiModelUpdate;
import org.etsi.osl.controllers.tmf915.model.Characteristic;
import org.etsi.osl.controllers.tmf915.model.CharacteristicSpecification;
import org.etsi.osl.controllers.tmf915.model.CharacteristicValueSpecification;
import org.etsi.osl.controllers.tmf915.model.ServiceStateType;
import org.etsi.osl.controllers.tmf915.integrations.hub.AiModelDomainEvent;
import org.etsi.osl.controllers.tmf915.reposervices.AiModelRepositoryService;
import org.etsi.osl.controllers.tmf915.reposervices.AiModelSpecificationRepositoryService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Orchestrates AiModel CRUD with lifecycle state-change hooks.
 *
 * <p>Platform-agnostic — delegates actual deployment to {@link PlatformDeployer}
 * implementations via the {@link DeploymentScheduler}.
 *
 * <p>Lifecycle flow driven by the standard TMF 915 API:
 * <ol>
 *   <li>{@code POST /aiModel} → created in the posted state (ACTIVE, INACTIVE, TERMINATED are rejected)</li>
 *   <li>{@code POST /aiModel} with {@code state=reserved} → persists then schedules deployment</li>
 *   <li>{@code PATCH /aiModel/{id}} with {@code state=reserved} → schedules deployment</li>
 *   <li>{@code PATCH /aiModel/{id}} with {@code state=inactive} → stop container + remove image → TERMINATED</li>
 * </ol>
 *
 * <p>Deployment scheduling uses {@code startDate} and {@code endDate}:
 * <ul>
 *   <li>{@code startDate} null or in the past → deploys immediately, defaults to now</li>
 *   <li>{@code startDate} in the future → schedules deployment for that instant</li>
 *   <li>{@code endDate} null → defaults to {@code startDate + 1 day}</li>
 *   <li>{@code endDate} reached → automatic undeployment</li>
 * </ul>
 */
@Service
public class AiModelLifecycleService {

    private static final Logger log = LoggerFactory.getLogger(AiModelLifecycleService.class);

    private static final Set<ServiceStateType> FORBIDDEN_CREATE_STATES = Set.of(
            ServiceStateType.ACTIVE,
            ServiceStateType.INACTIVE,
            ServiceStateType.TERMINATED
    );

    /**
     * Characteristics only a deployer may write (see {@code MlflowModelService.updateModelAfterDeploy}).
     * Undeploy acts on {@code containerId} and {@code imageName}, so accepting them from clients
     * would let any user stop or remove arbitrary containers and images on the Docker host.
     * They are dropped from client input, with an INFO log, so that clients which read a model
     * and PATCH it back keep working.
     */
    static final Set<String> SERVER_OWNED_CHARACTERISTICS = Set.of(
            "containerId", "imageName", "hostPort", "endpoint", "deployedAt", "inferencePayloadExample");

    /**
     * States a client may request with PATCH, and the current states each may be requested from.
     * {@code active} and {@code terminated} are only ever set by the server. Requesting the
     * model's current state is a no-op, not a transition.
     */
    static final Map<ServiceStateType, Set<ServiceStateType>> CLIENT_TRANSITIONS = Map.of(
            ServiceStateType.RESERVED, Set.of(
                    ServiceStateType.FEASIBILITY_CHECKED, ServiceStateType.DESIGNED, ServiceStateType.TERMINATED),
            ServiceStateType.INACTIVE, Set.of(
                    ServiceStateType.ACTIVE, ServiceStateType.RESERVED));

    private final AiModelRepositoryService repoService;
    private final AiModelSpecificationRepositoryService specificationRepositoryService;
    private final DeploymentScheduler scheduler;
    private final List<PlatformDeployer> deployers;
    private final TransactionTemplate txTemplate;
    private final ApplicationEventPublisher eventPublisher;

    public AiModelLifecycleService(AiModelRepositoryService repoService,
                                   AiModelSpecificationRepositoryService specificationRepositoryService,
                                   DeploymentScheduler scheduler,
                                   List<PlatformDeployer> deployers,
                                   PlatformTransactionManager transactionManager,
                                   ApplicationEventPublisher eventPublisher) {
        this.repoService = repoService;
        this.specificationRepositoryService = specificationRepositoryService;
        this.scheduler = scheduler;
        this.deployers = deployers;
        this.txTemplate = new TransactionTemplate(transactionManager);
        this.eventPublisher = eventPublisher;
    }

    /**
     * Creates an AiModel in the posted state.
     * Rejects ACTIVE, INACTIVE, and TERMINATED.
     * If the posted state is RESERVED, the model is persisted and deployment is scheduled.
     */
    public AiModel createAiModel(AiModelCreate aiModelCreate) {
        ServiceStateType requestedState = aiModelCreate.getState();

        if (requestedState != null && FORBIDDEN_CREATE_STATES.contains(requestedState)) {
            log.warn("Rejected create with forbidden state: {}", requestedState);
            throw new IllegalArgumentException(
                    "Cannot create an AiModel in state " + requestedState
                            + ". Allowed states: feasibilityChecked, designed, reserved.");
        }

        aiModelCreate.setServiceCharacteristic(
                withoutServerOwnedCharacteristics(aiModelCreate.getServiceCharacteristic(), null));
        validateCharacteristics(aiModelCreate.getServiceCharacteristic());

        if (requestedState == ServiceStateType.RESERVED) {
            requireDeployable(DeploymentTargets.of(aiModelCreate.getServiceCharacteristic()));
            applyDefaultDates(aiModelCreate);
            enrichCharacteristicsFromSpecification(aiModelCreate);
        }

        if (aiModelCreate.getName() == null || aiModelCreate.getName().isBlank()) {
            AiModelSpecification spec = resolveSpecification(aiModelCreate.getAiModelSpecification());
            if (spec != null && spec.getName() != null && !spec.getName().isBlank()) {
                aiModelCreate.setName(deriveUniqueName(spec.getName(), spec.getVersion()));
            }
        }

        AiModel created = repoService.createAiModel(aiModelCreate);
        log.info("AiModel {} created in state {}", created.getId(), requestedState);
        eventPublisher.publishEvent(new AiModelDomainEvent(created, AiModelDomainEvent.EventKind.CREATE));

        if (requestedState == ServiceStateType.RESERVED) {
            log.info("AiModel {} is RESERVED – scheduling deployment", created.getId());
            AiModel scheduled = scheduler.scheduleDeploy(created);
            eventPublisher.publishEvent(new AiModelDomainEvent(scheduled, AiModelDomainEvent.EventKind.STATE_CHANGE));
            return scheduled;
        }

        return created;
    }

    /**
     * Updates an AiModel and reacts to state transitions.
     */
    public AiModel updateAiModel(String id, AiModelUpdate aiModelUpdate) {
        // Before anything else: handleDeploy copies the stored characteristics into the update.
        if (aiModelUpdate.getServiceCharacteristic() != null) {
            aiModelUpdate.setServiceCharacteristic(
                    withoutServerOwnedCharacteristics(aiModelUpdate.getServiceCharacteristic(), id));
            validateCharacteristics(aiModelUpdate.getServiceCharacteristic());
        }

        ServiceStateType requestedState = checkStateTransition(id, aiModelUpdate);
        log.info("Updating AiModel {} (requestedState={})", id, requestedState);

        if (requestedState == ServiceStateType.RESERVED) {
            // Characteristics merge by name on PATCH: the stored target applies unless this request sets one.
            requireDeployable(DeploymentTargets.requested(aiModelUpdate.getServiceCharacteristic())
                    .orElseGet(() -> {
                        AiModel stored = repoService.findAiModelById(id);
                        return stored != null ? DeploymentTargets.of(stored) : DeploymentTargets.DOCKER;
                    }));
            AiModel deployed = handleDeploy(id, aiModelUpdate);
            eventPublisher.publishEvent(new AiModelDomainEvent(deployed, AiModelDomainEvent.EventKind.STATE_CHANGE));
            return deployed;
        }

        if (requestedState == ServiceStateType.INACTIVE) {
            AiModel undeployed = handleUndeploy(id, aiModelUpdate);
            eventPublisher.publishEvent(new AiModelDomainEvent(undeployed, AiModelDomainEvent.EventKind.STATE_CHANGE));
            return undeployed;
        }

        AiModel updated = repoService.updateAiModel(id, aiModelUpdate);
        eventPublisher.publishEvent(new AiModelDomainEvent(updated, AiModelDomainEvent.EventKind.ATTRIBUTE_VALUE_CHANGE));
        return updated;
    }

    /**
     * Validates the requested state change against {@link #CLIENT_TRANSITIONS}.
     *
     * @return the state change to act on, or null when there is none (no state in the request,
     *         or the model's current state, which is then removed from the update)
     * @throws IllegalArgumentException for a transition clients may not request ({@code 400})
     */
    private ServiceStateType checkStateTransition(String id, AiModelUpdate aiModelUpdate) {
        ServiceStateType requested = aiModelUpdate.getState();
        if (requested == null) {
            return null;
        }
        AiModel current = repoService.findAiModelById(id);
        if (current == null) {
            throw new ResourceNotFoundException("No AiModel with ID: " + id);
        }
        ServiceStateType currentState = current.getState();
        if (requested == currentState) {
            aiModelUpdate.setState(null);
            return null;
        }
        Set<ServiceStateType> allowedFrom = CLIENT_TRANSITIONS.get(requested);
        if (allowedFrom == null || !allowedFrom.contains(currentState)) {
            log.warn("Rejected state change of AiModel {} from {} to {}", id, currentState, requested);
            throw new IllegalArgumentException("Cannot change the state of AiModel " + id + " from "
                    + currentState + " to " + requested + ". Clients may request reserved (from "
                    + "feasibilityChecked, designed or terminated) and inactive (from active or reserved); "
                    + "to redeploy an active model, set it to inactive first.");
        }
        return requested;
    }

    /** Returns the client's characteristics without {@link #SERVER_OWNED_CHARACTERISTICS}. */
    private static List<Characteristic> withoutServerOwnedCharacteristics(List<Characteristic> characteristics,
                                                                           String aiModelId) {
        if (characteristics == null) {
            return new ArrayList<>();
        }
        List<Characteristic> kept = new ArrayList<>(characteristics.size());
        List<String> dropped = new ArrayList<>();
        for (Characteristic c : characteristics) {
            if (c != null && c.getName() != null && SERVER_OWNED_CHARACTERISTICS.contains(c.getName())) {
                dropped.add(c.getName());
            } else {
                kept.add(c);
            }
        }
        if (!dropped.isEmpty()) {
            log.info("Ignoring server-owned characteristics {} in client request{}", dropped,
                    aiModelId != null ? " for AiModel " + aiModelId : "");
        }
        return kept;
    }

    private void validateCharacteristics(List<Characteristic> characteristics) {
        DeploymentTargets.requested(characteristics).ifPresent(target -> {
            Set<String> known = knownDeploymentTargets();
            if (!known.contains(target)) {
                throw new IllegalArgumentException(DeploymentTargets.CHARACTERISTIC + " '" + target
                        + "' is not available on this server. Available: " + String.join(", ", known) + ".");
            }
        });
        for (PlatformDeployer deployer : deployers) {
            deployer.validateCharacteristics(characteristics);
        }
    }

    /** {@value DeploymentTargets#DOCKER}, {@value DeploymentTargets#EXTERNAL}, and every deployer's target. */
    private Set<String> knownDeploymentTargets() {
        Set<String> known = new java.util.TreeSet<>(Set.of(DeploymentTargets.DOCKER, DeploymentTargets.EXTERNAL));
        for (PlatformDeployer deployer : deployers) {
            String target = deployer.deploymentTarget();
            if (target != null && !target.isBlank()) {
                known.add(target.strip().toLowerCase(java.util.Locale.ROOT));
            }
        }
        return known;
    }

    /**
     * Rejects deploying a model recorded as served elsewhere ({@value DeploymentTargets#EXTERNAL}):
     * no deployer would act, and it would stay {@code reserved} for good.
     */
    private static void requireDeployable(String target) {
        if (DeploymentTargets.EXTERNAL.equals(target)) {
            throw new IllegalArgumentException(DeploymentTargets.CHARACTERISTIC + " '" + DeploymentTargets.EXTERNAL
                    + "' marks a model served elsewhere; it cannot be deployed here (state reserved). "
                    + "Remove the characteristic, or set it to " + DeploymentTargets.DOCKER + ", to deploy it.");
        }
    }

    // ── Deploy: RESERVED → schedule build + start container → ACTIVE ────

    private AiModel handleDeploy(String id, AiModelUpdate aiModelUpdate) {
        applyDefaultDates(aiModelUpdate);
        enrichCharacteristicsFromSpecification(id, aiModelUpdate);
        AiModel aiModel = repoService.updateAiModel(id, aiModelUpdate);
        log.info("AiModel {} set to RESERVED – scheduling deployment (startDate={}, endDate={})",
                id, aiModel.getStartDate(), aiModel.getEndDate());
        return scheduler.scheduleDeploy(aiModel);
    }

    // ── Undeploy: INACTIVE → stop container + remove image → TERMINATED ─

    private AiModel handleUndeploy(String id, AiModelUpdate aiModelUpdate) {
        log.info("AiModel {} set to INACTIVE – undeploying", id);
        scheduler.cancelScheduled(id);

        txTemplate.executeWithoutResult(status -> {
            AiModel aiModel = repoService.findAiModelById(id);
            if (aiModel == null) {
                throw new ResourceNotFoundException("No AiModel with ID: " + id);
            }

            PlatformDeployer deployer = findDeployer(aiModel);
            if (deployer != null) {
                deployer.undeploy(aiModel);
            } else {
                log.warn("No deployer supports AiModel {} – skipping platform-specific cleanup", id);
            }
        });

        log.info("AiModel {} undeployed and set to TERMINATED", id);
        return repoService.updateAiModelState(id, ServiceStateType.TERMINATED);
    }

    // ── Delegated read/delete operations ────────────────────────────────

    public List<AiModel> findAllAiModels() {
        return repoService.findAllAiModels();
    }

    public AiModel findAiModelById(String id) {
        return repoService.findAiModelById(id);
    }

    public void deleteAiModel(String id) {
        log.info("Deleting AiModel {}", id);
        
        AiModel existing = repoService.findAiModelById(id);
        if (existing != null) {
            PlatformDeployer deployer = findDeployer(existing);
            if (deployer != null) {
                log.info("Undeploying platform resources for AiModel {}", id);
                deployer.undeploy(existing);
            }
        }
        
        scheduler.cancelScheduled(id);
        repoService.deleteAiModel(id);
        if (existing != null) {
            eventPublisher.publishEvent(new AiModelDomainEvent(existing, AiModelDomainEvent.EventKind.DELETE));
        }
    }

    // ── Helpers ──────────────────────────────────────────────────────────

    private void applyDefaultDates(AiModelCreate dto) {
        OffsetDateTime now = OffsetDateTime.now();
        if (dto.getStartDate() == null) {
            dto.setStartDate(now);
        }
        if (dto.getEndDate() == null) {
            dto.setEndDate(dto.getStartDate().plus(1, ChronoUnit.DAYS));
        }
    }

    private void applyDefaultDates(AiModelUpdate dto) {
        OffsetDateTime now = OffsetDateTime.now();
        if (dto.getStartDate() == null) {
            dto.setStartDate(now);
        }
        if (dto.getEndDate() == null) {
            dto.setEndDate(dto.getStartDate().plus(1, ChronoUnit.DAYS));
        }
    }

    private PlatformDeployer findDeployer(AiModel model) {
        return deployers.stream()
                .filter(d -> d.supports(model))
                .findFirst()
                .orElse(null);
    }

    private void enrichCharacteristicsFromSpecification(AiModelCreate dto) {
        AiModelSpecification specification = resolveSpecification(dto.getAiModelSpecification());
        if (specification == null) {
            return;
        }

        List<Characteristic> characteristics = dto.getServiceCharacteristic();
        if (characteristics == null) {
            characteristics = new ArrayList<>();
            dto.setServiceCharacteristic(characteristics);
        }

        applySpecDerivedCharacteristics(characteristics, specification);

        // If platform is mlflow, inject a software ref with id mlflow if missing
        Characteristic platformChar = findCharacteristic(characteristics, "platform");
        if (platformChar != null && "mlflow".equalsIgnoreCase(platformChar.getValue() != null ? platformChar.getValue().toString() : "")) {
            if (dto.getSoftware() == null) {
                dto.setSoftware(new ArrayList<>());
            }
            if (dto.getSoftware().isEmpty() || dto.getSoftware().stream().allMatch(s -> s.getId() == null || s.getId().isEmpty())) {
                if (dto.getSoftware().isEmpty()) {
                    dto.addSoftwareItem(new org.etsi.osl.controllers.tmf915.model.SoftwareRef("mlflow"));
                } else {
                    dto.getSoftware().get(0).setId("mlflow");
                }
            }
        }
    }

    private void enrichCharacteristicsFromSpecification(String id, AiModelUpdate dto) {
        AiModel existing = repoService.findAiModelById(id);
        AiModelSpecification specification = resolveSpecification(
                dto.getAiModelSpecification() != null
                        ? dto.getAiModelSpecification()
                        : existing != null ? existing.getAiModelSpecification() : null
        );

        if (specification == null) {
            return;
        }

        List<Characteristic> characteristics = dto.getServiceCharacteristic();
        if (characteristics == null) {
            characteristics = existing != null && existing.getServiceCharacteristic() != null
                    ? new ArrayList<>(existing.getServiceCharacteristic())
                    : new ArrayList<>();
            dto.setServiceCharacteristic(characteristics);
        }

        applySpecDerivedCharacteristics(characteristics, specification);

        // If platform is mlflow, inject a software ref with id mlflow if missing
        Characteristic platformChar = findCharacteristic(characteristics, "platform");
        if (platformChar != null && "mlflow".equalsIgnoreCase(platformChar.getValue() != null ? platformChar.getValue().toString() : "")) {
            if (dto.getSoftware() == null) {
                dto.setSoftware(new ArrayList<>());
            }
            if (dto.getSoftware().isEmpty() || dto.getSoftware().stream().allMatch(s -> s.getId() == null || s.getId().isEmpty())) {
                if (dto.getSoftware().isEmpty()) {
                    dto.addSoftwareItem(new org.etsi.osl.controllers.tmf915.model.SoftwareRef("mlflow"));
                } else {
                    dto.getSoftware().get(0).setId("mlflow");
                }
            }
        }
    }

    private AiModelSpecification resolveSpecification(AiModelSpecification reference) {
        if (reference == null) {
            return null;
        }

        String specId = reference.getId();
        if (specId == null || specId.isBlank()) {
            return reference;
        }

        AiModelSpecification hydrated = specificationRepositoryService.findAiModelSpecificationById(specId);
        return hydrated != null ? hydrated : reference;
    }

    private void applySpecDerivedCharacteristics(List<Characteristic> characteristics,
                                                 AiModelSpecification specification) {
        String mlflowModelId = resolveMlflowModelIdFromSpecification(specification);
        if (mlflowModelId != null && findCharacteristic(characteristics, "mlflowModelId") == null) {
            characteristics.add(createCharacteristic("mlflowModelId", mlflowModelId, "string"));
        }

        String deploymentUri = resolveDeploymentUriFromSpecification(specification);
        if (deploymentUri != null && findCharacteristic(characteristics, "deploymentUri") == null) {
            characteristics.add(createCharacteristic("deploymentUri", deploymentUri, "string"));
        }
    }

    private String resolveMlflowModelIdFromSpecification(AiModelSpecification specification) {
        String fromSpecs = findSpecCharacteristicValue(specification,
                "mlflowModelId", "loggedModelId", "modelId");
        if (fromSpecs != null) {
            return fromSpecs;
        }

        String version = specification.getVersion();
        if (version != null && version.startsWith("m-")) {
            return version;
        }

        Object deploymentRecord = specification.getDeploymentRecord();
        if (deploymentRecord instanceof Map<?, ?> map) {
            Object modelId = map.get("mlflowModelId");
            if (modelId == null) {
                modelId = map.get("modelId");
            }
            if (modelId != null) {
                String value = modelId.toString().trim();
                if (!value.isEmpty()) {
                    return value;
                }
            }
        }

        return null;
    }

    private String resolveDeploymentUriFromSpecification(AiModelSpecification specification) {
        String fromSpecs = findSpecCharacteristicValue(specification,
                "deploymentUri", "deploymentUrl", "endpoint");
        if (fromSpecs != null) {
            return fromSpecs;
        }

        Object deploymentRecord = specification.getDeploymentRecord();
        if (deploymentRecord instanceof String s) {
            String value = s.trim();
            return value.isEmpty() ? null : value;
        }

        if (deploymentRecord instanceof Map<?, ?> map) {
            Object uri = map.get("deploymentUri");
            if (uri == null) {
                uri = map.get("deploymentUrl");
            }
            if (uri == null) {
                uri = map.get("url");
            }
            if (uri == null) {
                uri = map.get("endpoint");
            }
            if (uri != null) {
                String value = uri.toString().trim();
                if (!value.isEmpty()) {
                    return value;
                }
            }
        }

        return null;
    }

    private String findSpecCharacteristicValue(AiModelSpecification specification, String... names) {
        if (specification.getSpecCharacteristic() == null) {
            return null;
        }

        for (CharacteristicSpecification characteristic : specification.getSpecCharacteristic()) {
            if (characteristic == null || characteristic.getName() == null) {
                continue;
            }

            for (String name : names) {
                if (name.equalsIgnoreCase(characteristic.getName())) {
                    String directValue = firstCharacteristicValue(characteristic);
                    if (directValue != null) {
                        return directValue;
                    }
                }
            }
        }

        return null;
    }

    private String firstCharacteristicValue(CharacteristicSpecification characteristicSpecification) {
        if (characteristicSpecification.getCharacteristicValueSpecification() == null) {
            return null;
        }

        for (CharacteristicValueSpecification valueSpec : characteristicSpecification.getCharacteristicValueSpecification()) {
            if (valueSpec != null && valueSpec.getValue() != null) {
                String value = valueSpec.getValue().toString().trim();
                if (!value.isEmpty()) {
                    return value;
                }
            }
        }
        return null;
    }

    private Characteristic findCharacteristic(List<Characteristic> characteristics, String name) {
        for (Characteristic characteristic : characteristics) {
            if (characteristic != null && name.equals(characteristic.getName())) {
                return characteristic;
            }
        }
        return null;
    }

    private Characteristic createCharacteristic(String name, String value, String valueType) {
        Characteristic characteristic = new Characteristic();
        characteristic.setName(name);
        characteristic.setValue(value);
        characteristic.setValueType(valueType);
        return characteristic;
    }

    private String deriveUniqueName(String specName, String specVersion) {
        String base = specVersion != null && !specVersion.isBlank()
                ? specName + "-v-" + specVersion
                : specName;
        long n = repoService.countByNamePrefix(base + "-") + 1;
        // The count alone repeats names: with "-1" and "-2", deleting "-1" makes the count point
        // at "-2" again. Skip numbers that are taken.
        while (repoService.existsByName(base + "-" + n)) {
            n++;
        }
        return base + "-" + n;
    }
}
