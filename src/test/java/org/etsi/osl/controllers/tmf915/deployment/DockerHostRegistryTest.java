package org.etsi.osl.controllers.tmf915.deployment;

import org.etsi.osl.controllers.tmf915.model.AllowedDockerHost;
import org.etsi.osl.controllers.tmf915.repo.AllowedDockerHostRepository;
import org.etsi.osl.controllers.tmf915.reposervices.ConflictException;
import org.etsi.osl.controllers.tmf915.reposervices.ResourceNotFoundException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.DataIntegrityViolationException;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Docker hosts clients may deploy to: from configuration, and added at runtime by administrators. */
class DockerHostRegistryTest {

    private final AllowedDockerHostRepository repository = mock(AllowedDockerHostRepository.class);

    private DockerHostRegistry registry(String defaultHost, String configured) {
        when(repository.save(any())).thenAnswer(inv -> inv.getArgument(0));
        return new DockerHostRegistry(repository, defaultHost, configured);
    }

    private static AllowedDockerHost stored(String id, String host) {
        AllowedDockerHost h = new AllowedDockerHost(id, host, "GPU node", "alice", Instant.parse("2026-12-01T10:00:00Z"));
        return h;
    }

    @Test
    void parseConfigured_defaultHostFirst_thenTheList() {
        assertEquals(List.of("unix:///var/run/docker.sock", "tcp://10.0.0.5:2375", "tcp://10.0.0.6:2375"),
                List.copyOf(DockerHostRegistry.parseConfigured("unix:///var/run/docker.sock",
                        " tcp://10.0.0.5:2375 , tcp://10.0.0.6:2375,,")));
        assertEquals(Set.of(), DockerHostRegistry.parseConfigured("", ""));
        assertEquals(Set.of(), DockerHostRegistry.parseConfigured(null, null));
    }

    @Test
    void absentHost_isAllowed_itMeansTheDefault() {
        DockerHostRegistry registry = registry("", "");
        assertTrue(registry.isAllowed(null));
        assertTrue(registry.isAllowed("  "));
    }

    @Test
    void configuredHosts_areAllowed_withoutAskingTheDatabase() {
        DockerHostRegistry registry = registry("tcp://10.0.0.1:2375", "tcp://10.0.0.5:2375");
        assertTrue(registry.isAllowed("tcp://10.0.0.1:2375"));
        assertTrue(registry.isAllowed(" tcp://10.0.0.5:2375 "));
        verify(repository, never()).existsByHost(anyString());
    }

    @Test
    void hostAddedAtRuntime_isAllowed() {
        DockerHostRegistry registry = registry("", "tcp://10.0.0.5:2375");
        when(repository.existsByHost("tcp://10.0.0.7:2375")).thenReturn(true);

        assertTrue(registry.isAllowed("tcp://10.0.0.7:2375"));
        assertTrue(registry.isAllowed(" tcp://10.0.0.7:2375"));
        assertFalse(registry.isAllowed("tcp://10.0.0.8:2375"));
    }

    /** mlflow.docker.allow-any-host=true: the check is off, for trusted networks. */
    @Test
    void allowAnyHost_acceptsEveryHost_withoutAskingTheDatabase() {
        DockerHostRegistry registry = new DockerHostRegistry(repository, "", "", true);

        assertTrue(registry.isAllowed("tcp://10.0.0.8:2375"));
        assertTrue(registry.isAllowed("ssh://anyone@anywhere"));
        verify(repository, never()).existsByHost(anyString());
    }

    @Test
    void allowAnyHost_isOffByDefault() {
        assertFalse(registry("", "").isAllowed("tcp://10.0.0.8:2375"));
    }

    @Test
    void allowAnyHost_isShownInTheList_soAdministratorsSeeTheCheckIsOff() {
        DockerHostRegistry registry = new DockerHostRegistry(repository, "", "", true);
        when(repository.findAllByOrderByAddedAtAsc()).thenReturn(List.of());

        List<DockerHostEntry> entries = registry.list();

        assertEquals(2, entries.size());
        assertEquals("*", entries.get(1).host());
        assertEquals("config", entries.get(1).source());
        assertTrue(entries.get(1).description().contains("mlflow.docker.allow-any-host"), entries.get(1).description());
    }

    @Test
    void list_namesWhereEachHostComesFrom() {
        DockerHostRegistry registry = registry("unix:///var/run/docker.sock", "tcp://10.0.0.5:2375");
        when(repository.findAllByOrderByAddedAtAsc()).thenReturn(List.of(stored("h-1", "tcp://10.0.0.7:2375")));

        List<DockerHostEntry> entries = registry.list();

        assertEquals(3, entries.size());
        assertEquals(new DockerHostEntry(null, "unix:///var/run/docker.sock", null, "default", null, null), entries.get(0));
        assertEquals(new DockerHostEntry(null, "tcp://10.0.0.5:2375", null, "config", null, null), entries.get(1));
        assertEquals(new DockerHostEntry("h-1", "tcp://10.0.0.7:2375", "GPU node", "api", "alice",
                "2026-12-01T10:00:00Z"), entries.get(2));
    }

