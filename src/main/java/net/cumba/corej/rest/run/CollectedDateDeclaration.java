package net.cumba.corej.rest.run;

import io.swagger.v3.oas.annotations.media.ArraySchema;
import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;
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
 * The unknown-part tokens (the CLI's {@code --date-unknown-token}) are not part of it yet: the run
 * keeps their lenient defaults ({@code PLAN-corej-engine-cdash-dates-scenarios} DS-D13).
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
                + "400.")) List<String> layouts)
{

    public CollectedDateDeclaration
    {
        // List.copyOf over the copied tables: an unmodifiable list SpotBugs recognises
        // (EI_EXPOSE_REP), and each table copied too, a null table read as an empty one (refused)
        monthNames = monthNames == null ? List.of()
                : List.copyOf(monthNames.stream()
                        .map(t -> t == null ? List.<String> of() : List.copyOf(t)).toList());
        layouts = layouts == null ? List.of() : List.copyOf(layouts);
    }


    /**
     * The engine's convention: the default unknown-part tokens, then each table and each layout in
     * the order given.
     *
     * @return the convention {@code StudyValidationParams.collectedDateTokens} carries
     * @throws IllegalArgumentException
     *             for a table not of twelve usable names, a name naming two months, or a layout
     *             outside the vocabulary
     */
    public CollectedDateTokens toTokens()
    {
        CollectedDateTokens tokens = CollectedDateTokens.DEFAULT;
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
