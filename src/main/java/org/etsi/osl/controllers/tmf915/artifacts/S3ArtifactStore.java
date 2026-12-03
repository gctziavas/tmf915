package org.etsi.osl.controllers.tmf915.artifacts;

import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Request;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Response;
import software.amazon.awssdk.services.s3.model.S3Object;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;

/**
 * Reads {@code s3://bucket/prefix} locations with the S3 client. The location's authority is
 * the bucket and its path the key prefix; files are the objects under the prefix.
 *
 * <p>Object keys that are not already in canonical form (for example containing {@code //},
 * {@code ./} or {@code ..} segments, or a backslash) are refused with
 * {@link IllegalArgumentException}: the entry name in the zip must be the key itself.
 */
public class S3ArtifactStore implements ArtifactStore {

    private final S3Client client;

    public S3ArtifactStore(S3Client client) {
        this.client = client;
    }

    @Override
    public boolean supports(URI location) {
        return "s3".equalsIgnoreCase(location.getScheme());
    }

    @Override
    public List<ArtifactFile> list(URI location) throws IOException {
        String bucket = bucket(location);
        String prefix = prefix(location);
        List<ArtifactFile> files = new ArrayList<>();
        String token = null;
        do {
            ListObjectsV2Response page;
            try {
                page = client.listObjectsV2(ListObjectsV2Request.builder()
                        .bucket(bucket).prefix(prefix).continuationToken(token).build());
            } catch (SdkException e) {
                throw new IOException("Cannot list " + location + ": " + e.getMessage(), e);
            }
            for (S3Object object : page.contents()) {
                String key = object.key();
                if (key.endsWith("/") || !key.startsWith(prefix)) {
                    continue;
                }
                String relative = key.substring(prefix.length());
                String path = ArtifactPaths.normalize(relative);
                if (!path.equals(relative)) {
                    throw new IllegalArgumentException("non-canonical object key under " + location + ": " + key);
                }
                files.add(new ArtifactFile(path, object.size() == null ? 0 : object.size()));
            }
            token = Boolean.TRUE.equals(page.isTruncated()) ? page.nextContinuationToken() : null;
        } while (token != null);
        return files;
    }

    @Override
    public InputStream open(URI location, ArtifactFile file) throws IOException {
        String key = prefix(location) + ArtifactPaths.normalize(file.path());
        try {
            return client.getObject(GetObjectRequest.builder().bucket(bucket(location)).key(key).build());
        } catch (SdkException e) {
            throw new IOException("Cannot read " + location + "/" + file.path() + ": " + e.getMessage(), e);
        }
    }

    private static String bucket(URI location) {
        String bucket = location.getRawAuthority();
        if (bucket == null || bucket.isEmpty()) {
            throw new IllegalArgumentException("S3 location without bucket: " + location);
        }
        return bucket;
    }

    /** The key prefix: the path without its leading slash, ending with a slash (or empty). */
    private static String prefix(URI location) {
        String path = location.getPath() == null ? "" : location.getPath();
        while (path.startsWith("/")) {
            path = path.substring(1);
        }
        return path.isEmpty() || path.endsWith("/") ? path : path + "/";
    }
}
