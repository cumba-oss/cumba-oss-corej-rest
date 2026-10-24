package net.cumba.corej.rest.run;

/**
 * Thrown when a known check run holds no definition for the requested rule id. Maps to HTTP 404,
 * with a message naming the rule and the run — not "No such check run", which
 * {@link RunNotFoundException} answers for an unknown run.
 */
public final class RuleDefinitionNotFoundException extends RuntimeException
{

    private static final long serialVersionUID = 1L;

    /**
     * Creates the exception.
     *
     * @param runId
     *            the run that was found
     * @param coreId
     *            the rule id it holds no definition for
     */
    public RuleDefinitionNotFoundException(String runId, String coreId)
    {
        super("No definition for rule " + coreId + " in check run " + runId);
    }
}
