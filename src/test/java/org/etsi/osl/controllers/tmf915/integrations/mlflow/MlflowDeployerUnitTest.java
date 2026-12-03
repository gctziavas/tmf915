package org.etsi.osl.controllers.tmf915.integrations.mlflow;

import org.etsi.osl.controllers.tmf915.deployment.DockerHostRegistry;
import org.etsi.osl.controllers.tmf915.model.AiModel;
import org.etsi.osl.controllers.tmf915.model.Characteristic;
import org.etsi.osl.controllers.tmf915.repo.AllowedDockerHostRepository;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** The dockerHost allow-list (handoff 5.1, step 4). */
class MlflowDeployerUnitTest {

    private final MlflowModelService modelService = mock(MlflowModelService.class);
    private final MlflowDeploymentService deploymentService = mock(MlflowDeploymentService.class);
    private final AllowedDockerHostRepository addedHosts = mock(AllowedDockerHostRepository.class);

    private MlflowDeployer deployer(String defaultHost, String allowedHosts) {
        when(deploymentService.getDockerHost()).thenReturn(defaultHost);
        return new MlflowDeployer(modelService, deploymentService,
                new DockerHostRegistry(addedHosts, defaultHost, allowedHosts));
    }

    private static Characteristic characteristic(String name, String value) {
        Characteristic c = new Characteristic();
        c.setName(name);
        c.setValue(value);
        return c;
    }

    private static AiModel model(Characteristic... characteristics) {
        AiModel model = new AiModel();
        model.setServiceCharacteristic(new java.util.ArrayList<>(List.of(characteristics)));
        return model;
    }

    @Test
    void supports_mlflowModelsServedOnDocker_only() {
        MlflowDeployer d = deployer("", "");
        Characteristic mlflow = characteristic("platform", "mlflow");
        assertTrue(d.supports(model(mlflow)), "no deploymentTarget: docker, as before");
        assertTrue(d.supports(model(mlflow, characteristic("deploymentTarget", "docker"))));
        assertTrue(d.supports(model(mlflow, characteristic("deploymentTarget", "DOCKER"))), "written by earlier versions");
        assertTrue(d.supports(model(mlflow, characteristic("deploymentTarget", " "))));
        assertFalse(d.supports(model(mlflow, characteristic("deploymentTarget", "kserve"))));
        assertFalse(d.supports(model(mlflow, characteristic("deploymentTarget", "EXTERNAL"))), "served elsewhere");
        assertFalse(d.supports(model(characteristic("deploymentTarget", "docker"))), "no platform");
        assertEquals("docker", d.deploymentTarget());
    }

    @Test
    void allowList_isTheDefaultHostPlusConfiguredHosts() {
        MlflowDeployer deployer = deployer("unix:///var/run/docker.sock", " tcp://10.0.0.5:2375 , tcp://10.0.0.6:2375,,");
        assertTrue(deployer.isAllowedDockerHost("unix:///var/run/docker.sock"));
        assertTrue(deployer.isAllowedDockerHost("tcp://10.0.0.6:2375"));
        assertFalse(deployer.isAllowedDockerHost("tcp://10.0.0.7:2375"));
    }

    /** Hosts an administrator adds with POST /admin/dockerHost count at once, without a restart. */
    @Test
    void hostAddedAtRuntime_isAccepted_onCreateAndOnDeploy() throws Exception {
        MlflowDeployer deployer = deployer("", "");
        Characteristic host = characteristic("dockerHost", "tcp://10.0.0.7:2375");
        assertThrows(IllegalArgumentException.class, () -> deployer.validateCharacteristics(List.of(host)));

        when(addedHosts.existsByHost("tcp://10.0.0.7:2375")).thenReturn(true);

        assertDoesNotThrow(() -> deployer.validateCharacteristics(List.of(host)));
        AiModel model = model(characteristic("platform", "mlflow"), characteristic("mlflowModelId", "m-123"), host);
        model.setId("m1");
        deployer.deploy(model);
        verify(modelService).buildAndDeployFromLoggedModel(any(), eq("m-123"), any(), eq("tcp://10.0.0.7:2375"));
    }

