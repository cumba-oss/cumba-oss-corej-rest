package net.cumba.corej.rest.session;

/**
 * Thrown when a URL-ingest request is invalid: a malformed URL, a disallowed scheme (only
 * {@code http} / {@code https} are accepted), or the remote end failing to serve the resource. Maps
 * to HTTP 400.
 */
public final class InvalidUrlException extends RuntimeException
{

    private static final long serialVersionUID = 1L;

    /**
     * Creates the exception; the message becomes the problem detail of the 400 response.
     *
     * @param message
     *            what is wrong with the URL or its download
     */
    public InvalidUrlException(String message)
    {
        super(message);
    }


    /**
     * Creates the exception with the underlying failure; the message becomes the problem detail of
     * the 400 response.
     *
     * @param message
     *            what is wrong with the URL or its download
     * @param cause
     *            the underlying failure
     */
    public InvalidUrlException(String message, Throwable cause)
    {
        super(message, cause);
    }
}
