package com.labs64.netlicensing.gateway.licensing;

/**
 * A failed NetLicensing call. Holds only the status and error id: server messages can contain buyer data, so they are
 * dropped, and the client's exception is deliberately not kept as the cause.
 */
public class LicensingException extends RuntimeException {

    private static final long serialVersionUID = 1L;
    private static final String NOT_FOUND = "NotFoundException";

    private final int status;
    private final String errorId;

    public LicensingException(final int status, final String errorId) {
        super("NetLicensing call failed: status " + status + ", " + errorId);
        this.status = status;
        this.errorId = errorId;
    }

    public int status() {
        return status;
    }

    public String errorId() {
        return errorId;
    }

    /** Whether the entity does not exist, which NetLicensing answers with status 400. */
    public boolean isNotFound() {
        return NOT_FOUND.equals(errorId);
    }
}
