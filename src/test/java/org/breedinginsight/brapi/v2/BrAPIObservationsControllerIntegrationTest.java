/*
 * See the NOTICE file distributed with this work for additional information
 * regarding copyright ownership.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.breedinginsight.brapi.v2;

import com.google.gson.*;
import io.kowalski.fannypack.FannyPack;
import io.micronaut.context.annotation.Property;
import io.micronaut.http.HttpResponse;
import io.micronaut.http.HttpStatus;
import io.micronaut.http.MediaType;
import io.micronaut.http.client.RxHttpClient;
import io.micronaut.http.client.annotation.Client;
import io.micronaut.http.client.exceptions.HttpClientResponseException;
import io.micronaut.http.netty.cookies.NettyCookie;
import io.micronaut.test.extensions.junit5.annotation.MicronautTest;
import io.reactivex.Flowable;
import lombok.SneakyThrows;
import org.brapi.v2.model.BrAPIExternalReference;
import org.brapi.v2.model.germ.BrAPIGermplasm;
import org.brapi.v2.model.pheno.BrAPIObservation;
import org.breedinginsight.BrAPITest;
import org.breedinginsight.TestUtils;
import org.breedinginsight.api.auth.AuthenticatedUser;
import org.breedinginsight.api.model.v1.request.ProgramRequest;
import org.breedinginsight.api.model.v1.request.SpeciesRequest;
import org.breedinginsight.api.v1.controller.TestTokenValidator;
import org.breedinginsight.brapi.v2.dao.BrAPIGermplasmDAO;
import org.breedinginsight.brapps.importer.ImportTestUtils;
import org.breedinginsight.brapps.importer.model.imports.experimentObservation.ExperimentObservation;
import org.breedinginsight.dao.db.enums.DataType;
import org.breedinginsight.dao.db.tables.pojos.SpeciesEntity;
import org.breedinginsight.daos.SpeciesDAO;
import org.breedinginsight.daos.UserDAO;
import org.breedinginsight.model.*;
import org.breedinginsight.services.OntologyService;
import org.breedinginsight.services.ProgramService;
import org.breedinginsight.services.exceptions.ValidatorException;
import org.breedinginsight.services.parsers.experiment.ExperimentFileColumns;
import org.breedinginsight.services.writers.CSVWriter;
import org.jooq.DSLContext;
import org.junit.jupiter.api.*;

import javax.inject.Inject;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.time.OffsetDateTime;
import java.util.*;

import static io.micronaut.http.HttpRequest.*;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertEquals;

@MicronautTest
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
public class BrAPIObservationsControllerIntegrationTest extends BrAPITest {

    private Program program;
    private String  experimentId;
    private List<String> envIds = new ArrayList<>();
    // Use hardcoded values for more deterministic test runs and easier assertions.
    private List<Float> values = List.of(0.125F, 12.415F);
    private final List<Map<String, Object>> rows = new ArrayList<>();
    private final List<Column> columns = ExperimentFileColumns.getOrderedColumns();
    private List<Trait> traits;
    private String observationUnitId;
    private String germplasmId;
    private Program otherProgram;
    private String otherExperimentId;
    private String otherEnvId;
    private String otherObservationUnitId;
    private String otherGermplasmId;

    @Property(name = "brapi.server.reference-source")
    private String BRAPI_REFERENCE_SOURCE;
    @Inject
    private DSLContext dsl;
    @Inject
    private UserDAO userDAO;
    @Inject
    private SpeciesDAO speciesDAO;
    @Inject
    private OntologyService ontologyService;
    @Inject
    private BrAPIGermplasmDAO germplasmDAO;
    @Inject
    private ProgramService programService;

    @Inject
    @Client("/${micronaut.bi.api.version}")
    private RxHttpClient client;

    private String newExperimentWorkflowId;
    private final Gson gson = new GsonBuilder().registerTypeAdapter(OffsetDateTime.class, (JsonDeserializer<OffsetDateTime>)
                    (json, type, context) -> OffsetDateTime.parse(json.getAsString()))
            .create();

    @BeforeAll
    void setup() throws Exception {
        FannyPack fp = FannyPack.fill("src/test/resources/sql/ImportControllerIntegrationTest.sql");
        ImportTestUtils importTestUtils = new ImportTestUtils();
        newExperimentWorkflowId = importTestUtils.getExperimentWorkflowId(client, 0);
        FannyPack securityFp = FannyPack.fill("src/test/resources/sql/ProgramSecuredAnnotationRuleIntegrationTest.sql");
        FannyPack brapiFp = FannyPack.fill("src/test/resources/sql/brapi/species.sql");

        // Test User
        User testUser = userDAO.getUserByOAuthId(TestTokenValidator.TEST_USER_ORCID).orElseThrow(Exception::new);
        dsl.execute(securityFp.get("InsertSystemRoleAdmin"), testUser.getId().toString());

        // Species
        super.getBrapiDsl().execute(brapiFp.get("InsertSpecies"));
        SpeciesEntity validSpecies = speciesDAO.findAll().get(0);
        SpeciesRequest speciesRequest = SpeciesRequest.builder()
                .commonName(validSpecies.getCommonName())
                .id(validSpecies.getId())
                .build();

        // Test Program
        ProgramRequest programRequest = ProgramRequest.builder()
                .name("Test Program")
                .abbreviation("Test")
                .documentationUrl("localhost:8080")
                .objective("To test things")
                .species(speciesRequest)
                .key("TEST")
                .build();
        program = TestUtils.insertAndFetchTestProgram(gson, client, programRequest);

        dsl.execute(securityFp.get("InsertProgramRolesBreeder"), testUser.getId().toString(), program.getId());
        dsl.execute(securityFp.get("InsertSystemRoleAdmin"), testUser.getId().toString());

        // Get experiment import map
        Flowable<HttpResponse<String>> call = client.exchange(
                GET("/import/mappings?importName=ExperimentsTemplateMap")
                        .contentType(MediaType.APPLICATION_JSON)
                        .cookie(new NettyCookie("phylo-token", "test-registered-user")), String.class
        );
        HttpResponse<String> response = call.blockingFirst();
        String mappingId = JsonParser.parseString(Objects.requireNonNull(response.body())).getAsJsonObject()
                .getAsJsonObject("result")
                .getAsJsonArray("data")
                .get(0).getAsJsonObject().get("id").getAsString();

        // Add traits to program
        traits = createTraits(2);
        AuthenticatedUser user = new AuthenticatedUser(testUser.getName(), new ArrayList<>(), testUser.getId(), new ArrayList<>());
        try {
            ontologyService.createTraits(program.getId(), traits, user, false);
        } catch (ValidatorException e) {
            System.err.println(e.getErrors());
            throw e;
        }

        // Add germplasm to program
        List<BrAPIGermplasm> germplasm = createGermplasm(1);
        BrAPIExternalReference newReference = new BrAPIExternalReference();
        newReference.setReferenceSource(String.format("%s/programs", BRAPI_REFERENCE_SOURCE));
        newReference.setReferenceID(program.getId().toString());

        germplasm.forEach(germ -> germ.getExternalReferences().add(newReference));

        germplasmDAO.createBrAPIGermplasm(germplasm, program.getId(), null);

        // Make test experiment import
        Map<String, Object> row1 = makeExpImportRow("Env1");
        Map<String, Object> row2 = makeExpImportRow("Env2");

        // Add test observation data
        for (int i = 0; i < traits.size(); i++) {
            // TODO: test for sending obs data as double.
            //  A float is returned from the backend instead of double. there is a separate card to fix this.
            int valueIndex = i % values.size();  // Prevent overflow.
            row1.put(traits.get(i).getObservationVariableName(), values.get(valueIndex));
            row2.put(traits.get(i).getObservationVariableName(), values.get(valueIndex));
        }

        rows.add(row1);
        rows.add(row2);

        // Import test experiment, environments, and any observations
        JsonObject importResult = importTestUtils.uploadAndFetchWorkflow(
                writeDataToFile(rows, traits),
                null,
                true,
                client,
                program,
                mappingId,
                newExperimentWorkflowId);
        experimentId = importResult
                .get("preview").getAsJsonObject()
                .get("rows").getAsJsonArray()
                .get(0).getAsJsonObject()
                .get("trial").getAsJsonObject()
                .get("id").getAsString();
        // Add environmentIds.
        envIds.add(getEnvId(importResult, 0));
        envIds.add(getEnvId(importResult, 1));
        observationUnitId = getPreviewId(importResult, "observationUnit");
        germplasmId = germplasm.get(0).getExternalReferences().get(0).getReferenceID();

        // Second program on the same BrAPI server, with its own germplasm, experiment and observations.
        ProgramRequest otherProgramRequest = ProgramRequest.builder()
                .name("Other Program")
                .abbreviation("Other")
                .documentationUrl("localhost:8080")
                .objective("To test program scoping")
                .species(speciesRequest)
                .key("OTHER")
                .build();
        otherProgram = TestUtils.insertAndFetchTestProgram(gson, client, otherProgramRequest);
        dsl.execute(securityFp.get("InsertProgramRolesBreeder"), testUser.getId().toString(), otherProgram.getId());
        ontologyService.createTraits(otherProgram.getId(), createTraits(2), user, false);

        List<BrAPIGermplasm> otherGermplasm = createGermplasm(1);
        otherGermplasm.get(0).setGermplasmName("Germplasm 1 [OTHER-1]");
        BrAPIExternalReference otherReference = new BrAPIExternalReference();
        otherReference.setReferenceSource(String.format("%s/programs", BRAPI_REFERENCE_SOURCE));
        otherReference.setReferenceID(otherProgram.getId().toString());
        otherGermplasm.get(0).getExternalReferences().add(otherReference);
        otherGermplasmId = otherGermplasm.get(0).getExternalReferences().get(0).getReferenceID();
        germplasmDAO.createBrAPIGermplasm(otherGermplasm, otherProgram.getId(), null);

        // Both programs use the same trait names, so the rows can be reused. The trait columns were already
        // added to the file columns by the first import, so traits is null here.
        JsonObject otherImportResult = importTestUtils.uploadAndFetchWorkflow(
                writeDataToFile(rows, null),
                null,
                true,
                client,
                otherProgram,
                mappingId,
                newExperimentWorkflowId);
        otherExperimentId = getPreviewId(otherImportResult, "trial");
        otherEnvId = getEnvId(otherImportResult, 0);
        otherObservationUnitId = getPreviewId(otherImportResult, "observationUnit");
    }

    @Test
    @SneakyThrows
    public void testPostObsNotFound() {
        BrAPIObservation obs = new BrAPIObservation().observationUnitName("test");

        Flowable<HttpResponse<String>> postCall = client.exchange(
                POST(String.format("/programs/%s/brapi/v2/observations",
                        program.getId().toString()), List.of(obs))
                        .contentType(MediaType.APPLICATION_JSON)
                        .bearerAuth("test-registered-user"), String.class
        );

        HttpClientResponseException e = Assertions.assertThrows(HttpClientResponseException.class, () -> {
            HttpResponse<String> response = postCall.blockingFirst();
        });
        assertEquals(HttpStatus.NOT_FOUND, e.getStatus());
    }

    @Test
    @SneakyThrows
    public void testPutSingleObsNotFound() {
        BrAPIObservation obs = new BrAPIObservation().observationDbId(UUID.randomUUID().toString()).germplasmName("updated");

        Flowable<HttpResponse<String>> postCall = client.exchange(
                PUT(String.format("/programs/%s/brapi/v2/observations/%s",
                        program.getId().toString(), obs.getObservationUnitDbId()), obs)
                        .contentType(MediaType.APPLICATION_JSON)
                        .bearerAuth("test-registered-user"), String.class
        );

        HttpClientResponseException e = Assertions.assertThrows(HttpClientResponseException.class, () -> {
            HttpResponse<String> errorResponse = postCall.blockingFirst();
        });
        assertEquals(HttpStatus.NOT_FOUND, e.getStatus());
    }

    @Test
    @SneakyThrows
    public void testPutMultipleObsNotFound() {
        BrAPIObservation obs = new BrAPIObservation().observationDbId(UUID.randomUUID().toString()).germplasmName("updated");

        Flowable<HttpResponse<String>> postCall = client.exchange(
                PUT(String.format("/programs/%s/brapi/v2/observations",
                        program.getId().toString()), Map.of(obs.getObservationDbId(), obs))
                        .contentType(MediaType.APPLICATION_JSON)
                        .bearerAuth("test-registered-user"), String.class
        );

        HttpClientResponseException e = Assertions.assertThrows(HttpClientResponseException.class, () -> {
            HttpResponse<String> errorResponse = postCall.blockingFirst();
        });
        assertEquals(HttpStatus.NOT_FOUND, e.getStatus());
    }

    @Test
    @SneakyThrows
    public void testGetObsTableOK() {
        Flowable<HttpResponse<String>> getCall = client.exchange(
                GET(String.format("/programs/%s/brapi/v2/observations/table",
                        program.getId().toString()))
                        .contentType(MediaType.APPLICATION_JSON)
                        .bearerAuth("test-registered-user"), String.class
        );

        HttpResponse<String> response = getCall.blockingFirst();
        assertEquals(HttpStatus.OK, response.getStatus());
    }

    @Test
    public void testGetObsTableUnfilteredOnlyReturnsOwnProgram() {
        // Each program has 2 environments * 2 traits = 4 observations.
        Set<String> ouDbIds = getObsTableOUDbIds(program, "", 4);
        Set<String> otherOuDbIds = getObsTableOUDbIds(otherProgram, "", 4);
        assertTrue(Collections.disjoint(ouDbIds, otherOuDbIds), "Observations from another program were returned.");
    }

    @Test
    public void testGetObsTableIgnoresClientProgramDbId() {
        String otherProgramDbId = getBrAPIProgramDbId(otherProgram);
        assertEquals(getObsTableOUDbIds(program, "", 4), getObsTableOUDbIds(program, "?programDbId=" + otherProgramDbId, 4));
    }

    @Test
    public void testGetObsTableOwnIds() {
        getObsTableOUDbIds(program, "?studyDbId=" + envIds.get(0), 2);
        getObsTableOUDbIds(program, "?trialDbId=" + experimentId, 4);
        getObsTableOUDbIds(program, "?observationUnitDbId=" + observationUnitId, 2);
        getObsTableOUDbIds(program, "?germplasmDbId=" + germplasmId, 4);
    }

    @Test
    public void testGetObsTableForeignIdsNotFound() {
        checkObsTableError("?studyDbId=" + otherEnvId, HttpStatus.NOT_FOUND);
        checkObsTableError("?trialDbId=" + otherExperimentId, HttpStatus.NOT_FOUND);
        checkObsTableError("?observationUnitDbId=" + otherObservationUnitId, HttpStatus.NOT_FOUND);
        checkObsTableError("?germplasmDbId=" + otherGermplasmId, HttpStatus.NOT_FOUND);
    }

    @Test
    public void testGetObsTableSearchResultsDbIdNotSupported() {
        checkObsTableError("?searchResultsDbId=" + UUID.randomUUID(), HttpStatus.NOT_IMPLEMENTED);
    }

    @Test
    public void testGetObsTableGermplasmServerIds() throws Exception {
        String ownDbId = germplasmDAO.getGermplasmByUUID(germplasmId, program.getId()).getGermplasmDbId();
        String otherDbId = germplasmDAO.getGermplasmByUUID(otherGermplasmId, otherProgram.getId()).getGermplasmDbId();
        getObsTableOUDbIds(program, "?germplasmDbId=" + ownDbId, 4);
        checkObsTableError("?germplasmDbId=" + otherDbId, HttpStatus.NOT_FOUND);
    }

    @Test
    public void testGetObsTableMalformedIdsNotFound() {
        checkObsTableError("?trialDbId=abc", HttpStatus.NOT_FOUND);
        checkObsTableError("?studyDbId=abc", HttpStatus.NOT_FOUND);
    }

    private HttpResponse<String> getObsTable(Program requestProgram, String query) {
        return client.exchange(
                GET(String.format("/programs/%s/brapi/v2/observations/table%s", requestProgram.getId(), query))
                        .bearerAuth("test-registered-user"), String.class
        ).blockingFirst();
    }

    private Set<String> getObsTableOUDbIds(Program requestProgram, String query, int expectedRows) {
        JsonObject result = gson.fromJson(getObsTable(requestProgram, query).body(), JsonObject.class).getAsJsonObject("result");
        JsonArray data = result.getAsJsonArray("data");
        assertEquals(expectedRows, data.size());

        int ouIndex = -1;
        JsonArray headerRow = result.getAsJsonArray("headerRow");
        for (int i = 0; i < headerRow.size(); i++) {
            if ("observationUnitDbId".equals(headerRow.get(i).getAsString())) {
                ouIndex = i;
            }
        }
        assertTrue(ouIndex >= 0, "observationUnitDbId column not found.");

        Set<String> ouDbIds = new HashSet<>();
        for (JsonElement row : data) {
            ouDbIds.add(row.getAsJsonArray().get(ouIndex).getAsString());
        }
        return ouDbIds;
    }

    private void checkObsTableError(String query, HttpStatus expectedStatus) {
        HttpClientResponseException e = Assertions.assertThrows(HttpClientResponseException.class, () -> getObsTable(program, query));
        assertEquals(expectedStatus, e.getStatus());
    }

    private String getBrAPIProgramDbId(Program requestProgram) {
        return programService.getById(requestProgram.getId()).orElseThrow(IllegalStateException::new).getBrapiProgram().getProgramDbId();
    }

    private String getPreviewId(JsonObject result, String objectName) {
        return result
                .get("preview").getAsJsonObject()
                .get("rows").getAsJsonArray()
                .get(0).getAsJsonObject()
                .get(objectName).getAsJsonObject()
                .get("id").getAsString();
    }

    @Test
    @Disabled("Disabled until fetching of observations is implemented in BI-2506.")
    public void testGetObsListByExpId() {
        Flowable<HttpResponse<String>> call = client.exchange(
                GET(String.format("/programs/%s/brapi/v2/observations?trialDbId=%s", program.getId(), experimentId))
                        .bearerAuth("test-registered-user"),
                String.class
        );

        HttpResponse<String> response = call.blockingFirst();
        assertEquals(HttpStatus.OK, response.getStatus());
    }

    @Test
    @Disabled("Disabled until fetching of observations is implemented in BI-2506.")
    public void testGetOUById() {
        Flowable<HttpResponse<String>> call = client.exchange(
                GET(String.format("/programs/%s/brapi/v2/observations?trialDbId=%s", program.getId(), experimentId))
                        .bearerAuth("test-registered-user"),
                String.class
        );

        HttpResponse<String> response = call.blockingFirst();
        assertEquals(HttpStatus.OK, response.getStatus());

        JsonObject responseObj = gson.fromJson(response.body(), JsonObject.class);
        JsonArray observations = responseObj.getAsJsonObject("result").getAsJsonArray("data");
        JsonObject obs = observations.get(0).getAsJsonObject();

        Flowable<HttpResponse<String>> ouCall = client.exchange(
                GET(String.format("/programs/%s/brapi/v2/observations/%s", program.getId(), obs.get("observationDbId").getAsString()))
                        .bearerAuth("test-registered-user"),
                String.class
        );

        HttpResponse<String> ouResponse = ouCall.blockingFirst();
        assertEquals(HttpStatus.OK, ouResponse.getStatus());
    }

    @Test
    public void testGetObsByStudyDbId() {
        // Make a GET request to the /observations endpoint with the studyDbId query parameter.
        Flowable<HttpResponse<String>> call = client.exchange(
                GET(String.format("/programs/%s/brapi/v2/observations?studyDbId=%s", program.getId(), envIds.get(0)))
                        .bearerAuth("test-registered-user"),
                String.class
        );

        // Check for 200 OK response.
        HttpResponse<String> response = call.blockingFirst();
        assertEquals(HttpStatus.OK, response.getStatus());

        // Check that two observations were returned.
        JsonObject responseObj = gson.fromJson(response.body(), JsonObject.class);
        JsonArray observations = responseObj.getAsJsonObject("result").getAsJsonArray("data");
        assertEquals(2, observations.size());

        // Check the observation values, keep in mind the order of results is not guaranteed.
        Float value1 = observations.get(0).getAsJsonObject().get("value").getAsFloat();
        Float value2 = observations.get(1).getAsJsonObject().get("value").getAsFloat();
        assertTrue(values.contains(value1), "Observation with value " + value1 + " not found.");
        assertTrue(values.contains(value2), "Observation with value " + value2 + " not found.");
    }

    @Test
    public void testGetObsPagination() {

        // Check no pagination.
        checkPagination(null, null, HttpStatus.OK, 4, 4, 1);
        // Check page and pageSize defaults.
        checkPagination(null, 2, HttpStatus.OK, 2, 4, 2);
        checkPagination(0, null, HttpStatus.OK, 4, 4, 1);
        // Check valid pagination, including last page edge case.
        checkPagination(0, 1, HttpStatus.OK, 1, 4, 4);
        checkPagination(1, 2, HttpStatus.OK, 2, 4, 2);
        checkPagination(0, 3, HttpStatus.OK, 3, 4, 2);
        checkPagination(1, 3, HttpStatus.OK, 1, 4, 2);
        checkPagination(0, 100, HttpStatus.OK, 4, 4, 1);
        // Check invalid pagination.
        checkPagination(2, 2, HttpStatus.BAD_REQUEST, null, null, null);
        checkPagination(0, 0, HttpStatus.BAD_REQUEST, null, null, null);
        checkPagination(1, 0, HttpStatus.BAD_REQUEST, null, null, null);
        checkPagination(10, 100, HttpStatus.BAD_REQUEST, null, null, null);

    }

    private void checkPagination(Integer page, Integer pageSize, HttpStatus expectedStatus, Integer expectedSize, Integer expectedTotalCount, Integer expectedTotalPages) {
        // Build request URL.
        String requestURL = String.format("/programs/%s/brapi/v2/observations", program.getId());
        if (page != null) {
            requestURL = requestURL + "?page=" + page;
        }
        if (pageSize != null && page == null) {
            requestURL = requestURL + "?pageSize=" + pageSize;
        } else if (pageSize != null) {
            requestURL = requestURL + "&pageSize=" + pageSize;
        }

        // Make a GET request to the /observations endpoint with the supplied pagination parameters.
        Flowable<HttpResponse<String>> call = client.exchange(
                GET(requestURL).bearerAuth("test-registered-user"),
                String.class
        );

        // Check for expected response.
        try {
            HttpResponse<String> response = call.blockingFirst();
            assertEquals(expectedStatus, response.getStatus());

            // If call.blockingFirst() doesn't throw, expect a 200 OK.
            assertEquals(HttpStatus.OK, response.getStatus());

            // Parse and check body and metadata.
            JsonObject responseObj = gson.fromJson(response.body(), JsonObject.class);
            // Get metadata.
            JsonObject pagination = responseObj.getAsJsonObject("metadata").getAsJsonObject("pagination");
            assertEquals(expectedSize, pagination.get("pageSize").getAsInt());
            int expectedPage = page == null ? 0 : page;
            assertEquals(expectedPage, pagination.get("currentPage").getAsInt());
            assertEquals(expectedTotalPages, pagination.get("totalPages").getAsInt());
            assertEquals(expectedTotalCount, pagination.get("totalCount").getAsInt());
            // Get observations.
            JsonArray observations = responseObj.getAsJsonObject("result").getAsJsonArray("data");
            assertEquals(expectedSize, observations.size());

        } catch (HttpClientResponseException e) {
            // call.blockingFirst() will throw in the case of a non-200 code.
            assertEquals(expectedStatus, e.getStatus());
        }

    }

    private File writeDataToFile(List<Map<String, Object>> data, List<Trait> traits) throws IOException {
        File file = File.createTempFile("test", ".csv");

        if(traits != null) {
            traits.forEach(trait -> columns.add(
                    Column.builder()
                            .value(trait.getObservationVariableName())
                            .dataType(Column.ColumnDataType.STRING)
                            .build())
            );
        }
        ByteArrayOutputStream byteArrayOutputStream = CSVWriter.writeToCSV(columns, data);
        FileOutputStream fos = new FileOutputStream(file);
        fos.write(byteArrayOutputStream.toByteArray());

        return file;
    }

    private String getEnvId(JsonObject result, int index) {
        return result
                .get("preview").getAsJsonObject()
                .get("rows").getAsJsonArray()
                .get(index).getAsJsonObject()
                .get("study").getAsJsonObject()
                .get("brAPIObject").getAsJsonObject()
                .get("externalReferences").getAsJsonArray()
                .get(2).getAsJsonObject()
                .get("referenceId").getAsString();
    }

    private List<BrAPIGermplasm> createGermplasm(int numToCreate) {
        List<BrAPIGermplasm> germplasm = new ArrayList<>();
        for (int i = 0; i < numToCreate; i++) {
            String gid = ""+(i+1);
            BrAPIGermplasm testGermplasm = new BrAPIGermplasm();
            testGermplasm.setGermplasmName(String.format("Germplasm %s [TEST-%s]", gid, gid));
            testGermplasm.setSeedSource("Wild");
            testGermplasm.setAccessionNumber(gid);
            testGermplasm.setDefaultDisplayName(String.format("Germplasm %s", gid));
            JsonObject additionalInfo = new JsonObject();
            additionalInfo.addProperty("importEntryNumber", gid);
            additionalInfo.addProperty("breedingMethod", "Allopolyploid");
            testGermplasm.setAdditionalInfo(additionalInfo);
            List<BrAPIExternalReference> externalRef = new ArrayList<>();
            BrAPIExternalReference testReference = new BrAPIExternalReference();
            testReference.setReferenceSource(BRAPI_REFERENCE_SOURCE);
            testReference.setReferenceID(UUID.randomUUID().toString());
            externalRef.add(testReference);
            testGermplasm.setExternalReferences(externalRef);
            germplasm.add(testGermplasm);
        }

        return germplasm;
    }

    private List<Trait> createTraits(int numToCreate) {
        List<Trait> traits = new ArrayList<>();
        for (int i = 0; i < numToCreate; i++) {
            String varName = "tt_test_" + (i + 1);
            traits.add(Trait.builder()
                    .observationVariableName(varName)
                    .fullName(varName)
                    .entity("Plant " + i)
                    .attribute("height " + i)
                    .traitDescription("test")
                    .programObservationLevel(ProgramObservationLevel.builder().name("Plot").build())
                    .scale(Scale.builder()
                            .scaleName("test scale")
                            .units("test unit")
                            .dataType(DataType.NUMERICAL)
                            .validValueMin(0)
                            .validValueMax(100)
                            .build())
                    .method(Method.builder()
                            .description("test method")
                            .methodClass("test method")
                            .build())
                    .build());
        }

        return traits;
    }

    private Map<String, Object> makeExpImportRow(String environment) {
        Map<String, Object> row = new HashMap<>();
        row.put(ExperimentObservation.Columns.GERMPLASM_GID, "1");
        row.put(ExperimentObservation.Columns.TEST_CHECK, "T");
        row.put(ExperimentObservation.Columns.EXP_TITLE, "Test Exp");
        row.put(ExperimentObservation.Columns.EXP_UNIT, "Plot");
        row.put(ExperimentObservation.Columns.EXP_TYPE, "Phenotyping");
        row.put(ExperimentObservation.Columns.ENV, environment);
        row.put(ExperimentObservation.Columns.ENV_LOCATION, "Location A");
        row.put(ExperimentObservation.Columns.ENV_YEAR, "2023");
        row.put(ExperimentObservation.Columns.EXP_UNIT_ID, environment+" - a-1");
        row.put(ExperimentObservation.Columns.REP_NUM, "1");
        row.put(ExperimentObservation.Columns.BLOCK_NUM, "1");
        row.put(ExperimentObservation.Columns.ROW, "1");
        row.put(ExperimentObservation.Columns.COLUMN, "1");
        return row;
    }
}
