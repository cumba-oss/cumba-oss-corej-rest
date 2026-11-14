package net.cumba.corej.rest.web;

import static org.hamcrest.Matchers.hasSize;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.file.Path;
import net.cumba.corej.rest.config.OpenApiConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

/** Verifies the springdoc OpenAPI spec and Swagger UI are wired up and reachable. */
@SpringBootTest
@AutoConfigureMockMvc
class OpenApiDocTest
{

    @TempDir
    private static Path stagingBase;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry)
    {
        registry.add("corej.sessions.dir", () -> stagingBase.resolve("sessions").toString());
    }

    @Autowired
    private MockMvc mvc;

    @Test
    void apiDocsExposeInfoAndPaths() throws Exception
    {
        mvc.perform(get("/v3/api-docs")).andExpect(status().isOk())
                .andExpect(jsonPath("$.info.title").value("corej CDISC Validation API"))
                .andExpect(jsonPath("$.info.version").value(OpenApiConfig.API_VERSION))
                .andExpect(jsonPath("$.paths['/api/sessions']").exists())
                .andExpect(jsonPath("$.paths['/api/checks/{id}/dataset-groups']").exists())
                .andExpect(jsonPath("$.paths['/api/checks/{id}/log/lines']").exists());
    }


    /**
     * Review RV-O10-M M1: behind the validator SPA's nginx the request's Host is the upstream's own
     * name; the document's server must stay the relative {@code /}, never that unresolvable URL.
     */
    @Test
    void theServerIsRelativeWhateverTheHost() throws Exception
    {
        for (String host : new String[]
        {
                "corej-rest:8080", "corej-api.example.com:8443", "localhost"
        })
        {
            mvc.perform(get("/v3/api-docs").header("Host", host)).andExpect(status().isOk())
                    .andExpect(jsonPath("$.servers.length()").value(1))
                    .andExpect(jsonPath("$.servers[0].url").value("/"));
        }
    }


    /**
     * PLAN-corej-engine-sdtm-increment-gaps: the G-350 V1 store-status endpoint and the two
     * conformance fields (G-355 {@code hgncVersion}, G-350 V3 {@code codetables}) are published,
     * the contract cumba-corej-web's snapshot carries.
     */
    @Test
    void theCodetablesStatusAndTheHgncVersionArePublished() throws Exception
    {
        mvc.perform(get("/v3/api-docs")).andExpect(status().isOk())
                .andExpect(jsonPath("$.paths['/api/meta/store-status'].get").exists())
                .andExpect(jsonPath("$.components.schemas.StoreStatus.properties.codetables.enum")
                        .isArray())
                .andExpect(jsonPath("$.components.schemas.StoreStatus.properties.line").exists())
                .andExpect(
                        jsonPath("$.components.schemas.ConformanceResponse.properties.hgncVersion")
                                .exists())
                .andExpect(
                        jsonPath("$.components.schemas.ConformanceResponse.properties.codetables")
                                .exists());
    }


    /**
     * Writes the served spec to the file {@code -Dopenapi.dump=<absolute path>} names: the file
     * cumba-corej-web's {@code COREJ_OPENAPI_SPEC} override reads to regenerate its snapshot (the
     * monorepo's {@code generate-openapi} dump; the cross-repo drift guard is retired, see
     * RETIRED-OPENAPI-DRIFT-GUARD.md). A no-op otherwise.
     */
    @Test
    void dumpTheServedSpecOnRequest() throws Exception
    {
        String target = System.getProperty("openapi.dump", "");
        if (target.isBlank())
        {
            return;
        }
        String served = mvc.perform(get("/v3/api-docs")).andExpect(status().isOk()).andReturn()
                .getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
        java.nio.file.Files.writeString(Path.of(target), served,
                java.nio.charset.StandardCharsets.UTF_8);
    }


    /**
     * {@code referenceDataFilenames} is deprecated on the published surface and points callers at
     * {@code datasetFilter} (wave-37 lane D). ⛔ The field is <b>not</b> removed — {@code W32-F1}
     * froze the v1 surface, so removal is a v2 question; the deprecation flag is what tells a
     * direct API client, and it is what {@code openapi-typescript} turns into the SPA's
     * {@code @deprecated} marker.
     */
    @Test
    void referenceDataFilenamesIsPublishedAsDeprecated() throws Exception
    {
        mvc.perform(get("/v3/api-docs")).andExpect(status().isOk()).andExpect(jsonPath(
                "$.components.schemas.CheckRunRequest.properties.referenceDataFilenames.deprecated")
                        .value(true))
                .andExpect(jsonPath(
                        "$.components.schemas.CheckRunRequest.properties.referenceDataFilenames.description")
                                .value(org.hamcrest.Matchers.containsString("datasetFilter")));
    }


    /**
     * {@code PLAN-corej-engine-pack-l-gaps} P6 (G-511): the request's {@code collectedDates} — the
     * study's declared month names and layouts — is published, so a client (and the SPA's
     * hand-mirrored {@code openapi.snapshot.json} in {@code cumba-corej-web}) can send it.
     */
    @Test
    void collectedDatesIsPublishedOnTheRunRequest() throws Exception
    {
        mvc.perform(get("/v3/api-docs")).andExpect(status().isOk()).andExpect(
                jsonPath("$.components.schemas.CheckRunRequest.properties.collectedDates").exists())
                .andExpect(jsonPath(
                        "$.components.schemas.CollectedDateDeclaration.properties.monthNames.type")
                                .value("array"))
                .andExpect(jsonPath(
                        "$.components.schemas.CollectedDateDeclaration.properties.layouts.description")
                                .value(org.hamcrest.Matchers.containsString("DD.MM.YYYY")));
    }


    /**
     * {@code PLAN-feature-remote-collected-date-convention} CDC-T12: the three request keys the
     * plan adds ({@code collectedDates.unknownTokens}, {@code datasetDomains},
     * {@code cdashScenarios}) and {@code Info.capabilities} are published, the contract both web
     * SPAs' {@code openapi.snapshot.json} carry.
     */
    @Test
    void theDeclarationKeysAndTheCapabilitiesArePublished() throws Exception
    {
        mvc.perform(get("/v3/api-docs")).andExpect(status().isOk()).andExpect(jsonPath(
                "$.components.schemas.CollectedDateDeclaration.properties.unknownTokens.type")
                        .value("object"))
                .andExpect(jsonPath(
                        "$.components.schemas.CollectedDateDeclaration.properties.unknownTokens.additionalProperties.items.type")
                                .value("string"))
                .andExpect(jsonPath(
                        "$.components.schemas.CheckRunRequest.properties.datasetDomains.type")
                                .value("array"))
                .andExpect(jsonPath(
                        "$.components.schemas.CheckRunRequest.properties.datasetDomains.description")
                                .value(org.hamcrest.Matchers.containsString("NAME=DOMAIN")))
                .andExpect(jsonPath(
                        "$.components.schemas.CheckRunRequest.properties.cdashScenarios.type")
                                .value("array"))
                .andExpect(jsonPath(
                        "$.components.schemas.CheckRunRequest.properties.cdashScenarios.description")
                                .value(org.hamcrest.Matchers
                                        .containsString("NAME=DOMAIN:SCENARIO")))
                .andExpect(jsonPath("$.components.schemas.Info.properties.capabilities.type")
                        .value("array"))
                .andExpect(jsonPath("$.components.schemas.Info.properties.capabilities.description")
                        .value(org.hamcrest.Matchers.containsString("check-run request keys")));
    }


    /**
     * CDC-D1: {@code GET /api/info} serves the {@code capabilities} list on the wire under that
     * name, the six keys in their order — what the CLI's {@code --remote} probe reads
     * ({@code ctPackages}: {@code PLAN-feature-rest-report-surface} RS1c).
     */
    @Test
    void infoServesTheCapabilities() throws Exception
    {
        mvc.perform(get("/api/info")).andExpect(status().isOk())
                .andExpect(jsonPath("$.capabilities")
                        .value(org.hamcrest.Matchers.contains("collectedDates.monthNames",
                                "collectedDates.layouts", "collectedDates.unknownTokens",
                                "datasetDomains", "cdashScenarios", "ctPackages")));
    }


    /**
     * {@code PLAN-feature-rest-report-surface} RS2 (C5): {@code RuleReportRow} publishes the v2
     * rule metadata — {@code pmdaRuleId}, the declared {@code severity}, {@code relrecKey} — beside
     * its six v1 keys, the contract both web SPAs' {@code openapi.snapshot.json} carry.
     */
    @Test
    void ruleReportRowPublishesTheV2RuleMetadata() throws Exception
    {
        mvc.perform(get("/v3/api-docs")).andExpect(status().isOk())
                .andExpect(jsonPath("$.components.schemas.RuleReportRow.properties.*", hasSize(9)))
                .andExpect(jsonPath("$.components.schemas.RuleReportRow.properties.pmdaRuleId.type")
                        .value("string"))
                .andExpect(jsonPath(
                        "$.components.schemas.RuleReportRow.properties.severity.description")
                                .value(org.hamcrest.Matchers.containsString("DECLARED")))
                .andExpect(jsonPath("$.components.schemas.RuleReportRow.properties.relrecKey.type")
                        .value("string"));
    }


    /**
     * {@code PLAN-feature-rest-report-surface} RS1 (C1, C4): {@code ctPackages} is published on the
     * run request (a string array whose description states the stricter request check) and on
     * {@code RunOptions} (the store's held packages) — the contract both web SPAs'
     * {@code openapi.snapshot.json} carry.
     */
    @Test
    void ctPackagesIsPublishedOnTheRunRequestAndOnTheRunOptions() throws Exception
    {
        mvc.perform(get("/v3/api-docs")).andExpect(status().isOk())
                .andExpect(
                        jsonPath("$.components.schemas.CheckRunRequest.properties.ctPackages.type")
                                .value("array"))
                .andExpect(jsonPath(
                        "$.components.schemas.CheckRunRequest.properties.ctPackages.items.type")
                                .value("string"))
                .andExpect(jsonPath(
                        "$.components.schemas.CheckRunRequest.properties.ctPackages.description")
                                .value(org.hamcrest.Matchers.allOf(
                                        org.hamcrest.Matchers.containsString("the CLI's -ct"),
                                        org.hamcrest.Matchers.containsString("stricter"))))
                .andExpect(jsonPath("$.components.schemas.RunOptions.properties.ctPackages.type")
                        .value("array"))
                .andExpect(
                        jsonPath("$.components.schemas.RunOptions.properties.ctPackages.items.type")
                                .value("string"));
    }


    /**
     * PLAN-finding-values-record-level-only (owner Q-B, 2026-10-05): the findings row carries the
     * name-only columns as their own field. The SPA's {@code schema.d.ts} is generated from the
     * committed {@code openapi.snapshot.json} (in {@code cumba-corej-web}), so this pins the served
     * contract that snapshot mirrors by hand.
     */
    @Test
    void findingRowPublishesTheNameOnlyColumnsField() throws Exception
    {
        mvc.perform(get("/v3/api-docs")).andExpect(status().isOk())
                .andExpect(jsonPath("$.components.schemas.FindingRow.properties.columns.type")
                        .value("array"))
                .andExpect(jsonPath("$.components.schemas.FindingRow.properties.columns.items.type")
                        .value("string"))
                .andExpect(
                        jsonPath("$.components.schemas.FindingRow.properties.columns.description")
                                .value(org.hamcrest.Matchers
                                        .containsString("by name without a value")));
    }


    /**
     * PLAN-finding-values-record-level-only (P2 review LOW-3): the v2 report keys a Group finding
     * by its group variables with {@code keySource} {@code GROUP}
     * ({@code ValidationFindingLocation.GROUP_KEY_SOURCE}), so the published description names it
     * beside the four record-key tiers.
     */
    @Test
    void findingRowKeySourceDescriptionNamesGroup() throws Exception
    {
        mvc.perform(get("/v3/api-docs")).andExpect(status().isOk()).andExpect(
                jsonPath("$.components.schemas.FindingRow.properties.keySource.description")
                        .value(org.hamcrest.Matchers.containsString("SPONSOR_ID or GROUP")));
    }


    /**
     * {@code DELETE /api/checks/{id}} answers 409 while the run is in flight, and a cancelled
     * running run stays {@code RUNNING} until the engine's next cancellation check: the published
     * description tells a client to wait for a terminal status, not merely to cancel first. The
     * SPA's snapshot ({@code cumba-corej-web}) mirrors this text by hand.
     */
    @Test
    void deleteRunTellsTheClientToWaitForATerminalStatus() throws Exception
    {
        mvc.perform(get("/v3/api-docs")).andExpect(status().isOk())
                .andExpect(jsonPath("$.paths['/api/checks/{id}'].delete.description")
                        .value("Rejected (409) while the run is PENDING or RUNNING — cancel it and"
                                + " wait for a terminal status (GET /api/checks/{id}/status?waitSeconds=…):"
                                + " a cancelled running run stays RUNNING until the engine's next"
                                + " cancellation check."));
    }


    @Test
    void swaggerUiRedirects() throws Exception
    {
        mvc.perform(get("/swagger-ui.html")).andExpect(status().is3xxRedirection());
    }


    /**
     * RO-T9 (PLAN-bugfix-archive-run-options-and-remote-exit-code, RO-D9): the status and the run
     * log publish the failure kind, so the CLI and both SPAs' hand-mirrored snapshots know it.
     */
    @Test
    void theFailureKindIsPublishedOnTheStatusAndTheRunLog() throws Exception
    {
        mvc.perform(get("/v3/api-docs")).andExpect(status().isOk()).andExpect(
                jsonPath("$.components.schemas.CheckStatusResponse.properties.failureKind.enum")
                        .value(org.hamcrest.Matchers.contains("INPUT", "EXECUTION")))
                .andExpect(jsonPath(
                        "$.components.schemas.CheckStatusResponse.properties.failureKind.description")
                                .value(org.hamcrest.Matchers.containsString("exit 2")))
                .andExpect(jsonPath("$.components.schemas.RunLog.properties.failureKind.enum")
                        .value(org.hamcrest.Matchers.contains("INPUT", "EXECUTION")));
    }
}
