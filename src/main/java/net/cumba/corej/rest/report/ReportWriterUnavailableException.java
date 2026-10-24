package net.cumba.corej.rest.report;

/**
 * No report writer for the requested format is installed in this deployment (an Excel-less
 * deployment asked for {@code /report.xlsx}). A deployment fault, not a state the client can
 * resolve: the REST layer answers it with HTTP 500 and this message as the problem detail.
 */
public final class ReportWriterUnavailableException extends RuntimeException
{

    private static final long serialVersionUID = 1L;

    /**
     * Creates the exception.
     *
     * @param aMessage
     *            names the missing writer and the artifact that provides it
     */
    public ReportWriterUnavailableException(String aMessage)
    {
        super(aMessage);
    }
}
