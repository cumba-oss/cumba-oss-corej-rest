package net.cumba.corej.rest.web;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.reflect.RecordComponent;
import java.util.Arrays;
import java.util.Optional;
import net.cumba.corej.rest.run.CheckRunRequest;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link InfoController}.
 *
 * <p>
 * ⚑ Regression guard: {@code /api/info} reports {@code version: "unknown"} if the controller passes
 * its SERVICE name — the published {@code spring.application.name} — to
 * {@code VersionInfo.forArtifact}, which matches the {@code artifactId} recorded in each jar's
 * filtered {@code version.properties}. The two strings differ, so such a call matches no jar.
 * {@code OpenApiDocTest} does not catch it: it asserts the OpenAPI document's {@code info.version},
 * which is the hand-maintained {@code OpenApiConfig.API_VERSION}, not the build version this
 * endpoint publishes.
 * </p>
 */
class InfoControllerTest
{

    /**
     * The endpoint keeps its published service name and reports the module's real build version.
     * The exact value is the build's {@code ${revision}}, so it is asserted by shape rather than
     * literally: anything but the {@code "unknown"} fallback, starting with a digit.
     */
    @Test
    void infoReportsTheServiceNameAndTheRealBuildVersion()
    {
        InfoController.Info info = new InfoController().info();

        // ⛔ do-not-rename: spring.application.name, asserted by the sibling web module too.
        assertThat(info.service()).isEqualTo("corej-cdisc-rest");
        assertThat(info.version()).as("a resolved Maven version, not the 'unknown' fallback")
                .isNotBlank().isNotEqualTo("unknown").matches("\\d.*");
    }


    /**
     * {@code PLAN-feature-remote-collected-date-convention} CDC-T14 (CDC-D1): the endpoint states
     * the request keys a client asks for, in the wire contract's order — the names are permanent, a
     * client matches them literally. {@code ctPackages} is the sixth
     * ({@code PLAN-feature-rest-report-surface} RS1c, call C10: the CLI's {@code --remote -ct}
     * forwards it only to a server stating it).
     */
    @Test
    void infoStatesTheSixCapabilities()
    {
        assertThat(new InfoController().info().capabilities()).containsExactly(
                "collectedDates.monthNames", "collectedDates.layouts",
                "collectedDates.unknownTokens", "datasetDomains", "cdashScenarios", "ctPackages");
    }


    /**
     * CDC-T14: each capability names a real request key — the part before a {@code .} a
     * {@link CheckRunRequest} record component, the part after it a component of that component's
     * record type — so a capability can neither outlive nor precede the key it promises.
     */
    @Test
    void eachCapabilityNamesARealRequestKey()
    {
        assertThat(InfoController.CAPABILITIES).isNotEmpty();
        for (String capability : InfoController.CAPABILITIES)
        {
            String[] path = capability.split("\\.", -1);
            assertThat(path).as(capability).hasSizeBetween(1, 2);
            Optional<RecordComponent> key = component(CheckRunRequest.class, path[0]);
            assertThat(key).as("'%s' is a CheckRunRequest component", path[0]).isPresent();
            if (path.length == 2)
            {
                Class<?> type = key.orElseThrow().getType();
                assertThat(type.isRecord()).as("'%s' is a record", path[0]).isTrue();
                assertThat(component(type, path[1]))
                        .as("'%s' is a component of %s", path[1], type.getSimpleName()).isPresent();
            }
        }
    }


    private static Optional<RecordComponent> component(Class<?> aRecord, String aName)
    {
        RecordComponent[] components = aRecord.getRecordComponents();
        return components == null ? Optional.empty()
                : Arrays.stream(components).filter(c -> c.getName().equals(aName)).findFirst();
    }
}
