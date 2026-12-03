package org.etsi.osl.controllers.tmf915.artifacts;

import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.http.AbortableInputStream;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Request;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Response;
import software.amazon.awssdk.services.s3.model.S3Exception;
import software.amazon.awssdk.services.s3.model.S3Object;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** {@link S3ArtifactStore} against a fake S3 client. */
class S3ArtifactStoreTest {

    private static final URI LOCATION = URI.create("s3://mlflow/1/models/m-1/artifacts");
    private static final String PREFIX = "1/models/m-1/artifacts/";

    private final S3Client s3 = mock(S3Client.class);
    private final S3ArtifactStore store = new S3ArtifactStore(s3);

    private static S3Object object(String key, long size) {
        return S3Object.builder().key(key).size(size).build();
    }

    private void objects(List<S3Object> objects) {
        when(s3.listObjectsV2(any(ListObjectsV2Request.class)))
                .thenReturn(ListObjectsV2Response.builder().contents(objects).isTruncated(false).build());
    }

    @Test
    void supportsS3Only() {
        assertTrue(store.supports(LOCATION));
        assertTrue(store.supports(URI.create("S3://mlflow/x")));
        assertFalse(store.supports(URI.create("https://mlflow/x")));
        assertFalse(store.supports(URI.create("oci://registry/x")));
    }

    @Test
    void listsObjectsUnderThePrefix_relativeToIt() throws IOException {
        objects(List.of(
                object(PREFIX + "MLmodel", 120),
                object(PREFIX + "model/", 0),
                object(PREFIX + "model/model.pkl", 4096),
                object(PREFIX + "requirements.txt", 30)));

        List<ArtifactFile> files = store.list(LOCATION);

        assertEquals(List.of(new ArtifactFile("MLmodel", 120), new ArtifactFile("model/model.pkl", 4096),
                new ArtifactFile("requirements.txt", 30)), files);
        ArgumentCaptor<ListObjectsV2Request> args = ArgumentCaptor.forClass(ListObjectsV2Request.class);
        verify(s3).listObjectsV2(args.capture());
        assertEquals("mlflow", args.getValue().bucket());
        assertEquals(PREFIX, args.getValue().prefix());
        assertEquals(null, args.getValue().delimiter(), "recursive: no delimiter");
    }

    @Test
    void prefixEndsWithASlash_soSiblingDirectoriesAreNotIncluded() throws IOException {
        objects(List.of());
        store.list(URI.create("s3://mlflow/1/models/m-1"));
        ArgumentCaptor<ListObjectsV2Request> args = ArgumentCaptor.forClass(ListObjectsV2Request.class);
        verify(s3).listObjectsV2(args.capture());
        assertEquals("1/models/m-1/", args.getValue().prefix());
    }

    @Test
    void nothingStored_isAnEmptyList() throws IOException {
        objects(List.of());
        assertTrue(store.list(LOCATION).isEmpty());
    }

    @Test
    void unsafeOrNonCanonicalKeys_areRefused() {
        for (String key : List.of(PREFIX + "../../secrets/x", PREFIX + "a//b", PREFIX + "a\\b", PREFIX + "./a")) {
            objects(List.of(object(key, 1)));
            assertThrows(IllegalArgumentException.class, () -> store.list(LOCATION), key);
        }
    }

    @Test
    void listingErrors_areIOExceptions() {
        when(s3.listObjectsV2(any(ListObjectsV2Request.class)))
                .thenThrow(S3Exception.builder().statusCode(403).message("AccessDenied").build());
        assertThrows(IOException.class, () -> store.list(LOCATION));
    }

    @Test
    void listsEveryPage() throws IOException {
        when(s3.listObjectsV2(any(ListObjectsV2Request.class))).thenReturn(
                ListObjectsV2Response.builder().contents(object(PREFIX + "a", 1)).isTruncated(true)
                        .nextContinuationToken("t").build(),
                ListObjectsV2Response.builder().contents(object(PREFIX + "b", 2)).isTruncated(false).build());
        assertEquals(List.of(new ArtifactFile("a", 1), new ArtifactFile("b", 2)), store.list(LOCATION));
    }

    @Test
    void streamsAnObject() throws Exception {
        byte[] content = {1, 2, 3};
        when(s3.getObject(any(GetObjectRequest.class))).thenReturn(new ResponseInputStream<>(
                GetObjectResponse.builder().build(), AbortableInputStream.create(new ByteArrayInputStream(content))));

        try (InputStream in = store.open(LOCATION, new ArtifactFile("model/model.pkl", 3))) {
            assertArrayEquals(content, in.readAllBytes());
        }
        ArgumentCaptor<GetObjectRequest> args = ArgumentCaptor.forClass(GetObjectRequest.class);
        verify(s3).getObject(args.capture());
        assertEquals("mlflow", args.getValue().bucket());
        assertEquals(PREFIX + "model/model.pkl", args.getValue().key());
    }

    @Test
    void readErrors_areIOExceptions() throws Exception {
        when(s3.getObject(any(GetObjectRequest.class))).thenThrow(SdkClientException.create("connection reset"));
        assertThrows(IOException.class, () -> store.open(LOCATION, new ArtifactFile("MLmodel", 1)));
    }

    /** Through ArtifactService: a location outside the allow-list never reaches S3. */
    @Test
    void locationsOutsideTheAllowList_areNeverListed() {
        ArtifactLocator locator = new ArtifactLocator() {
            @Override
            public boolean supports(org.etsi.osl.controllers.tmf915.model.AiModelSpecification s) {
                return true;
            }

            @Override
            public List<ArtifactLocation> locate(org.etsi.osl.controllers.tmf915.model.AiModelSpecification s) {
                return List.of(new ArtifactLocation(URI.create("s3://backups/db-dump"), "mlflow-model"));
            }
        };
        ArtifactService service = new ArtifactService(List.of(locator), List.of(store), List.of("s3://mlflow/"),
                1000, Duration.ofMinutes(1), Clock.systemUTC());

        assertThrows(ArtifactNotAvailableException.class,
                () -> service.resolve(ArtifactServiceTest.spec()));
        verify(s3, never()).listObjectsV2(any(ListObjectsV2Request.class));
    }

    @Test
    void configuration_createsTheClientAndStore_onlyWithAllThreeSettings() {
        ApplicationContextRunner runner = new ApplicationContextRunner().withUserConfiguration(S3Configuration.class);
        runner.run(ctx -> assertThat(ctx).doesNotHaveBean(S3Client.class).doesNotHaveBean(S3ArtifactStore.class));
        runner.withPropertyValues("mlflow.s3.endpoint.url=http://silo:9000", "mlflow.s3.access.key=a")
                .run(ctx -> assertThat(ctx).doesNotHaveBean(S3Client.class));
        // Environment-variable form (MLFLOW_S3_ENDPOINT_URL, …), as docker-compose.yml sets it.
        runner.withPropertyValues("mlflow.s3.endpoint.url=http://silo:9000", "mlflow.s3.access.key=a",
                        "mlflow.s3.secret.key=b")
                .run(ctx -> assertThat(ctx).hasSingleBean(S3Client.class).hasSingleBean(S3ArtifactStore.class));
        // application.yml form.
        runner.withPropertyValues("mlflow.s3-endpoint-url=http://silo:9000", "mlflow.s3-access-key=a",
                        "mlflow.s3-secret-key=b")
                .run(ctx -> assertThat(ctx).hasSingleBean(S3ArtifactStore.class));
    }
}
