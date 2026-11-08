package net.cumba.corej.rest.run;

import java.io.Serial;
import java.lang.reflect.RecordComponent;
import java.util.Arrays;
import java.util.List;
import tools.jackson.core.JsonParser;
import tools.jackson.databind.DatabindException;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.deser.DeserializationProblemHandler;

/**
 * Refuses a top-level key the {@link CheckRunRequest} does not know
 * ({@code PLAN-corej-engine-pack-l-gaps} T2fix2, ruled and veto-able): the server's reader ignores
 * an unknown property by default, so a typo such as {@code rulesPackage}, or a field the server
 * does not have, started the run (201) without what the client asked for. Refused with
 * {@link UnknownKeyException}, which {@code RestExceptionHandler} answers with a 400 naming the
 * key, as {@link CollectedDateDeclarationDeserializer} refuses a key inside {@code collectedDates}.
 *
 * <p>
 * A problem handler on the HTTP reader (registered by {@code RequestBodyConfig}): Jackson asks it
 * about every unknown property before it skips one, so only the check run request is made strict —
 * the other request bodies, and every reader the server builds for itself, keep their behaviour.
 * The known keys are the record's components, so a new field is known the moment it is added.
 * </p>
 */
public final class CheckRunRequestKeys extends DeserializationProblemHandler
{

    /** The keys the check run request knows: its record components, in declaration order. */
    static final List<String> KEYS = Arrays.stream(CheckRunRequest.class.getRecordComponents())
            .map(RecordComponent::getName).toList();

    /** The known keys as the 400 lists them, sorted. */
    private static final String KNOWN = String.join(", ", KEYS.stream().sorted().toList());

    @Override
    public boolean handleUnknownProperty(DeserializationContext ctxt, JsonParser p,
            ValueDeserializer<?> deserializer, Object beanOrClass, String propertyName)
    {
        if (beanOrClass == CheckRunRequest.class || beanOrClass instanceof CheckRunRequest)
        {
            throw new UnknownKeyException(p, propertyName);
        }
        return false;
    }

    /** A refused top-level key; {@link #detail()} is the 400's detail. */
    public static final class UnknownKeyException extends DatabindException
    {

        @Serial
        private static final long serialVersionUID = 1L;

        private final String detail;

        UnknownKeyException(JsonParser p, String aKey)
        {
            super(p, "unknown key of the check run request");
            this.detail = "'" + CollectedDateDeclarationDeserializer.quoted(aKey)
                    + "': unknown key of the check run request (known: " + KNOWN + ")";
        }


        /**
         * Returns the 400's detail: the key, quoted, and the keys the request knows.
         *
         * @return the detail
         */
        public String detail()
        {
            return detail;
        }
    }
}
