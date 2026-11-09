package net.cumba.corej.rest.run;

import java.io.Serial;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import net.cumba.corej.core.expr.eval.CollectedDateTokens;
import org.jspecify.annotations.Nullable;
import tools.jackson.core.JsonParser;
import tools.jackson.databind.DatabindException;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.deser.std.StdDeserializer;

/**
 * Reads a request's {@code collectedDates} ({@link CollectedDateDeclaration}) strictly
 * ({@code PLAN-corej-engine-pack-l-gaps} T2 O-L4 / O-L5): a key it does not know, a {@code null}
 * inside one of its lists, or a value of the wrong JSON shape is refused with
 * {@link RefusedException}, which {@code RestExceptionHandler} answers with a 400 naming
 * {@code collectedDates} and the cause. Without it the server's lenient reader ignored a typo such
 * as {@code monthName} — the run silently read the house convention and answered 201 — and a
 * {@code null} name reached the record's {@code List.copyOf}, whose failure surfaced as the generic
 * "Malformed or unreadable request body". The CLI refuses an unknown option the same way.
 *
 * <p>
 * {@code unknownTokens} ({@code PLAN-feature-remote-collected-date-convention} CDC-Q4 (b)) is read
 * as strictly: an object whose keys are the parts {@code day}, {@code month}, {@code year} in any
 * letter case, each a list of strings. Another part is refused, and so are two keys that fold to
 * one part ({@code "day"} and {@code "DAY"}): a JSON object keeps both, and folding them would
 * silently drop one (confirmation look L-b) — the 400 names both keys as written.
 * </p>
 */
public final class CollectedDateDeclarationDeserializer
        extends StdDeserializer<CollectedDateDeclaration>
{

    /** The keys {@code collectedDates} knows. */
    static final Set<String> KEYS = Set.of("monthNames", "layouts", "unknownTokens");

    /** The longest stretch of an unknown key quoted back in the 400. */
    private static final int MAX_QUOTED = 64;

    /** The deserializer Jackson instantiates for {@link CollectedDateDeclaration}. */
    public CollectedDateDeclarationDeserializer()
    {
        super(CollectedDateDeclaration.class);
    }


    @Override
    public CollectedDateDeclaration deserialize(JsonParser p, DeserializationContext ctxt)
    {
        JsonNode node = ctxt.readTree(p);
        if (node == null || !node.isObject())
        {
            throw new RefusedException(p,
                    "must be an object with monthNames, layouts and/or unknownTokens");
        }
        for (Map.Entry<String, JsonNode> property : node.properties())
        {
            String key = property.getKey();
            if (!KEYS.contains(key))
            {
                throw new RefusedException(p, "unknown key '" + quoted(key)
                        + "' (known: layouts, monthNames," + " unknownTokens)");
            }
        }
        List<List<String>> monthNames = List.of();
        JsonNode tables = node.get("monthNames");
        if (tables != null && !tables.isNull())
        {
            if (!tables.isArray())
            {
                throw new RefusedException(p, "monthNames must be a list of month-name tables");
            }
            monthNames = new ArrayList<>();
            for (int i = 0; i < tables.size(); i++)
            {
                monthNames.add(strings(p, tables.get(i), "monthNames table " + (i + 1)));
            }
        }
        List<String> layouts = List.of();
        JsonNode declared = node.get("layouts");
        if (declared != null && !declared.isNull())
        {
            layouts = strings(p, declared, "layouts");
        }
        return new CollectedDateDeclaration(monthNames, layouts,
                unknownTokens(p, node.get("unknownTokens")));
    }


    /**
     * The declared unknown-part tokens: each key folded to its part ({@code day}, {@code month},
     * {@code year}), its value a list of strings. Absent or {@code null}: none declared.
     */
    private static Map<String, List<String>> unknownTokens(JsonParser p, @Nullable JsonNode node)
    {
        Map<String, List<String>> out = new LinkedHashMap<>();
        if (node == null || node.isNull())
        {
            return out;
        }
        if (!node.isObject())
        {
            throw new RefusedException(p,
                    "unknownTokens must be an object of day, month and/or year to a list of tokens");
        }
        Map<String, String> keyOfPart = new LinkedHashMap<>();
        for (Map.Entry<String, JsonNode> property : node.properties())
        {
            String key = property.getKey();
            String part = key.toLowerCase(Locale.ROOT);
            if (!CollectedDateTokens.PARTS.contains(part))
            {
                throw new RefusedException(p, "unknownTokens: unknown date part '" + quoted(key)
                        + "' (known: day, month, year)");
            }
            String earlier = keyOfPart.putIfAbsent(part, key);
            if (earlier != null)
            {
                throw new RefusedException(p, "unknownTokens: '" + quoted(earlier) + "' and '"
                        + quoted(key) + "' both declare the " + part + " tokens");
            }
            out.put(part, strings(p, property.getValue(), "unknownTokens." + part));
        }
        return out;
    }


    /** A list of strings, refusing a {@code null} list, a {@code null} entry and a non-string. */
    private static List<String> strings(JsonParser p, @Nullable JsonNode list, String what)
    {
        if (list == null || list.isNull())
        {
            throw new RefusedException(p, what + " is null");
        }
        if (!list.isArray())
        {
            throw new RefusedException(p, what + " must be a list of strings");
        }
        List<String> out = new ArrayList<>(list.size());
        for (int i = 0; i < list.size(); i++)
        {
            JsonNode entry = list.get(i);
            if (entry == null || entry.isNull())
            {
                throw new RefusedException(p, what + " holds a null at position " + (i + 1));
            }
            if (!entry.isString())
            {
                throw new RefusedException(p, what + " holds a non-string at position " + (i + 1));
            }
            out.add(entry.stringValue());
        }
        return out;
    }


    /**
     * The key as quoted back: its printable characters, at most {@value #MAX_QUOTED} — shared with
     * {@link CheckRunRequestKeys}, which quotes a top-level key the same way.
     */
    static String quoted(String key)
    {
        StringBuilder out = new StringBuilder();
        key.codePoints().filter(c -> !Character.isISOControl(c)).limit(MAX_QUOTED)
                .forEach(out::appendCodePoint);
        return key.codePointCount(0, key.length()) > MAX_QUOTED ? out + "..." : out.toString();
    }

    /**
     * A refused {@code collectedDates} value; its {@link #reason()} is the 400's detail after
     * {@code 'collectedDates': }.
     */
    public static final class RefusedException extends DatabindException
    {

        @Serial
        private static final long serialVersionUID = 1L;

        private final String reason;

        RefusedException(JsonParser p, String aReason)
        {
            super(p, "'collectedDates': " + aReason);
            this.reason = aReason;
        }


        /**
         * Returns what is wrong with the value, without the field name.
         *
         * @return the reason
         */
        public String reason()
        {
            return reason;
        }
    }
}
