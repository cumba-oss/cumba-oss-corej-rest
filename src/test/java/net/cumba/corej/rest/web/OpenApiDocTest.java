package net.cumba.corej.rest.web;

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
}
