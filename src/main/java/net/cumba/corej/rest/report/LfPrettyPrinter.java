package net.cumba.corej.rest.report;

import tools.jackson.core.util.DefaultIndenter;
import tools.jackson.core.util.DefaultPrettyPrinter;

/**
 * The REST server's one pretty printer for the files it persists: Jackson's default with a
 * {@code \n} object indenter, so a run log or a rule-definitions document has the same bytes on
 * every host (the default ends lines with the JVM's line separator, {@code \r\n} on Windows). The
 * Jackson 3 counterpart of the engine's {@code net.cumba.corej.core.LfJson}, which this client does
 * not use (a new engine API would be a publish-order constraint for one constant).
 */
final class LfPrettyPrinter
{

    /**
     * Two spaces per level, {@code " : "} separators and one-line arrays, as Jackson's default;
     * lines end with {@code \n}. Jackson creates a per-write instance from it, so sharing one is
     * safe.
     */
    static final DefaultPrettyPrinter INSTANCE = new DefaultPrettyPrinter()
            .withObjectIndenter(new DefaultIndenter("  ", "\n"));

    private LfPrettyPrinter()
    {
    }
}