    @Test
    void list_withNoDefaultHost_saysTheLocalSocketIsTheDefault() {
        DockerHostRegistry registry = registry("", "");
        when(repository.findAllByOrderByAddedAtAsc()).thenReturn(List.of());

        List<DockerHostEntry> entries = registry.list();

        assertEquals(1, entries.size());
        assertNull(entries.get(0).host(), "no mlflow.docker.host: the local Docker socket");
        assertEquals("default", entries.get(0).source());
    }

    @ParameterizedTest
    @ValueSource(strings = {"tcp://10.0.0.7:2375", "tcp://gpu-node-1.lab.example.org:2376", "ssh://deploy@10.0.0.7",
            "ssh://deploy@gpu-node:2222", "unix:///run/user/1000/docker.sock"})
    void add_acceptsDockerHostUris(String host) {
        DockerHostRegistry registry = registry("", "");

        DockerHostEntry added = registry.add(" " + host + " ", "  GPU node ", "alice");

        ArgumentCaptor<AllowedDockerHost> saved = ArgumentCaptor.forClass(AllowedDockerHost.class);
        verify(repository).save(saved.capture());
        assertEquals(host, saved.getValue().getHost());
        assertEquals("GPU node", saved.getValue().getDescription());
        assertEquals("alice", saved.getValue().getAddedBy());
        assertNotNull(saved.getValue().getAddedAt());
        assertNotNull(saved.getValue().getId());
        assertEquals(host, added.host());
        assertEquals("api", added.source());
        assertEquals(saved.getValue().getId(), added.id());
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "   ", "10.0.0.7:2375", "http://10.0.0.7:2375", "tcp://", "tcp://10.0.0.7:2375;rm -rf /",
            "tcp://10.0.0.7:2375 tcp://x", "tcp://$(hostname):2375", "unix://relative.sock", "ssh://user@host/path?x=1"})
    void add_rejectsWhatIsNotADockerHostUri(String host) {
        DockerHostRegistry registry = registry("", "");

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> registry.add(host, null, "alice"));

        assertTrue(ex.getMessage().contains("tcp://"), ex.getMessage());
        verify(repository, never()).save(any());
    }

    @Test
    void add_rejectsNullAndOverlongValues() {
        DockerHostRegistry registry = registry("", "");
        assertThrows(IllegalArgumentException.class, () -> registry.add(null, null, "alice"));
        assertThrows(IllegalArgumentException.class, () -> registry.add("tcp://" + "a".repeat(250) + ":2375", null, "alice"));
        assertThrows(IllegalArgumentException.class, () -> registry.add("tcp://10.0.0.7:2375", "d".repeat(501), "alice"));
        verify(repository, never()).save(any());
    }

    @Test
    void add_hostAlreadyAllowed_isAConflict() {
        DockerHostRegistry registry = registry("tcp://10.0.0.1:2375", "tcp://10.0.0.5:2375");
        when(repository.existsByHost("tcp://10.0.0.7:2375")).thenReturn(true);

        assertTrue(assertThrows(ConflictException.class, () -> registry.add("tcp://10.0.0.1:2375", null, "alice"))
                .getMessage().contains("mlflow.docker.host"));
        assertTrue(assertThrows(ConflictException.class, () -> registry.add("tcp://10.0.0.5:2375", null, "alice"))
                .getMessage().contains("mlflow.docker.allowed-hosts"));
        assertThrows(ConflictException.class, () -> registry.add("tcp://10.0.0.7:2375", null, "alice"));
        verify(repository, never()).save(any());
    }

    /** Two administrators adding the same host at once: the unique constraint decides. */
    @Test
    void add_concurrentDuplicate_isAConflict() {
        DockerHostRegistry registry = new DockerHostRegistry(repository, "", "");
        when(repository.save(any())).thenThrow(new DataIntegrityViolationException("unique"));

        assertThrows(ConflictException.class, () -> registry.add("tcp://10.0.0.7:2375", null, "alice"));
    }

    @Test
    void remove_deletesTheStoredHost() {
        DockerHostRegistry registry = registry("", "");
        AllowedDockerHost host = stored("h-1", "tcp://10.0.0.7:2375");
        when(repository.findById("h-1")).thenReturn(Optional.of(host));

        DockerHostEntry removed = registry.remove("h-1", "bob");

        verify(repository).delete(host);
        assertEquals("tcp://10.0.0.7:2375", removed.host());
    }

    @Test
    void remove_unknownId_isNotFound() {
        DockerHostRegistry registry = registry("", "");
        when(repository.findById("nope")).thenReturn(Optional.empty());

        ResourceNotFoundException ex = assertThrows(ResourceNotFoundException.class, () -> registry.remove("nope", "bob"));

        assertTrue(ex.getMessage().contains("configuration"), "hosts from configuration have no id: " + ex.getMessage());
        verify(repository, never()).delete(any());
    }
}
