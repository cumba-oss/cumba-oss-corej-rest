package net.cumba.corej.rest.session;

/** Thrown when a named file does not exist in the session. Maps to HTTP 404. */
public final class SessionFileNotFoundException extends RuntimeException
{

    private static final long serialVersionUID = 1L;

    /**
     * Creates the exception with a message naming the session and the missing file.
     *
     * @param sessionId
     *            the session that was searched
     * @param filename
     *            the file name that is not in the session
     */
    public SessionFileNotFoundException(String sessionId, String filename)
    {
        super("No such file in session " + sessionId + ": " + filename);
    }
}
