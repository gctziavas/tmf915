package org.etsi.osl.controllers.tmf915.reposervices;

/**
 * The request clashes with what is stored, for example adding something that already exists.
 * Mapped to {@code 409} by {@code api.ApiExceptionHandler}.
 */
public class ConflictException extends RuntimeException {

    public ConflictException(String message) {
        super(message);
    }
}