    @Test
    void absentOrEmptyDockerHost_isAlwaysAllowed() {
        MlflowDeployer deployer = deployer("", "");
        assertTrue(deployer.isAllowedDockerHost(null));
        assertTrue(deployer.isAllowedDockerHost(""));
        assertTrue(deployer.isAllowedDockerHost("   "));
    }

    @Test
    void defaultHost_isAllowedWithoutConfiguration() {
        MlflowDeployer deployer = deployer("unix:///var/run/docker.sock", "");
        assertTrue(deployer.isAllowedDockerHost("unix:///var/run/docker.sock"));
        assertFalse(deployer.isAllowedDockerHost("tcp://attacker.example:2375"));
    }

    @Test
    void configuredHost_isAllowed_othersAreNot() {
        MlflowDeployer deployer = deployer("", "tcp://10.0.0.5:2375");
        assertTrue(deployer.isAllowedDockerHost("tcp://10.0.0.5:2375"));
        assertTrue(deployer.isAllowedDockerHost(" tcp://10.0.0.5:2375 "));
        assertFalse(deployer.isAllowedDockerHost("tcp://10.0.0.6:2375"));
        assertFalse(deployer.isAllowedDockerHost("ssh://user@10.0.0.5"));
    }

    @Test
    void validateCharacteristics_rejectsDisallowedDockerHost_only() {
        MlflowDeployer deployer = deployer("", "tcp://10.0.0.5:2375");
        assertDoesNotThrow(() -> deployer.validateCharacteristics(List.of(
                characteristic("platform", "mlflow"), characteristic("dockerHost", "tcp://10.0.0.5:2375"))));
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> deployer.validateCharacteristics(List.of(characteristic("dockerHost", "tcp://evil:2375"))));
        assertTrue(ex.getMessage().contains("mlflow.docker.allowed-hosts"), ex.getMessage());
    }

    @Test
    void deploy_refusesStoredDisallowedDockerHost() throws Exception {
        // Rows stored before the allow-list existed are checked again at deploy time.
        MlflowDeployer deployer = deployer("", "");
        AiModel model = new AiModel();
        model.setId("m1");
        model.addServiceCharacteristicItem(characteristic("platform", "mlflow"));
        model.addServiceCharacteristicItem(characteristic("mlflowModelId", "m-123"));
        model.addServiceCharacteristicItem(characteristic("dockerHost", "tcp://evil:2375"));

        assertThrows(IOException.class, () -> deployer.deploy(model));
        verify(modelService, never()).buildAndDeployFromLoggedModel(any(), any(), any(), any());
    }

    // ── undeploy safeguards (5.1 step 2, 5.10, 5.13 step 2) ──────────────

    private AiModel deployedModel() {
        AiModel model = new AiModel();
        model.setId("model-1");
        model.setName("fraud");
        model.addServiceCharacteristicItem(characteristic("platform", "mlflow"));
        model.addServiceCharacteristicItem(characteristic("containerId", "c-1"));
        model.addServiceCharacteristicItem(characteristic("imageName", "m-8a1e"));
        model.addServiceCharacteristicItem(characteristic("hostPort", "3000"));
        model.addServiceCharacteristicItem(characteristic("endpoint", "http://localhost:3000/invocations"));
        return model;
    }

    private void ownership(MlflowDeploymentService.ContainerOwnership result) {
        when(deploymentService.checkOwnership(eq("c-1"), eq("model-1"), any(), any())).thenReturn(result);
    }

    private static List<String> names(AiModel model) {
        return model.getServiceCharacteristic().stream().map(Characteristic::getName).toList();
    }

    @Test
    void undeploy_doesNotStopAContainerOfSomethingElse() {
        // A row written before input filtering could hold containerId=<mysql container>.
        MlflowDeployer deployer = deployer("", "");
        ownership(MlflowDeploymentService.ContainerOwnership.NOT_OWNED);
        AiModel model = deployedModel();

        deployer.undeploy(model);

        verify(deploymentService, never()).stopContainer(anyString(), anyBoolean(), any());
        assertFalse(names(model).contains("containerId"));
        assertFalse(names(model).contains("endpoint"));
    }

    @Test
    void undeploy_stopsOwnedAndLegacyContainers() {
        for (MlflowDeploymentService.ContainerOwnership o : List.of(
                MlflowDeploymentService.ContainerOwnership.OWNED,
                MlflowDeploymentService.ContainerOwnership.LEGACY_NAME_MATCH)) {
            org.mockito.Mockito.clearInvocations(deploymentService);
            MlflowDeployer deployer = deployer("", "");
            ownership(o);

            deployer.undeploy(deployedModel());

            verify(deploymentService).stopContainer("c-1", true, "");
        }
    }

    @Test
    void undeploy_keepsAnImageAnotherModelNeeds() {
        MlflowDeployer deployer = deployer("", "");
        ownership(MlflowDeploymentService.ContainerOwnership.OWNED);
        when(modelService.isImageNeededByAnotherModel(eq("m-8a1e"), any())).thenReturn(true);

        deployer.undeploy(deployedModel());

        verify(deploymentService, never()).removeImage(anyString(), any());
    }

    @Test
    void undeploy_removesAnImageNobodyElseNeeds() {
        MlflowDeployer deployer = deployer("", "");
        ownership(MlflowDeploymentService.ContainerOwnership.OWNED);
        when(modelService.isImageNeededByAnotherModel(eq("m-8a1e"), any())).thenReturn(false);

        deployer.undeploy(deployedModel());

        verify(deploymentService).removeImage("m-8a1e", "");
    }

    // ── 5.12: client-safe failure reasons ───────────────────────────────

    @Test
    void publicReason_classifiesKnownFailures() {
        assertEquals("Image build failed: model files not found", MlflowDeployer.publicReason(
                new IOException("Image build failed: Build failed (exit 1): S3 object not found at s3://bucket/x")));
        assertEquals("Image build timed out", MlflowDeployer.publicReason(
                new IOException("Image build failed: Build failed: Build timed out after 10 minutes")));
        assertEquals("Image build failed", MlflowDeployer.publicReason(
                new IOException("Image build failed: Build failed (exit 1): pip resolution error")));
        assertEquals("No free host port in the configured range", MlflowDeployer.publicReason(
                new IOException("Container failed to start: Bind for 0.0.0.0:7000 failed: port is already allocated")));
        assertEquals("Container failed to start", MlflowDeployer.publicReason(
                new IOException("Container failed to start: Unable to find image")));
        assertEquals("Docker host not allowed", MlflowDeployer.publicReason(
                new IOException("dockerHost 'tcp://x:2375' is not in mlflow.docker.allowed-hosts")));
        assertEquals("MLflow model not found", MlflowDeployer.publicReason(
                new IOException("Logged model not found: m-123")));
        assertEquals("Deployment failed", MlflowDeployer.publicReason(new RuntimeException("anything else")));
        assertEquals("Deployment failed", MlflowDeployer.publicReason(new RuntimeException()));
    }

    @Test
    void deploy_wrapsFailuresWithTheirPublicReason() {
        MlflowDeployer deployer = deployer("", "");
        AiModel model = new AiModel();
        model.setId("m1");
        model.addServiceCharacteristicItem(characteristic("platform", "mlflow"));
        model.addServiceCharacteristicItem(characteristic("dockerHost", "tcp://evil:2375"));

        org.etsi.osl.controllers.tmf915.deployment.DeploymentException ex = assertThrows(
                org.etsi.osl.controllers.tmf915.deployment.DeploymentException.class, () -> deployer.deploy(model));
        assertEquals("Docker host not allowed", ex.getPublicReason());
    }
}
