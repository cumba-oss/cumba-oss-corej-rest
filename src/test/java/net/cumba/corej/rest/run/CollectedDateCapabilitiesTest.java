package net.cumba.corej.rest.run;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import net.cumba.corej.rest.web.InfoController;
import org.junit.jupiter.api.Test;

/**
 * {@code PLAN-feature-remote-collected-date-convention} CDC-D1, review finding L-a1: a dotted
 * capability {@code /api/info} states promises a key the server READS, and inside
 * {@code collectedDates} the reader is {@link CollectedDateDeclarationDeserializer}, not the
 * record's components. {@code InfoControllerTest} proves each capability names a record component;
 * this test proves the strict reader knows it too, so a capability can outlive neither the
 * component nor the deserializer's read of it.
 */
class CollectedDateCapabilitiesTest
{

    /**
     * Every dotted capability sits under {@code collectedDates} (the one nested key with a strict
     * reader of its own), and the deserializer's known-key set holds each part after the {@code .}.
     * A dotted capability under another key fails here on purpose: it needs its reader guarded the
     * same way before it is promised.
     */
    @Test
    void eachDottedCapabilityIsAKeyTheDeserializerKnows()
    {
        List<String> dotted = new InfoController().info().capabilities().stream()
                .filter(c -> c.contains(".")).toList();
        assertThat(dotted).as("the collectedDates capabilities").isNotEmpty();
        for (String capability : dotted)
        {
            int dot = capability.indexOf('.');
            assertThat(capability.substring(0, dot)).as(capability).isEqualTo("collectedDates");
            assertThat(CollectedDateDeclarationDeserializer.KEYS)
                    .as("the deserializer reads '%s'", capability)
                    .contains(capability.substring(dot + 1));
        }
    }
}
