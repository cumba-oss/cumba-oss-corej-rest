package net.cumba.corej.rest.run;

import io.swagger.v3.oas.annotations.media.ArraySchema;
import io.swagger.v3.oas.annotations.media.Schema;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import net.cumba.corej.core.expr.eval.CollectedDateTokens;
import tools.jackson.databind.annotation.JsonDeserialize;

/**
 * The study's declared collected-date convention of a check run ({@code PLAN-corej-engine-pack-
 * l-gaps} P6, G-511, EP-Q1 (a), owner 2026-11-07): month names in the local language and further
 * collected layouts, read by the collected-date reader ({@code date(x, format=…)}, the date
 * predicates' {@code format=}, {@code date_from_parts}) beside the house convention
 * ({@code DD-MON-YYYY}, English month abbreviations). The REST twin of the CLI's
 * {@code --date-month-names} / {@code --date-layout}; absent, the run reads the house convention
 * exactly as before.
 *
 * <p>
 * The unknown-part tokens ({@code unknownTokens}, the CLI's {@code --date-unknown-token};
 * {@code PLAN-feature-remote-collected-date-convention} CDC-Q4 (b)): part ({@code day},
 * {@code month}, {@code year}) to its tokens. A part named replaces that part's lenient defaults
 * ({@code PLAN-corej-engine-cdash-dates-scenarios} DS-D13), an empty list leaves it without an
 * unknown token, a part not named keeps its defaults.
 * </p>
 *
 * <p>
 * Read strictly ({@link CollectedDateDeclarationDeserializer}, T2 O-L4 / O-L5): an unknown key, a
 * {@code null} inside a list or a value of the wrong shape is a 400 naming {@code collectedDates},
 * never ignored into the house convention.
 * </p>
 *
 * @param monthNames
 *            month-name tables, each twelve names, January first
 * @param layouts
 *            declared collected layouts
 * @param unknownTokens
 *            the declared unknown-part tokens, part to tokens (the deserializer folds a part's
 *            letter case); a part not named keeps its defaults
 */
@JsonDeserialize(using = CollectedDateDeclarationDeserializer.class)
@Schema(description = "The study's declared collected-date convention, read beside the house "
        + "convention (DD-MON-YYYY, English month abbreviations) by date(x, format=...), the date "
        + "predicates' format= and date_from_parts. Absent: the house convention only. A value "
        + "two of the run's layouts read as two different dates is unreadable.")
public record CollectedDateDeclaration(@ArraySchema(arraySchema = @Schema(
        description = "Month-name tables in the local language: each exactly 12 names, January "
                + "first, read in any letter case beside JAN..DEC (e.g. [\"ENE\", \"FEB\", "
                + "\"MAR\", \"ABR\", \"MAY\", \"JUN\", \"JUL\", \"AGO\", \"SEP\", \"OCT\", \"NOV\", "
                + "\"DIC\"]). A name naming two months, or holding a digit, a space, ':', '-', '/' "
                + "or '.', is rejected with 400.")) List<List<String>> monthNames,
        @ArraySchema(arraySchema = @Schema(description = "Collected layouts: DD, MM or MON, and "
                + "YYYY, each once in any order between two separators of '-', '/' or '.' (e.g. "
                + "DD.MM.YYYY, YYYY/MM/DD, MON/DD/YYYY). Any other spelling is rejected with "
                + "400.")) List<String> layouts,
        @Schema(description = "Unknown-part tokens: day, month or year (in any letter case) to "
                + "the tokens that write an unknown part of a collected date (e.g. {\"day\": "
                + "[\"UN\"], \"year\": [\"UNK\", \"UNKN\"]}), read case-insensitively. A part "
                + "named replaces its defaults (day UN, UNK; month UN, UNK; year UNK, UNKN), an "
                + "empty list leaves it without an unknown token, a part not named keeps its "
                + "defaults. Another part, two keys naming one part, or a token holding '-', a "
                + "space, ':' or a separator of a declared layout is rejected with 400.") Map<String, List<String>> unknownTokens)
{

    public CollectedDateDeclaration
    {
        // List.copyOf over the copied tables: an unmodifiable list SpotBugs recognises
        // (EI_EXPOSE_REP), and each table copied too, a null table read as an empty one (refused)
        monthNames = monthNames == null ? List.of()
                : List.copyOf(monthNames.stream()
                        .map(t -> t == null ? List.<String> of() : List.copyOf(t)).toList());
        layouts = layouts == null ? List.of() : List.copyOf(layouts);
        // order-preserving (the run log echoes the request) and unmodifiable, each list copied
        // (an empty list declares no token, so a null one is never read as empty)
        Map<String, List<String>> tokens = new LinkedHashMap<>();
        if (unknownTokens != null)
        {
            unknownTokens.forEach((part, list) -> tokens.put(part, List.copyOf(list)));
        }
        unknownTokens = Collections.unmodifiableMap(tokens);
    }


    /**
     * The declaration without unknown-part tokens: every part keeps its defaults.
     *
     * @param monthNames
     *            month-name tables, each twelve names, January first
     * @param layouts
     *            declared collected layouts
     */
    public CollectedDateDeclaration(List<List<String>> monthNames, List<String> layouts)
    {
        this(monthNames, layouts, Map.of());
    }


    /**
     * The engine's convention: the default unknown-part tokens with each declared part replaced,
     * then each table and each layout in the order given (the CLI's order, CDC-D5).
     *
     * @return the convention {@code StudyValidationParams.collectedDateTokens} carries
     * @throws IllegalArgumentException
     *             for another part than day, month or year, an unusable token, a table not of
     *             twelve usable names, a name naming two months, a layout outside the vocabulary,
     *             or a token holding a declared layout's separator
     */
    public CollectedDateTokens toTokens()
    {
        CollectedDateTokens tokens = CollectedDateTokens.DEFAULT;
        for (Map.Entry<String, List<String>> part : unknownTokens.entrySet())
        {
            tokens = tokens.with(part.getKey(), new LinkedHashSet<>(part.getValue()));
        }
        for (List<String> table : monthNames)
        {
            tokens = tokens.withMonthNames(table);
        }
        for (String layout : layouts)
        {
            tokens = tokens.withLayout(layout);
        }
        return tokens;
    }

}
