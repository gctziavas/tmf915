package org.etsi.osl.controllers.tmf915.artifacts;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.core.type.AnnotatedTypeMetadata;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.checksums.RequestChecksumCalculation;
import software.amazon.awssdk.core.checksums.ResponseChecksumValidation;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;

import java.net.URI;

/**
 * The S3 client (silo, or any S3 service), shared by model downloads ({@link S3ArtifactStore}) and the
 * MLflow sync's artifact check. Created only when an endpoint and both keys are configured.
 *
 * <p>Settings: {@code mlflow.s3.endpoint.url}, {@code mlflow.s3.access.key},
 * {@code mlflow.s3.secret.key} (environment {@code MLFLOW_S3_ENDPOINT_URL}, …, as before), or
 * the {@code mlflow.s3-endpoint-url}, {@code mlflow.s3-access-key}, {@code mlflow.s3-secret-key}
 * keys in {@code application.yml}; optionally {@code mlflow.s3.region} ({@code MLFLOW_S3_REGION},
 * default {@code us-east-1}).
 */
@Configuration
public class S3Configuration {

    private static final Logger log = LoggerFactory.getLogger(S3Configuration.class);

    static final String ENDPOINT = "${mlflow.s3.endpoint.url:${mlflow.s3-endpoint-url:}}";
    static final String ACCESS_KEY = "${mlflow.s3.access.key:${mlflow.s3-access-key:}}";
    static final String SECRET_KEY = "${mlflow.s3.secret.key:${mlflow.s3-secret-key:}}";
    static final String REGION = "${mlflow.s3.region:us-east-1}";

    @Bean(destroyMethod = "close")
    @Conditional(S3Configured.class)
    public S3Client artifactS3Client(Environment environment) {
        String endpoint = environment.resolvePlaceholders(ENDPOINT);
        log.info("Initialising S3 client for model artifacts at {}", endpoint);
        return S3Client.builder()
                .endpointOverride(URI.create(endpoint))
                .region(Region.of(environment.resolvePlaceholders(REGION)))
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(
                        environment.resolvePlaceholders(ACCESS_KEY), environment.resolvePlaceholders(SECRET_KEY))))
                // http://host/bucket/key: self-hosted services have no per-bucket DNS names.
                .forcePathStyle(true)
                // Checksums only where S3 requires them: not every S3 service knows the newer ones.
                .requestChecksumCalculation(RequestChecksumCalculation.WHEN_REQUIRED)
                .responseChecksumValidation(ResponseChecksumValidation.WHEN_REQUIRED)
                .httpClientBuilder(UrlConnectionHttpClient.builder())
                .build();
    }

    @Bean
    @Conditional(S3Configured.class)
    public S3ArtifactStore s3ArtifactStore(S3Client artifactS3Client) {
        return new S3ArtifactStore(artifactS3Client);
    }

    /** True when the S3 endpoint and both keys are set. */
    static class S3Configured implements Condition {
        @Override
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            Environment env = context.getEnvironment();
            return !env.resolvePlaceholders(ENDPOINT).isBlank()
                    && !env.resolvePlaceholders(ACCESS_KEY).isBlank()
                    && !env.resolvePlaceholders(SECRET_KEY).isBlank();
        }
    }
}
