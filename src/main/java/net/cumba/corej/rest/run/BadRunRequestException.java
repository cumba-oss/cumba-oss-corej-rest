package net.cumba.corej.rest.run;

/**
 * Thrown when a check-run request is invalid: a missing required field, or a referenced file that
 * is not a bare name present in the session. Maps to HTTP 400.
 */
public final class BadRunRequestException extends RuntimeException
{

    private static final long serialVersionUID = 1L;

    /**
     * Creates the exception; the message becomes the problem detail of the 400 response.
     *
     * @param message
     *            what is wrong with the request
     */
    public BadRunRequestException(String message)
    {
        super(message);
    }


    /**
     * Creates the exception with the failure that made the request invalid; the message becomes the
     * problem detail of the 400 response.
     *
     * @param message
     *            what is wrong with the request
     * @param cause
     *            the underlying failure
     */
    public BadRunRequestException(String message, Throwable cause)
    {
        super(message, cause);
    }
}
