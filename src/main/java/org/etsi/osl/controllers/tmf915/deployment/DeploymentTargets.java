package org.etsi.osl.controllers.tmf915.deployment;

import org.etsi.osl.controllers.tmf915.model.AiModel;
import org.etsi.osl.controllers.tmf915.model.Characteristic;

import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * The {@value #CHARACTERISTIC} characteristic: <em>where</em> a model is served, independent of
 * {@code platform}, which says where its files come from. A deployer is chosen by both: the
 * MLflow deployer handles {@code platform=mlflow} with target {@value #DOCKER}.
 *
 * <p>Values are compared lower-cased, so the {@code DOCKER} and {@code EXTERNAL} written by
 * earlier versions keep their meaning. Absent or blank means {@value #DOCKER}, the only target
 * before this characteristic was read, so existing clients and stored models are unaffected.
 */
public final class DeploymentTargets {

    public static final String CHARACTERISTIC = "deploymentTarget";

    /** Containers on a Docker daemon ({@code dockerHost}). The default. */
    public static final String DOCKER = "docker";

    /** Served elsewhere, recorded here only: never deployed or undeployed by this server. */
    public static final String EXTERNAL = "external";

    private DeploymentTargets() {
    }

    /** The model's target: lower-cased, {@value #DOCKER} when absent or blank. */
    public static String of(AiModel model) {
        return of(model.getServiceCharacteristic());
    }

    /** The target named in {@code characteristics}: lower-cased, {@value #DOCKER} when absent or blank. */
    public static String of(List<Characteristic> characteristics) {
        return requested(characteristics).orElse(DOCKER);
    }

    /** The target named in {@code characteristics}, lower-cased; empty when absent or blank. */
    public static Optional<String> requested(List<Characteristic> characteristics) {
        if (characteristics == null) {
            return Optional.empty();
        }
        for (Characteristic c : characteristics) {
            if (c != null && CHARACTERISTIC.equals(c.getName()) && c.getValue() != null) {
                String value = c.getValue().toString().strip().toLowerCase(Locale.ROOT);
                return value.isEmpty() ? Optional.empty() : Optional.of(value);
            }
        }
        return Optional.empty();
    }
}
