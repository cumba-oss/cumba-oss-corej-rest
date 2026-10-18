package net.cumba.corej.rest.session;

/** Thrown when a file with the same name already exists in the session. Maps to HTTP 409. */
public final class DuplicateFileException extends RuntimeException
{

    private static final long serialVersionUID = 1L;

    /**
     * Creates the exception with a message naming the session and the file.
     *
     * @param sessionId
     *            the session that already holds the file
     * @param filename
     *            the bare file name that is already present
     */
    public DuplicateFileException(String sessionId, String filename)
    {
        super("File already present in session " + sessionId + ": " + filename);
    }
}
