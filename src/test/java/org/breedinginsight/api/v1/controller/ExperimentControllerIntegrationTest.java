package org.breedinginsight.api.v1.controller;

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
import org.apache.commons.io.FileUtils;
import org.apache.commons.lang3.StringUtils;
import org.brapi.v2.model.BrAPIExternalReference;
import org.brapi.v2.model.core.BrAPIStudy;
import org.brapi.v2.model.core.BrAPITrial;
import org.brapi.v2.model.geno.BrAPISample;
import org.brapi.v2.model.germ.BrAPIGermplasm;
import org.brapi.v2.model.pheno.BrAPIObservationUnit;
import org.breedinginsight.BrAPITest;
import org.breedinginsight.TestUtils;
import org.breedinginsight.api.auth.AuthenticatedUser;
import org.breedinginsight.api.model.v1.request.ProgramRequest;
import org.breedinginsight.api.model.v1.request.SpeciesRequest;
import org.breedinginsight.brapi.v2.constants.BrAPIAdditionalInfoFields;
import org.breedinginsight.brapi.v2.dao.BrAPIGermplasmDAO;
import org.breedinginsight.brapi.v2.dao.BrAPIObservationUnitDAO;
import org.breedinginsight.brapi.v2.dao.BrAPIStudyDAO;
import org.breedinginsight.brapi.v2.services.BrAPITrialService;
import org.breedinginsight.brapps.importer.ImportTestUtils;
import org.breedinginsight.brapps.importer.model.exports.FileType;
import org.breedinginsight.brapps.importer.model.imports.experimentObservation.ExperimentObservation;
import org.breedinginsight.brapps.importer.model.imports.sample.SampleSubmissionImport;
import org.breedinginsight.brapps.importer.services.ExternalReferenceSource;
import org.breedinginsight.dao.db.enums.DataType;
import org.breedinginsight.dao.db.tables.daos.RoleDao;
import org.breedinginsight.dao.db.tables.pojos.ProgramUserRoleEntity;
import org.breedinginsight.dao.db.tables.pojos.RoleEntity;
import org.breedinginsight.dao.db.tables.pojos.SpeciesEntity;
import org.breedinginsight.daos.ProgramDAO;
import org.breedinginsight.daos.ProgramUserDAO;
import org.breedinginsight.daos.SpeciesDAO;
import org.breedinginsight.daos.UserDAO;
import org.breedinginsight.model.*;
import org.breedinginsight.services.OntologyService;
import org.breedinginsight.services.exceptions.ValidatorException;
import org.breedinginsight.services.parsers.ParsingException;
import org.breedinginsight.services.parsers.experiment.ExperimentFileColumns;
import org.breedinginsight.services.writers.CSVWriter;
import org.breedinginsight.utilities.DatasetUtil;
import org.breedinginsight.utilities.FileUtil;
import org.breedinginsight.utilities.Utilities;
import org.jooq.DSLContext;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tech.tablesaw.api.ColumnType;
import tech.tablesaw.api.Row;
import tech.tablesaw.api.Table;

import javax.inject.Inject;
import java.io.*;
import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.*;
import java.util.stream.Collectors;

import static io.micronaut.http.HttpRequest.*;
import static org.breedinginsight.api.v1.controller.ExperimentController.DELETE_SAMPLE_SUBMISSION_NOT_ALLOWED_ERROR_MESSAGE;
import static org.junit.Assert.assertNotEquals;
import static org.junit.jupiter.api.Assertions.*;

@MicronautTest
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public class ExperimentControllerIntegrationTest extends BrAPITest {

    private Program program;
    private String experimentId;
    private List<String> envIds = new ArrayList<>();
    private final List<Map<String, Object>> rows = new ArrayList<>();
    private final List<Column> columns = ExperimentFileColumns.getOrderedColumns();
    private List<Trait> traits;
    private User testUser;
    private User otherTestUser;
    private String mappingId;
    private final String experimentTitle = "Test Exp";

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
    private BrAPITrialService experimentService;
    @Inject
    private BrAPIGermplasmDAO germplasmDAO;
    @Inject
    private ProgramUserDAO programUserDAO;
    @Inject
    private RoleDao roleDao;
    @Inject
    private BrAPITrialService brAPITrialService;
    @Inject
    private BrAPIStudyDAO brAPIStudyDAO;
    @Inject
    private BrAPIObservationUnitDAO observationUnitDAO;

    @Inject
    @Client("/${micronaut.bi.api.version}")
    private RxHttpClient client;

    private String newExperimentWorkflowId;
    private final Gson gson = new GsonBuilder().registerTypeAdapter(OffsetDateTime.class, (JsonDeserializer<OffsetDateTime>)
            (json, type, context) -> OffsetDateTime.parse(json.getAsString()))
            .create();
    @Inject
    private ProgramDAO programDAO;

    @BeforeAll
    void setup() throws Exception {
        FannyPack fp = FannyPack.fill("src/test/resources/sql/ImportControllerIntegrationTest.sql");
        ImportTestUtils importTestUtils = new ImportTestUtils();
        newExperimentWorkflowId = importTestUtils.getExperimentWorkflowId(client, 0);
        FannyPack securityFp = FannyPack.fill("src/test/resources/sql/ProgramSecuredAnnotationRuleIntegrationTest.sql");
        FannyPack brapiFp = FannyPack.fill("src/test/resources/sql/brapi/species.sql");

        // Test User
        testUser = userDAO.getUserByOAuthId(TestTokenValidator.TEST_USER_ORCID).orElseThrow(Exception::new);
        otherTestUser = userDAO.getUserByOAuthId(TestTokenValidator.OTHER_TEST_USER_ORCID).orElseThrow(Exception::new);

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
        mappingId = JsonParser.parseString(Objects.requireNonNull(response.body())).getAsJsonObject()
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

        String brapiProgramDbId = programDAO.getProgramBrAPI(program).getProgramDbId();

        // Add germplasm to program
        List<BrAPIGermplasm> germplasm = createGermplasm(1, brapiProgramDbId);
        BrAPIExternalReference newReference = new BrAPIExternalReference();
        newReference.setReferenceSource(String.format("%s/programs", BRAPI_REFERENCE_SOURCE));
        newReference.setReferenceID(program.getId().toString());

        germplasm.forEach(germ -> germ.getExternalReferences().add(newReference));

        germplasmDAO.createBrAPIGermplasm(germplasm, program.getId(), null);

        // Make test experiment import
        Map<String, Object> row1 = makeExpImportRow(experimentTitle, "Env1");
        Map<String, Object> row2 = makeExpImportRow(experimentTitle, "Env2");

        // Add test observation data
        for (Trait trait : traits) {
            Random random = new Random();

            // TODO: test for sending obs data as double.
            //  A float is returned from the backend instead of double. there is a separate card to fix this.
            // Double val1 = Math.random();

            Float val1 = random.nextFloat();
            row1.put(trait.getObservationVariableName(), val1);
        }

        rows.add(row1);
        rows.add(row2);

        // Import test experiment, environments, and any observations
        importTestUtils.uploadAndFetchWorkflow(
                writeDataToFile(rows, traits),
                null,
                true,
                client,
                program,
                mappingId,
                newExperimentWorkflowId);

        BrAPITrial trial = brAPITrialService.getTrialsByProgramId(program.getId()).get(0);

        experimentId = trial.getTrialDbId();

        envIds.clear();
        brAPIStudyDAO.getStudies(program.getId())
                .stream()
                .sorted(Comparator.comparing(BrAPIStudy::getStudyName))
                .forEach(study -> envIds.add(study.getStudyDbId()));
    }

    // Create an experiment with no observations.
    private String uploadExperimentWithoutObs() throws Exception {
        return uploadExperimentWithoutObs("Without Obs", "Plot");
    }

    private String uploadExperimentWithoutObs(String title, String expUnit) throws Exception {
        return uploadExperimentWithoutObs(program, title, expUnit);
    }

    private String uploadExperimentWithoutObs(Program targetProgram, String title, String expUnit) throws Exception {
        ImportTestUtils importTestUtils = new ImportTestUtils();
        List<Map<String, Object>> expRows = new ArrayList<>();

        // Make test experiment import.
        String envBase = title.replaceAll("\\s+", "");
        Map<String, Object> row1 = makeExpImportRow(title, envBase + "1", expUnit);
        Map<String, Object> row2 = makeExpImportRow(title, envBase + "2", expUnit);

        expRows.add(row1);
        expRows.add(row2);

        // Import test experiment, environments.
        importTestUtils.uploadAndFetchWorkflow(
                writeDataToFile(expRows, null),
                null,
                true,
                client,
                targetProgram,
                mappingId,
                newExperimentWorkflowId);

        BrAPITrial trial = brAPITrialService.getTrialsByProgramId(targetProgram.getId())
                .stream()
                .filter(t -> t.getTrialName().equals(title))
                .findFirst()
                .orElseThrow();

        return trial.getTrialDbId();
    }

    /**
     * Tests all 18 permutations of
     * 3 formats: [CSV, XLS, XLSX],
     * 3 env query param options: [None, 1, 2],
     * 2 timestamp options [with, without].
     * @param includeTimestamps when true, timestamp columns are requested.
     * @param extension the file extension requested.
     * @param numberOfEnvsRequested 0 -> no env params sent, >= 1 -> requested number of envIds sent as query params.
   */
    @ParameterizedTest
    @CsvSource(value = {
            "true,CSV,0", "false,CSV,0",
            "true,XLS,0", "false,XLS,0",
            "true,XLSX,0", "false,XLSX,0",
            "true,CSV,1", "false,CSV,1",
            "true,XLS,1", "false,XLS,1",
            "true,XLSX,1", "false,XLSX,1",
            "true,CSV,2", "false,CSV,2",
            "true,XLS,2", "false,XLS,2",
            "true,XLSX,2", "false,XLSX,2",})
    @SneakyThrows
    void downloadDatasets(boolean includeTimestamps, String extension, int numberOfEnvsRequested) {
        // How many columns are expected in the output?
        int expectedColNumber = columns.size() + 1; //Need to account for ObsUnitID column which is present in export but not import
        if (includeTimestamps) {
            expectedColNumber += traits.size();
        }
        // Temporary directory to extract zip into, test will clean up after use.
        String tempDir = "./zip_temp_dir/";
        // If more than 1 envId is sent as a query param, a zip file is expected response.
        boolean zipExpected = numberOfEnvsRequested > 1;
        // Download test experiment
        String envParam = "all=true";
        if (numberOfEnvsRequested > 0) {
            // Build environment query param with 1 or all envIds.
            String envs = numberOfEnvsRequested == 1 ? envIds.get(0) : String.join(",", envIds);
            envParam = "environments=" + envs;
        }
        // Get datasetId to include in export request.
        String datasetId = experimentService.getDatasetsMetadata(program, UUID.fromString(experimentId)).stream().findFirst().get().getId().toString();
        Flowable<HttpResponse<byte[]>> call = client.exchange(
                GET(String.format("/programs/%s/experiments/%s/export?includeTimestamps=%s&%s&fileExtension=%s&datasetId=%s",
                        program.getId().toString(), experimentId, includeTimestamps, envParam, extension, datasetId))
                        .cookie(new NettyCookie("phylo-token", "test-registered-user")), byte[].class
        );
        HttpResponse<byte[]> response = call.blockingFirst();

        // Assert 200 response
        assertEquals(HttpStatus.OK, response.getStatus());

        ByteArrayInputStream bodyStream = new ByteArrayInputStream(Objects.requireNonNull(response.body()));

        // Assert file format fidelity
        Map<String, String> mediaTypeByExtension = new HashMap<>();
        mediaTypeByExtension.put("CSV", FileType.CSV.getMimeType());
        mediaTypeByExtension.put("XLS", FileType.XLS.getMimeType());
        mediaTypeByExtension.put("XLSX", FileType.XLSX.getMimeType());
        mediaTypeByExtension.put("ZIP", FileType.ZIP.getMimeType());
        String downloadMediaType = response.getHeaders().getContentType().orElseThrow(Exception::new);
        // If zip is expected, check that it is indeed a zip file, then unzip and check each file.
        if (zipExpected) {
            assertEquals(FileType.ZIP.getMimeType(), downloadMediaType);
            // Unzip into tempDir.
            TestUtils.unzipFile(bodyStream, tempDir);

            for (File file : Objects.requireNonNull(new File(tempDir).listFiles())) {
                FileInputStream fileStream = new FileInputStream(file);
                // Filter rows based on env in file name.
                List<Map<String, Object>> filteredRows = rows.stream()
                        .filter(row -> file.getName().contains(row.get(ExperimentObservation.Columns.ENV).toString()))
                        .collect(Collectors.toList());
                parseAndCheck(fileStream, extension, true, filteredRows, includeTimestamps, expectedColNumber, "Plot ObsUnitID", filteredRows.size());
            }
        }
        else {
            assertEquals(mediaTypeByExtension.get(extension), downloadMediaType);
            // All (both) rows when 0 or 2 envs sent, first row when 1 env sent as query param.
            List<Map<String, Object>> filteredRows = numberOfEnvsRequested == 1 ? List.of(rows.get(0)) : rows;
            parseAndCheck(bodyStream, extension, numberOfEnvsRequested > 0, filteredRows, includeTimestamps, expectedColNumber, "Plot ObsUnitID", filteredRows.size());
        }
        // Remove temp directory after each test run.
        FileUtils.deleteDirectory(new File(tempDir));
    }

    /**
     * Tests creating and subsequently downloading a sub-entity dataset.
     * It also ensures no regressions with the top-level dataset download are introduced by the sub-entity features.
     */
    @ParameterizedTest
    @CsvSource(value = {"CSV", "XLSX", "XLS"})
    @SneakyThrows
    void downloadSubEntityDataset(String extension) {
        Program subEntityProgram = createSeededProgram("SubEntity Download");
        String subEntityExperimentTitle = "SubEntity Download " + extension;
        List<Map<String, Object>> topLevelRows = buildObservedRows(subEntityExperimentTitle);
        String subEntityExperimentId = uploadExperimentWithObs(subEntityProgram, subEntityExperimentTitle, topLevelRows);
        String plantDatasetName = "plant" + extension.toLowerCase(Locale.ROOT);
        String plantObservationLevel = StringUtils.capitalize(plantDatasetName);

        // Create sub-entity dataset.
        Flowable<HttpResponse<byte[]>> postCall = client.exchange(
                POST(String.format("/programs/%s/experiments/%s/dataset",
                                subEntityProgram.getId().toString(), subEntityExperimentId),
                        String.format("{\"name\":\"%s\",\"repeatedMeasures\":3}", plantDatasetName))
                        .cookie(new NettyCookie("phylo-token", "test-registered-user")),
                byte[].class);
        HttpResponse<byte[]> postResponse = postCall.blockingFirst();

        // Assert 200 response
        assertEquals(HttpStatus.OK, postResponse.getStatus());

        // Get top-level datasetId to include in export request.
        BrAPITrial experiment = experimentService.getTrialDataByUUID(subEntityProgram.getId(), UUID.fromString(subEntityExperimentId), false);
        String topLevelDatasetId = DatasetUtil.getTopLevelDataset(experiment).getId().toString();
        Flowable<HttpResponse<byte[]>> topLevelExportCall = client.exchange(
                GET(String.format("/programs/%s/experiments/%s/export?all=true&includeTimestamps=false&fileExtension=%s&datasetId=%s",
                        subEntityProgram.getId().toString(), subEntityExperimentId, extension, topLevelDatasetId))
                        .cookie(new NettyCookie("phylo-token", "test-registered-user")), byte[].class
        );
        HttpResponse<byte[]> topLevelResponse = topLevelExportCall.blockingFirst();

        // Assert 200 response
        assertEquals(HttpStatus.OK, topLevelResponse.getStatus());

        // Assert file format fidelity
        Map<String, String> mediaTypeByExtension = new HashMap<>();
        mediaTypeByExtension.put("CSV", FileType.CSV.getMimeType());
        mediaTypeByExtension.put("XLS", FileType.XLS.getMimeType());
        mediaTypeByExtension.put("XLSX", FileType.XLSX.getMimeType());
        String downloadMediaType = topLevelResponse.getHeaders().getContentType().orElseThrow(Exception::new);
        assertEquals(mediaTypeByExtension.get(extension), downloadMediaType);

        // Check file contents.
        ByteArrayInputStream bodyStream = new ByteArrayInputStream(Objects.requireNonNull(topLevelResponse.body()));
        parseAndCheck(
                bodyStream,
                extension,
                false,
                topLevelRows,
                false,
                getExpectedExportColumnCount(false, traits.size(), false),
                "Plot ObsUnitID",
                topLevelRows.size()
        );

        // Make sub-entity dataset export request.
        String plantDatasetId = DatasetUtil.getDatasetIdByNameFromJson(experiment.getAdditionalInfo().getAsJsonArray("datasets"), plantDatasetName);
        Flowable<HttpResponse<byte[]>> plantExportCall = client.exchange(
                GET(String.format("/programs/%s/experiments/%s/export?all=true&includeTimestamps=false&fileExtension=%s&datasetId=%s",
                        subEntityProgram.getId().toString(), subEntityExperimentId, extension, plantDatasetId))
                        .cookie(new NettyCookie("phylo-token", "test-registered-user")), byte[].class
        );
        HttpResponse<byte[]> plantResponse = plantExportCall.blockingFirst();

        // Assert 200 response
        assertEquals(HttpStatus.OK, plantResponse.getStatus());

        // Assert file format fidelity
        assertEquals(mediaTypeByExtension.get(extension), plantResponse.getHeaders().getContentType().orElseThrow(Exception::new));

        // The expected contents of the exported Plant dataset (3 sub-obs units for each top-level unit were requested).
        List<Map<String, Object>> plantRows = buildSubEntityRows(topLevelRows, plantObservationLevel, 3);

        // Check file contents.
        ByteArrayInputStream plantBodyStream = new ByteArrayInputStream(Objects.requireNonNull(plantResponse.body()));
        parseAndCheck(
                plantBodyStream,
                extension,
                false,
                plantRows,
                false,
                getExpectedExportColumnCount(true, experimentService.getDatasetObsVars(plantDatasetId, subEntityProgram).size(), false),
                plantObservationLevel + " ObsUnitID",
                plantRows.size()
        );
    }

    @Test
    public void createSubEntityDatasetRejectsExpUnitNameAlreadyUsedInSameExperiment() throws Exception {
        Program testProgram = createSeededProgram("Reject Already Used");
        String plantExperimentId = uploadExperimentWithoutObs(testProgram, "Plant Same Experiment", "Plant");

        Flowable<HttpResponse<String>> call = client.exchange(
                POST(String.format("/programs/%s/experiments/%s/dataset", testProgram.getId(), plantExperimentId),
                        "{\"name\":\"Plant\",\"repeatedMeasures\":2}")
                        .contentType(MediaType.APPLICATION_JSON)
                        .cookie(new NettyCookie("phylo-token", "test-registered-user")),
                String.class
        );

        HttpClientResponseException e = assertThrows(HttpClientResponseException.class, call::blockingFirst);
        assertEquals(HttpStatus.CONFLICT, e.getStatus());
    }

    @Test
    public void createSubEntityDatasetAllowsExpUnitNameUsedInOtherExperiment() throws Exception {
        Program testProgram = createSeededProgram("Allow Other Experiment");
        uploadExperimentWithoutObs(testProgram, "Plant Source Experiment", "Plant");
        String recipientExperimentId = uploadExperimentWithoutObs(testProgram, "Plot Recipient Experiment", "Plot");

        Flowable<HttpResponse<String>> call = client.exchange(
                POST(String.format("/programs/%s/experiments/%s/dataset", testProgram.getId(), recipientExperimentId),
                        "{\"name\":\"Plant\",\"repeatedMeasures\":2}")
                        .contentType(MediaType.APPLICATION_JSON)
                        .cookie(new NettyCookie("phylo-token", "test-registered-user")),
                String.class
        );

        HttpResponse<String> response = call.blockingFirst();
        assertEquals(HttpStatus.OK, response.getStatus());
    }

    @Test
    public void createSubEntityDatasetForbiddenForExperimentalCollaborator() throws Exception {
        // add otherTestUser to the program as an Experimental Collaborator
        FannyPack securityFp = FannyPack.fill("src/test/resources/sql/ProgramSecuredAnnotationRuleIntegrationTest.sql");
        dsl.execute(securityFp.get("InsertProgramRolesExperimentalCollaborator"), otherTestUser.getId().toString(), program.getId());

        // add that user to this experiment as a collaborator
        JsonObject requestBody = new JsonObject();
        requestBody.addProperty("userId", otherTestUser.getId().toString());

        Flowable<HttpResponse<String>> collaboratorCall = client.exchange(
                POST(String.format("/programs/%s/experiments/%s/collaborators", program.getId().toString(), experimentId), requestBody.toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .cookie(new NettyCookie("phylo-token", "test-registered-user")),
                String.class
        );
        HttpResponse<String> collaboratorResponse = collaboratorCall.blockingFirst();
        assertEquals(HttpStatus.OK, collaboratorResponse.getStatus());

        JsonObject collaboratorResult = JsonParser.parseString(collaboratorResponse.body()).getAsJsonObject().getAsJsonObject("result");
        String collaboratorId = collaboratorResult.get("id").getAsString();

        // collaborator should be blocked from creating sub-entity datasets directly
        Flowable<HttpResponse<String>> call = client.exchange(
                POST(String.format("/programs/%s/experiments/%s/dataset", program.getId(), experimentId),
                        "{\"name\":\"Plant\",\"repeatedMeasures\":2}")
                        .contentType(MediaType.APPLICATION_JSON)
                        .cookie(new NettyCookie("phylo-token", "other-registered-user")),
                String.class
        );

        HttpClientResponseException e = assertThrows(HttpClientResponseException.class, call::blockingFirst);
        assertEquals(HttpStatus.FORBIDDEN, e.getStatus());

        // cleanup collaborator record
        Flowable<HttpResponse<String>> deleteCall = client.exchange(
                DELETE(String.format("/programs/%s/experiments/%s/collaborators/%s", program.getId().toString(), experimentId, collaboratorId))
                        .contentType(MediaType.APPLICATION_JSON)
                        .cookie(new NettyCookie("phylo-token", "test-registered-user")),
                String.class
        );
        HttpResponse<String> deleteResponse = deleteCall.blockingFirst();
        assertEquals(HttpStatus.OK, deleteResponse.getStatus());

        // cleanup program user role
        dsl.execute(securityFp.get("DeleteProgramUser"), otherTestUser.getId().toString());
    }

    @Test
    public void recommendedSubEntityDatasetNamesIncludeExpUnitNamesFromOtherExperiments() throws Exception {
        Program testProgram = createSeededProgram("Recommended Names");
        uploadExperimentWithoutObs(testProgram, "Plant Autocomplete Source", "Plant");
        String recipientExperimentId = uploadExperimentWithoutObs(testProgram, "Autocomplete Recipient", "Plot");

        List<String> recommendedNames = getRecommendedSubEntityDatasetNames(testProgram, recipientExperimentId);

        assertTrue(recommendedNames.stream().anyMatch(name -> name.equalsIgnoreCase("plant")));
        assertFalse(recommendedNames.stream().anyMatch(name -> name.equalsIgnoreCase("plot")));
    }

    @Test
    public void recommendedSubEntityDatasetNamesDeDuplicateExpUnitAndSubUnitNamesAcrossExperiments() throws Exception {
        Program testProgram = createSeededProgram("Dedup Across Experiments");
        uploadExperimentWithoutObs(testProgram, "Plant Exp Unit Source", "Plant");
        String subEntitySourceExperimentId = uploadExperimentWithoutObs(testProgram, "Plant Sub Unit Source", "Plot");
        String recipientExperimentId = uploadExperimentWithoutObs(testProgram, "Plant Unique Recipient", "Plot");

        Flowable<HttpResponse<String>> postCall = client.exchange(
                POST(String.format("/programs/%s/experiments/%s/dataset", testProgram.getId(), subEntitySourceExperimentId),
                        "{\"name\":\"Plant\",\"repeatedMeasures\":2}")
                        .contentType(MediaType.APPLICATION_JSON)
                        .cookie(new NettyCookie("phylo-token", "test-registered-user")),
                String.class
        );
        HttpResponse<String> postResponse = postCall.blockingFirst();
        assertEquals(HttpStatus.OK, postResponse.getStatus());

        List<String> recommendedNames = getRecommendedSubEntityDatasetNames(testProgram, recipientExperimentId);

        assertEquals(1L, recommendedNames.stream().filter(name -> name.equalsIgnoreCase("plant")).count());
    }

    /**
     * Tests for Experimental Collaborator endpoints
     */

    /**
     * Create Experimental Collaborator Invalid Id
     *   GIVEN POST /v1/programs/{programId}/experiments/{experimentId}/collaborators
     *   WHEN an invalid id is passed in the body of the request
     *   THEN response should be 404
     */
    @Test
    public void postExperimentalCollaboratorsInvalidId() {
        JsonObject requestBody = new JsonObject();
        requestBody.addProperty("programUserId", "f47ac10b-58cc-4372-a567-0e02b2c3d479");

        Flowable<HttpResponse<String>> call = client.exchange(
                POST(String.format("/programs/%s/experiments/%s/collaborators", program.getId().toString(), experimentId), requestBody.toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .cookie(new NettyCookie("phylo-token", "test-registered-user")), String.class
        );

        HttpClientResponseException e = Assertions.assertThrows(HttpClientResponseException.class, () -> {
            HttpResponse<String> response = call.blockingFirst();
        });

        assertEquals(HttpStatus.NOT_FOUND, e.getStatus());
    }

    /**
     * Create and Delete Experimental Collaborator
     */
    @Test
    public void postAndDeleteExperimentalCollaborator() {

        RoleEntity roleEntity = roleDao.fetchByDomain("Experimental Collaborator").get(0);

        ProgramUserRoleEntity programUserEntity = ProgramUserRoleEntity.builder()
                .userId(otherTestUser.getId())
                .programId(program.getId())
                .roleId(roleEntity.getId())
                .createdBy(testUser.getId())
                .updatedBy(testUser.getId())
                .build();

        programUserDAO.insert(programUserEntity);
        ProgramUser programUser = programUserDAO.getProgramUser(program.getId(), otherTestUser.getId());

        JsonObject requestBody = new JsonObject();
        requestBody.addProperty("userId", otherTestUser.getId().toString());

        Flowable<HttpResponse<String>> call = client.exchange(
                POST(String.format("/programs/%s/experiments/%s/collaborators", program.getId().toString(), experimentId), requestBody.toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .cookie(new NettyCookie("phylo-token", "test-registered-user")), String.class
        );
        HttpResponse<String> response = call.blockingFirst();

        assertEquals(HttpStatus.OK, response.getStatus());

        JsonObject result = JsonParser.parseString(response.body()).getAsJsonObject().getAsJsonObject("result");
        String id = result.get("id").getAsString();
        Assertions.assertNotEquals(null, id);

        // check count = 1
        call = client.exchange(
                GET(String.format("/programs/%s/experiments/%s/collaborators?active=true", program.getId().toString(), experimentId))
                        .contentType(MediaType.APPLICATION_JSON)
                        .cookie(new NettyCookie("phylo-token", "test-registered-user")), String.class
        );
        response = call.blockingFirst();

        assertEquals(HttpStatus.OK, response.getStatus());

        result = JsonParser.parseString(response.body()).getAsJsonObject().getAsJsonObject("result");
        JsonArray data = result.getAsJsonArray("data");
        assertEquals(1, data.size());
        JsonObject collaborator = data.get(0).getAsJsonObject();

        assertNotEquals(collaborator.get("collaboratorId").getAsString(),null, "Expected not null for collaboratorId");
        assertEquals(collaborator.get("userId").getAsString(), otherTestUser.getId().toString(), "Unexpected userId");
        assertEquals(collaborator.get("name").getAsString(), otherTestUser.getName(), "Unexpected name");
        assertEquals(collaborator.get("email").getAsString(), otherTestUser.getEmail(), "Unexpected email");
        assertEquals(collaborator.get("active").getAsBoolean(), true, "Unexpected active status");

        // now delete
        call = client.exchange(
                DELETE(String.format("/programs/%s/experiments/%s/collaborators/%s", program.getId().toString(), experimentId, id))
                        .contentType(MediaType.APPLICATION_JSON)
                        .cookie(new NettyCookie("phylo-token", "test-registered-user")), String.class
        );

        response = call.blockingFirst();
        assertEquals(HttpStatus.OK, response.getStatus());

        // check count = 0
        call = client.exchange(
                GET(String.format("/programs/%s/experiments/%s/collaborators?active=true", program.getId().toString(), experimentId))
                        .contentType(MediaType.APPLICATION_JSON)
                        .cookie(new NettyCookie("phylo-token", "test-registered-user")), String.class
        );
        response = call.blockingFirst();

        assertEquals(HttpStatus.OK, response.getStatus());

        result = JsonParser.parseString(response.body()).getAsJsonObject().getAsJsonObject("result");
        data = result.getAsJsonArray("data");
        assertEquals(0, data.size());

        // clean up
        programUserDAO.deleteProgramUserRoles(program.getId(), otherTestUser.getId());

    }

    /**
     * Get Experimental Collaborators None
     *   GIVEN GET /v1/programs/{programId}/experiments/{experimentId}/collaborators?active=true|false
     *   WHEN no users have been added as experiment collaborators
     *   AND no program users with Experimental Collaborator role exist in program
     *   THEN response should be an empty array regardless of active query parameter value
     *
     *   test-registered-user has Program Administration role in program
     */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    public void getExperimentalCollaboratorsNone(boolean active) {

        Flowable<HttpResponse<String>> call = client.exchange(
                GET(String.format("/programs/%s/experiments/%s/collaborators?active=%s", program.getId().toString(), experimentId, active))
                        .contentType(MediaType.APPLICATION_JSON)
                        .cookie(new NettyCookie("phylo-token", "test-registered-user")), String.class
        );
        HttpResponse<String> response = call.blockingFirst();

        assertEquals(HttpStatus.OK, response.getStatus());

        JsonObject result = JsonParser.parseString(response.body()).getAsJsonObject().getAsJsonObject("result");
        JsonArray data = result.getAsJsonArray("data");
        assertEquals(0, data.size());
    }

    /**
     * Get Experimental Collaborators No Active
     *   GIVEN GET /v1/programs/{programId}/experiments/{experimentId}/collaborators?active=true|false
     *   WHEN no users have been added as experiment collaborators
     *   AND one or more program users with Experimental Collaborator role exist in program
     *   THEN response should be:
     *      empty array when active=true
     *      array with program user when active=false
     */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    public void getExperimentalCollaboratorsNoActive(boolean active) {

        // add a program user with the experimental collaborator role
        FannyPack securityFp = FannyPack.fill("src/test/resources/sql/ProgramSecuredAnnotationRuleIntegrationTest.sql");
        dsl.execute(securityFp.get("InsertProgramRolesExperimentalCollaborator"), otherTestUser.getId().toString(), program.getId());

        ProgramUser programUser = programUserDAO.getProgramUser(program.getId(), otherTestUser.getId());

        Flowable<HttpResponse<String>> call = client.exchange(
                GET(String.format("/programs/%s/experiments/%s/collaborators?active=%s", program.getId().toString(), experimentId, active))
                        .contentType(MediaType.APPLICATION_JSON)
                        .cookie(new NettyCookie("phylo-token", "test-registered-user")), String.class
        );
        HttpResponse<String> response = call.blockingFirst();

        assertEquals(HttpStatus.OK, response.getStatus());

        JsonObject result = JsonParser.parseString(response.body()).getAsJsonObject().getAsJsonObject("result");
        JsonArray data = result.getAsJsonArray("data");

        if (active) {
            assertEquals(0, data.size());
        } else {
            assertEquals(1, data.size());
            JsonObject collaborator = data.get(0).getAsJsonObject();
            assertNull(collaborator.get("collaboratorId"), "Expected null for id");
            assertEquals(collaborator.get("userId").getAsString(), otherTestUser.getId().toString(), "Unexpected userId");
            assertEquals(collaborator.get("name").getAsString(), otherTestUser.getName(), "Unexpected name");
            assertEquals(collaborator.get("email").getAsString(), otherTestUser.getEmail(), "Unexpected email");
            assertEquals(collaborator.get("active").getAsBoolean(), false, "Unexpected active status");
        }

        // delete program user from setup
        // NOTE: if test fails this may not be run and could impact other tests results
        dsl.execute(securityFp.get("DeleteProgramUser"), otherTestUser.getId().toString());

    }

    /**
     * Get Experimental Collaborators Active
     *   GIVEN GET /v1/programs/{programId}/experiments/{experimentId}/collaborators?active=true|false
     *   WHEN program user has been added to experiment as collaborator
     *   AND program user with Experimental Collaborator role exists in program
     *   THEN response should be:
     *      array with program user when active=true
     *      empty array when active=false
     */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    public void getExperimentalCollaboratorsActive(boolean active) {
        // add a program user with the experimental collaborator role
        FannyPack securityFp = FannyPack.fill("src/test/resources/sql/ProgramSecuredAnnotationRuleIntegrationTest.sql");
        dsl.execute(securityFp.get("InsertProgramRolesExperimentalCollaborator"), otherTestUser.getId().toString(), program.getId());

        // add user as experimental collaborator
        JsonObject requestBody = new JsonObject();
        requestBody.addProperty("userId", otherTestUser.getId().toString());

        Flowable<HttpResponse<String>> call = client.exchange(
                POST(String.format("/programs/%s/experiments/%s/collaborators", program.getId().toString(), experimentId), requestBody.toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .cookie(new NettyCookie("phylo-token", "test-registered-user")), String.class
        );
        HttpResponse<String> response = call.blockingFirst();

        assertEquals(HttpStatus.OK, response.getStatus());

        JsonObject result = JsonParser.parseString(response.body()).getAsJsonObject().getAsJsonObject("result");
        String id = result.get("id").getAsString();
        Assertions.assertNotEquals(null, id);

        // get experimental collaborators
        call = client.exchange(
                GET(String.format("/programs/%s/experiments/%s/collaborators?active=%s", program.getId().toString(), experimentId, active))
                        .contentType(MediaType.APPLICATION_JSON)
                        .cookie(new NettyCookie("phylo-token", "test-registered-user")), String.class
        );
        response = call.blockingFirst();

        assertEquals(HttpStatus.OK, response.getStatus());

        result = JsonParser.parseString(response.body()).getAsJsonObject().getAsJsonObject("result");
        JsonArray data = result.getAsJsonArray("data");

        if (active) {
            assertEquals(1, data.size());
        } else {
            assertEquals(0, data.size());
        }

        // cleanup - delete collaborator
        call = client.exchange(
                DELETE(String.format("/programs/%s/experiments/%s/collaborators/%s", program.getId().toString(), experimentId, id))
                        .contentType(MediaType.APPLICATION_JSON)
                        .cookie(new NettyCookie("phylo-token", "test-registered-user")), String.class
        );

        response = call.blockingFirst();
        assertEquals(HttpStatus.OK, response.getStatus());

        // delete program user from setup
        // NOTE: if test fails this may not be run and could impact other tests results
        dsl.execute(securityFp.get("DeleteProgramUser"), otherTestUser.getId().toString());
    }

    /**
     * Get Experimental Collaborators Deactivated from Program
     *   GIVEN GET /v1/programs/{programId}/experiments/{experimentId}/collaborators?active=true|false
     *   WHEN program user has been added to experiment as collaborator
     *   AND after being added as a collaborator, program user is deactivated from program
     *   THEN response should be empty array regardless of active query parameter value (assumes single user)
     */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    public void getExperimentalCollaboratorsDeactivated(boolean active) {
        // add a program user with the experimental collaborator role
        FannyPack securityFp = FannyPack.fill("src/test/resources/sql/ProgramSecuredAnnotationRuleIntegrationTest.sql");
        dsl.execute(securityFp.get("InsertProgramRolesExperimentalCollaborator"), otherTestUser.getId().toString(), program.getId());

        // add user as experimental collaborator
        JsonObject requestBody = new JsonObject();
        requestBody.addProperty("userId", otherTestUser.getId().toString());

        Flowable<HttpResponse<String>> call = client.exchange(
                POST(String.format("/programs/%s/experiments/%s/collaborators", program.getId().toString(), experimentId), requestBody.toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .cookie(new NettyCookie("phylo-token", "test-registered-user")), String.class
        );
        HttpResponse<String> response = call.blockingFirst();

        assertEquals(HttpStatus.OK, response.getStatus());
        JsonObject result = JsonParser.parseString(response.body()).getAsJsonObject().getAsJsonObject("result");
        String id = result.get("id").getAsString();
        Assertions.assertNotEquals(null, id);

        // deactivate program user
        call = client.exchange(
                DELETE(String.format("/programs/%s/users/%s", program.getId().toString(), otherTestUser.getId().toString()))
                        .contentType(MediaType.APPLICATION_JSON)
                        .cookie(new NettyCookie("phylo-token", "test-registered-user")), String.class
        );

        response = call.blockingFirst();
        assertEquals(HttpStatus.OK, response.getStatus());

        // get experimental collaborators
        call = client.exchange(
                GET(String.format("/programs/%s/experiments/%s/collaborators?active=%s", program.getId().toString(), experimentId, active))
                        .contentType(MediaType.APPLICATION_JSON)
                        .cookie(new NettyCookie("phylo-token", "test-registered-user")), String.class
        );
        response = call.blockingFirst();

        assertEquals(HttpStatus.OK, response.getStatus());

        result = JsonParser.parseString(response.body()).getAsJsonObject().getAsJsonObject("result");
        JsonArray data = result.getAsJsonArray("data");

        // should be empty regardless of active query parameter value
        assertEquals(0, data.size());

        // cleanup - remove collaborator
        call = client.exchange(
                DELETE(String.format("/programs/%s/experiments/%s/collaborators/%s", program.getId().toString(), experimentId, id))
                        .contentType(MediaType.APPLICATION_JSON)
                        .cookie(new NettyCookie("phylo-token", "test-registered-user")), String.class
        );

        response = call.blockingFirst();
        assertEquals(HttpStatus.OK, response.getStatus());

        // delete program user from setup
        // NOTE: if test fails this may not be run and could impact other tests results
        dsl.execute(securityFp.get("DeleteProgramUser"), otherTestUser.getId().toString());
    }

    /**
     * A delete request with an invalid trialDbId should result in a 404 Not Found response.
     */
    @Test
    @SneakyThrows
    public void deleteExperimentInvalid() {
        // A DELETE request endpoint with an invalid experimentId.
        Flowable<HttpResponse<String>> invalidDeleteCall = client.exchange(
                DELETE(String.format("/programs/%s/experiments/%s", program.getId().toString(), "00000000-1111-2222-3333-444444444444"))
                        .cookie(new NettyCookie("phylo-token", "test-registered-user")), String.class
        );

        // Ensure 404 NOT_FOUND response for requesting to delete a non-existant trial.
        HttpClientResponseException e = Assertions.assertThrows(HttpClientResponseException.class, () -> {
            HttpResponse<String> response = invalidDeleteCall.blockingFirst();
        });
        assertEquals(HttpStatus.NOT_FOUND, e.getStatus());
    }

    /* Test the following 4 Cases:
    *   1. hard delete with obs - failure
    *   2. soft delete with obs - success
    *   3. hard delete without obs - success
    *   4. soft delete without obs - success
    */
    @ParameterizedTest
    @CsvSource(value = {"true,true", "false,true", "true,false", "false,false"})
    @SneakyThrows
    public void deleteExperimentSuccess(boolean hardDelete, boolean withObservations) {
        Program deleteProgram = createSeededProgram("Delete Experiment");
        String deleteExperimentTitle = "Delete Experiment " + UUID.randomUUID();
        // Set up a test trial and get the trialDbId.
        String trialDbId;
        if (withObservations) {
            trialDbId = uploadExperimentWithObs(deleteProgram, deleteExperimentTitle, buildObservedRows(deleteExperimentTitle));
        } else {
            // Create a trial without observations.
            trialDbId = uploadExperimentWithoutObs(deleteProgram, deleteExperimentTitle, "Plot");
        }

        // A DELETE request should delete an experiment with observations unless there are observations and hardDelete = true.
        Flowable<HttpResponse<String>> deleteCall = client.exchange(
                DELETE(String.format("/programs/%s/experiments/%s?hard=%s", deleteProgram.getId().toString(), trialDbId, hardDelete))
                        .cookie(new NettyCookie("phylo-token", "test-registered-user")), String.class
        );

        // Ensure 204 NO_CONTENT response after successfully deleting a trial,
        // unless there are observations and hard delete is requested, then ensure 409 Conflict response.
        if (hardDelete && withObservations) {
            // Ensure 404 NOT_FOUND response for requesting to delete a non-existant trial.
            HttpClientResponseException e = Assertions.assertThrows(HttpClientResponseException.class, () -> {
                HttpResponse<String> response = deleteCall.blockingFirst();
            });
            assertEquals(HttpStatus.CONFLICT, e.getStatus());

            // Check that the trial was not deleted.
            JsonArray trials = getProgramTrials(deleteProgram.getId().toString());
            assertEquals(1, trials.size());

            // Check that the studies were not deleted.
            JsonArray studies = getProgramStudies(deleteProgram.getId().toString());
            assertEquals(2, studies.size());

            // Check that lists were not deleted.
            JsonArray lists = getProgramObsVarLists(deleteProgram.getId().toString());
            assertEquals(1, lists.size());
        } else {
            HttpResponse<String> deleteResponse = deleteCall.blockingFirst();

            assertEquals(HttpStatus.NO_CONTENT, deleteResponse.getStatus());

            // Check that the trial was deleted.
            JsonArray trials = getProgramTrials(deleteProgram.getId().toString());
            assertEquals(0, trials.size());

            // Check that the studies were deleted.
            JsonArray studies = getProgramStudies(deleteProgram.getId().toString());
            assertEquals(0, studies.size());

            // Check that the BrAPI lists were deleted.
            JsonArray lists = getProgramObsVarLists(deleteProgram.getId().toString());
            assertEquals(0, lists.size());
        }

    }

    @Test
    @SneakyThrows
    public void hardDeleteExperimentIgnoresObservationsFromOtherExperiment() {
        Program deleteProgram = createSeededProgram("Delete Experiment Isolation");

        String observedExperimentTitle = "Observed Experiment " + UUID.randomUUID();
        String emptyExperimentTitle = "Empty Experiment " + UUID.randomUUID();

        uploadExperimentWithObs(deleteProgram, observedExperimentTitle, buildObservedRows(observedExperimentTitle));

        String emptyExperimentId = uploadExperimentWithoutObs(deleteProgram, emptyExperimentTitle,"Plot");

        Flowable<HttpResponse<String>> deleteCall = client.exchange(DELETE(String.format("/programs/%s/experiments/%s?hard=true", deleteProgram.getId(), emptyExperimentId)).cookie(new NettyCookie("phylo-token","test-registered-user")),String.class);

        HttpResponse<String> deleteResponse = deleteCall.blockingFirst();

        assertEquals(HttpStatus.NO_CONTENT, deleteResponse.getStatus());

        JsonArray remainingTrials = getProgramTrials(deleteProgram.getId().toString());
        assertEquals(1, remainingTrials.size());
    }

    /**
     * An experiment can't be deleted while any sample submission references its observation units,
     * and can be deleted once all of those submissions are removed.
     */
    @Test
    @SneakyThrows
    public void deleteExperimentBlockedBySampleSubmissions() {
        Program deleteProgram = createSeededProgram("Delete Experiment Samples");
        String deleteExperimentTitle = "Delete Experiment Samples " + UUID.randomUUID();
        String trialDbId = uploadExperimentWithoutObs(deleteProgram, deleteExperimentTitle, "Plot");

        List<String> ouDbIds = observationUnitDAO.getObservationUnitsForTrialDbId(deleteProgram.getId(), trialDbId)
                .stream()
                .map(BrAPIObservationUnit::getObservationUnitDbId)
                .sorted()
                .collect(Collectors.toList());
        assertEquals(2, ouDbIds.size());

        // Each submission references one observation unit in the experiment.
        String submissionAName = "Submission A " + UUID.randomUUID();
        String submissionBName = "Submission B " + UUID.randomUUID();
        String submissionAId = uploadSampleSubmission(deleteProgram, submissionAName, ouDbIds.get(0));
        String submissionBId = uploadSampleSubmission(deleteProgram, submissionBName, ouDbIds.get(1));

        // Scenario 1: deletion is blocked and the experiment is unchanged.
        assertDeleteExperimentBlocked(deleteProgram, trialDbId, submissionAName + ", " + submissionBName);

        // A single remaining submission is enough to keep blocking deletion.
        deleteSampleSubmission(deleteProgram, submissionAId);
        assertDeleteExperimentBlocked(deleteProgram, trialDbId, submissionBName);

        // Scenario 2: once all referencing submissions are deleted, the experiment can be deleted.
        deleteSampleSubmission(deleteProgram, submissionBId);
        HttpResponse<String> deleteResponse = client.exchange(
                DELETE(String.format("/programs/%s/experiments/%s?hard=true", deleteProgram.getId(), trialDbId))
                        .cookie(new NettyCookie("phylo-token", "test-registered-user")), String.class
        ).blockingFirst();
        assertEquals(HttpStatus.NO_CONTENT, deleteResponse.getStatus());
        assertEquals(0, getProgramTrials(deleteProgram.getId().toString()).size());
    }

    private void assertDeleteExperimentBlocked(Program targetProgram, String trialDbId, String expectedSubmissionNames) {
        Flowable<HttpResponse<String>> deleteCall = client.exchange(
                DELETE(String.format("/programs/%s/experiments/%s?hard=true", targetProgram.getId(), trialDbId))
                        .cookie(new NettyCookie("phylo-token", "test-registered-user")), String.class
        );
        HttpClientResponseException e = Assertions.assertThrows(HttpClientResponseException.class, deleteCall::blockingFirst);
        assertEquals(HttpStatus.METHOD_NOT_ALLOWED, e.getStatus());
        assertEquals(
                String.format(DELETE_SAMPLE_SUBMISSION_NOT_ALLOWED_ERROR_MESSAGE, expectedSubmissionNames),
                e.getResponse().getBody(String.class).orElse(null)
        );

        // The experiment and its studies were not deleted.
        assertEquals(1, getProgramTrials(targetProgram.getId().toString()).size());
        assertEquals(2, getProgramStudies(targetProgram.getId().toString()).size());
    }

    private String uploadSampleSubmission(Program targetProgram, String submissionName, String obsUnitDbId) throws Exception {
        HttpResponse<String> mappingResponse = client.exchange(
                GET("/import/mappings?importName=SampleImport").cookie(new NettyCookie("phylo-token", "test-registered-user")), String.class
        ).blockingFirst();
        String sampleMappingId = JsonParser.parseString(Objects.requireNonNull(mappingResponse.body())).getAsJsonObject()
                .getAsJsonObject("result")
                .getAsJsonArray("data")
                .get(0).getAsJsonObject().get("id").getAsString();

        Map<String, Object> row = new HashMap<>();
        row.put(SampleSubmissionImport.Columns.PLATE_ID, "plate_1");
        row.put(SampleSubmissionImport.Columns.ROW, "A");
        row.put(SampleSubmissionImport.Columns.COLUMN, 1);
        row.put(SampleSubmissionImport.Columns.ORGANISM, "TEST");
        row.put(SampleSubmissionImport.Columns.SPECIES, "TEST");
        row.put(SampleSubmissionImport.Columns.OBS_UNIT_ID, obsUnitDbId);
        row.put(SampleSubmissionImport.Columns.TISSUE, "TEST");

        List<Column> sampleColumns = new ArrayList<>();
        sampleColumns.add(Column.builder().value(SampleSubmissionImport.Columns.PLATE_ID).dataType(Column.ColumnDataType.STRING).build());
        sampleColumns.add(Column.builder().value(SampleSubmissionImport.Columns.ROW).dataType(Column.ColumnDataType.STRING).build());
        sampleColumns.add(Column.builder().value(SampleSubmissionImport.Columns.COLUMN).dataType(Column.ColumnDataType.INTEGER).build());
        sampleColumns.add(Column.builder().value(SampleSubmissionImport.Columns.ORGANISM).dataType(Column.ColumnDataType.STRING).build());
        sampleColumns.add(Column.builder().value(SampleSubmissionImport.Columns.SPECIES).dataType(Column.ColumnDataType.STRING).build());
        sampleColumns.add(Column.builder().value(SampleSubmissionImport.Columns.GERMPLASM_NAME).dataType(Column.ColumnDataType.STRING).build());
        sampleColumns.add(Column.builder().value(SampleSubmissionImport.Columns.GERMPLASM_GID).dataType(Column.ColumnDataType.STRING).build());
        sampleColumns.add(Column.builder().value(SampleSubmissionImport.Columns.OBS_UNIT_ID).dataType(Column.ColumnDataType.STRING).build());
        sampleColumns.add(Column.builder().value(SampleSubmissionImport.Columns.TISSUE).dataType(Column.ColumnDataType.STRING).build());
        sampleColumns.add(Column.builder().value(SampleSubmissionImport.Columns.COMMENTS).dataType(Column.ColumnDataType.STRING).build());

        File file = File.createTempFile("test", ".csv");
        try (FileOutputStream fos = new FileOutputStream(file)) {
            fos.write(CSVWriter.writeToCSV(sampleColumns, List.of(row)).toByteArray());
        }

        JsonObject importResult = new ImportTestUtils().uploadAndFetch(
                file,
                Map.of(BrAPIAdditionalInfoFields.SUBMISSION_NAME, submissionName),
                true,
                client,
                targetProgram,
                sampleMappingId);

        // The submission id is the PLATE_SUBMISSIONS external reference on the imported sample.
        JsonObject previewRow = importResult.getAsJsonObject("preview").getAsJsonArray("rows").get(0).getAsJsonObject();
        BrAPISample sample = new Gson().fromJson(previewRow.getAsJsonObject("sample").getAsJsonObject("brAPIObject"), BrAPISample.class);
        return Utilities.getExternalReference(sample.getExternalReferences(),
                        Utilities.generateReferenceSource(BRAPI_REFERENCE_SOURCE, ExternalReferenceSource.PLATE_SUBMISSIONS))
                .orElseThrow()
                .getReferenceId();
    }

    private void deleteSampleSubmission(Program targetProgram, String submissionId) {
        HttpResponse<String> response = client.exchange(
                DELETE(String.format("/programs/%s/submissions/%s", targetProgram.getId(), submissionId))
                        .cookie(new NettyCookie("phylo-token", "test-registered-user")), String.class
        ).blockingFirst();
        assertEquals(HttpStatus.OK, response.getStatus());
    }

    private List<Map<String, Object>> buildObservedRows(String title) {
        List<Map<String, Object>> observedRows = new ArrayList<>();
        String envBase = title.replaceAll("\\s+", "");
        Map<String, Object> row1 = makeExpImportRow(title, envBase + "1");
        Map<String, Object> row2 = makeExpImportRow(title, envBase + "2");

        for (int i = 0; i < traits.size(); i++) {
            row1.put(traits.get(i).getObservationVariableName(), (float) (i + 1));
        }

        observedRows.add(row1);
        observedRows.add(row2);
        return observedRows;
    }

    private String uploadExperimentWithObs(Program targetProgram, String title, List<Map<String, Object>> expRows) throws Exception {
        ImportTestUtils importTestUtils = new ImportTestUtils();

        importTestUtils.uploadAndFetchWorkflow(
                importTestUtils.writeExperimentDataToFile(expRows, traits, false, false, null),
                null,
                true,
                client,
                targetProgram,
                mappingId,
                newExperimentWorkflowId);

        BrAPITrial trial = brAPITrialService.getTrialsByProgramId(targetProgram.getId())
                .stream()
                .filter(t -> t.getTrialName().equals(title))
                .findFirst()
                .orElseThrow();

        return trial.getTrialDbId();
    }

    private List<Map<String, Object>> buildSubEntityRows(List<Map<String, Object>> topLevelRows, String entityName, int repeatedMeasures) {
        List<Map<String, Object>> plantRows = new ArrayList<>();
        for (Map<String, Object> row : topLevelRows) {
            for (Integer i=1; i<=repeatedMeasures; i++) {
                // Deep copy map entries.
                Map<String, Object> plantRow = new HashMap<>(row);

                plantRow.put(ExperimentObservation.Columns.SUB_OBS_UNIT, entityName);
                plantRow.put(ExperimentObservation.Columns.SUB_UNIT_ID, i.toString());
                plantRow.remove("tt_test_1");
                plantRow.remove("tt_test_2");
                plantRows.add(plantRow);
            }
        }
        return plantRows;
    }

    private int getExpectedExportColumnCount(boolean isSubEntity, int obsVarCount, boolean includeTimestamps) {
        int baseColumnCount = isSubEntity
                ? ExperimentFileColumns.getOrderedColumnsSubEntity().size() + 2
                : ExperimentFileColumns.getOrderedColumns().size() + 1;
        int timestampColumnCount = includeTimestamps ? obsVarCount : 0;
        return baseColumnCount + obsVarCount + timestampColumnCount;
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

    private List<String> getRecommendedSubEntityDatasetNames(String targetExperimentId) {
        return getRecommendedSubEntityDatasetNames(program, targetExperimentId);
    }

    private List<String> getRecommendedSubEntityDatasetNames(Program targetProgram, String targetExperimentId) {
        Flowable<HttpResponse<String>> call = client.exchange(
                GET(String.format("/programs/%s/experiments/%s/recommended-sub-entity-dataset-names",
                        targetProgram.getId(), targetExperimentId))
                        .contentType(MediaType.APPLICATION_JSON)
                        .cookie(new NettyCookie("phylo-token", "test-registered-user")),
                String.class
        );
        HttpResponse<String> response = call.blockingFirst();
        assertEquals(HttpStatus.OK, response.getStatus());

        JsonArray result = JsonParser.parseString(Objects.requireNonNull(response.body()))
                .getAsJsonObject()
                .getAsJsonObject("result")
                .getAsJsonArray("data");

        List<String> recommendedNames = new ArrayList<>();
        result.forEach(name -> recommendedNames.add(name.getAsString()));
        return recommendedNames;
    }

    private Program createSeededProgram(String prefix) throws Exception {
        SpeciesEntity validSpecies = speciesDAO.findAll().get(0);
        String suffix = UUID.randomUUID().toString().replaceAll("[^a-fA-F]", "").toUpperCase(Locale.ROOT);
        while (suffix.length() < 4) {
            suffix += UUID.randomUUID().toString().replaceAll("[^a-fA-F]", "").toUpperCase(Locale.ROOT);
        }
        suffix = suffix.substring(0, 4);
        ProgramRequest programRequest = ProgramRequest.builder()
                .name(prefix + " " + suffix)
                .abbreviation("OT" + suffix)
                .documentationUrl("localhost:8080")
                .objective("To test ordered experiment scenarios")
                .species(SpeciesRequest.builder()
                        .commonName(validSpecies.getCommonName())
                        .id(validSpecies.getId())
                        .build())
                .key("OT" + suffix)
                .build();
        Program seededProgram = TestUtils.insertAndFetchTestProgram(gson, client, programRequest);

        FannyPack securityFp = FannyPack.fill("src/test/resources/sql/ProgramSecuredAnnotationRuleIntegrationTest.sql");
        dsl.execute(securityFp.get("InsertProgramRolesBreeder"), testUser.getId().toString(), seededProgram.getId());

        AuthenticatedUser user = new AuthenticatedUser(testUser.getName(), new ArrayList<>(), testUser.getId(), new ArrayList<>());
        ontologyService.createTraits(seededProgram.getId(), createTraits(2), user, false);

        String brapiProgramDbId = programDAO.getProgramBrAPI(seededProgram).getProgramDbId();

        List<BrAPIGermplasm> germplasm = createGermplasm(1, brapiProgramDbId);
        BrAPIExternalReference newReference = new BrAPIExternalReference();
        newReference.setReferenceSource(String.format("%s/programs", BRAPI_REFERENCE_SOURCE));
        newReference.setReferenceID(seededProgram.getId().toString());
        germplasm.forEach(germ -> germ.getExternalReferences().add(newReference));
        germplasmDAO.createBrAPIGermplasm(germplasm, seededProgram.getId(), null);

        return seededProgram;
    }

    private Map<String, Object> makeExpImportRow(String title, String environment) {
        return makeExpImportRow(title, environment, "Plot");
    }

    private Map<String, Object> makeExpImportRow(String title, String environment, String expUnit) {
        Map<String, Object> row = new HashMap<>();
        row.put(ExperimentObservation.Columns.GERMPLASM_GID, "1");
        row.put(ExperimentObservation.Columns.TEST_CHECK, "T");
        row.put(ExperimentObservation.Columns.EXP_TITLE, title);
        row.put(ExperimentObservation.Columns.EXP_UNIT, expUnit);
        //row.put(ExperimentObservation.Columns.SUB_OBS_UNIT, "");
        row.put(ExperimentObservation.Columns.EXP_TYPE, "Phenotyping");
        row.put(ExperimentObservation.Columns.ENV, environment);
        row.put(ExperimentObservation.Columns.ENV_LOCATION, "Location A");
        row.put(ExperimentObservation.Columns.ENV_YEAR, "2023");
        row.put(ExperimentObservation.Columns.EXP_UNIT_ID, "a-1");
        //row.put(ExperimentObservation.Columns.SUB_UNIT_ID, "");
        row.put(ExperimentObservation.Columns.REP_NUM, "1");
        row.put(ExperimentObservation.Columns.BLOCK_NUM, "1");
        row.put(ExperimentObservation.Columns.ROW, "1");
        row.put(ExperimentObservation.Columns.COLUMN, "1");
        row.put(ExperimentObservation.Columns.LAT, "");
        row.put(ExperimentObservation.Columns.LONG, "");
        row.put(ExperimentObservation.Columns.ELEVATION, "");
        row.put(ExperimentObservation.Columns.RTK, "");
        return row;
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

    private List<BrAPIGermplasm> createGermplasm(int numToCreate, String brapiProgramDbId) {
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
            testGermplasm.setProgramDbId(brapiProgramDbId);
            germplasm.add(testGermplasm);
        }

        return germplasm;
    }

    private void parseAndCheck(InputStream stream,
                               String extension,
                               boolean requestEnv,
                               List<Map<String, Object>> rows,
                               boolean includeTimestamps,
                               Integer expectedColNumber,
                               String expectedObsUnitIdColumn,
                               Integer expectedObsUnitIdUniqueCount) throws ParsingException {
        Table download = Table.create();
        if (extension.equals("CSV")) {
            download = FileUtil.parseTableFromCsv(stream);
        }
        if (extension.equals("XLS") || extension.equals("XLSX")) {
            download = FileUtil.parseTableFromExcel(stream, 0);
        }

        // Assert import/export fidelity and presence of observation units in export
        checkDownloadTable(
                requestEnv,
                rows,
                download,
                includeTimestamps,
                extension,
                expectedColNumber,
                expectedObsUnitIdColumn,
                expectedObsUnitIdUniqueCount
        );
    }

    private void checkDownloadTable(
            boolean requestEnv,
            List<Map<String, Object>> requestedImportRows,
            Table table,
            boolean includeTimestamps,
            String extension,
            Integer expectedColNumber,
            String expectedObsUnitIdColumn,
            Integer expectedObsUnitIdUniqueCount) {
        // Filename is correct: <exp-title>_Observation Dataset [<prog-key>-<exp-seq>]_<environment>_<export-timestamp>
        List<String> expectedEnvNames = requestedImportRows.stream()
                .map(row -> row.get(ExperimentObservation.Columns.ENV).toString()).collect(Collectors.toList());

        assertEquals(expectedColNumber, table.columnCount());
        assertEquals(requestedImportRows.size(), table.rowCount());

        // Check that requested envs are present.
        expectedEnvNames.forEach(envName -> assertTrue(table.stringColumn("Env").contains(envName)));

        List<Map<String, Object>> matchingImportRows = new ArrayList<>();
        Optional<Map<String, Object>> matchingImportRow;

        for (int rowNum = 0; rowNum < requestedImportRows.size(); rowNum++) {
            Row downloadRow = table.row(rowNum);

            // sort order is not guaranteed to be th same as import, so find import row for corresponding export row
            // by first matching environment, GID and Exp Unit ID
            matchingImportRow = requestedImportRows.stream().filter(row -> {
                String gid = ExperimentObservation.Columns.GERMPLASM_GID;
                String env = ExperimentObservation.Columns.ENV;
                String expUnitId = ExperimentObservation.Columns.EXP_UNIT_ID;
                String subObsUnit = ExperimentObservation.Columns.SUB_OBS_UNIT;
                String subUnitId = ExperimentObservation.Columns.SUB_UNIT_ID;
                boolean subObsUnitMatches = !row.containsKey(subObsUnit) ||
                        row.get(subObsUnit).equals(downloadRow.getString(subObsUnit));
                boolean subUnitIdMatches = !row.containsKey(subUnitId) ||
                        row.get(subUnitId).equals(downloadRow.getObject(subUnitId).toString());
                if (extension.equalsIgnoreCase(FileType.CSV.getName())) {
                    return Integer.parseInt(row.get(gid).toString()) == downloadRow.getInt(gid) &&
                            row.get(env).equals(downloadRow.getString(env)) &&
                            row.get(expUnitId).equals(downloadRow.getObject(expUnitId).toString()) &&
                            subObsUnitMatches &&
                            subUnitIdMatches;
                } else {
                    return row.get(gid).equals(downloadRow.getString(gid)) &&
                            row.get(env).equals(downloadRow.getString(env)) &&
                            row.get(expUnitId).equals(downloadRow.getObject(expUnitId).toString()) &&
                            subObsUnitMatches &&
                            subUnitIdMatches;
                }
            }).findAny();
            assertTrue(matchingImportRow.isPresent() && !matchingImportRow.get().isEmpty());

            // then check the rest of the fields match
            if (isMatchedRow(matchingImportRow.get(), downloadRow)) {
                matchingImportRows.add(matchingImportRow.get());
            }
        }
        assertEquals(requestedImportRows.size(),matchingImportRows.size());

        // Observation units populated.
        assertTrue(table.columnNames().contains(expectedObsUnitIdColumn));
        assertEquals(0, table.column(expectedObsUnitIdColumn).countMissing());
        // Observation Unit IDs are assigned.
        assertEquals(expectedObsUnitIdUniqueCount, table.column(expectedObsUnitIdColumn).countUnique());
    }

    private boolean isMatchedRow(Map<String, Object> importRow, Row downloadRow) {
        return importRow.entrySet().stream().filter(e -> {
            String header = e.getKey();
            if (!downloadRow.columnNames().contains(header)) {
                return false;
            }

            Object expectedVal = e.getValue();
            Object downloadedVal = getDownloadedValue(downloadRow, header);
            assertValuesMatch(header, expectedVal, downloadedVal);
            return true;
        }).count() == importRow.size();
    }

    private Object getDownloadedValue(Row downloadRow, String header) {
        ColumnType columnType = downloadRow.getColumnType(header);
        if (columnType.equals(ColumnType.STRING)) {
            return downloadRow.getString(header);
        }
        if (columnType.equals(ColumnType.INTEGER)) {
            return downloadRow.getInt(header);
        }
        if (columnType.equals(ColumnType.DOUBLE)) {
            return downloadRow.getDouble(header);
        }
        if (columnType.equals(ColumnType.FLOAT)) {
            return downloadRow.getFloat(header);
        }
        return downloadRow.getObject(header);
    }

    private void assertValuesMatch(String header, Object expectedVal, Object downloadedVal) {
        if (isNumeric(expectedVal) && isNumeric(downloadedVal)) {
            assertEquals(
                    0,
                    toBigDecimal(expectedVal).compareTo(toBigDecimal(downloadedVal)),
                    "Column " + header + " mismatch");
            return;
        }
        assertEquals(
                Objects.toString(expectedVal, null),
                Objects.toString(downloadedVal, null),
                "Column " + header + " mismatch");
    }

    private boolean isNumeric(Object value) {
        if (value == null) {
            return false;
        }
        try {
            new BigDecimal(value.toString());
            return true;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    private BigDecimal toBigDecimal(Object value) {
        return new BigDecimal(value.toString());
    }

    private JsonArray getProgramTrials(String programId) {
        Flowable<HttpResponse<String>> getCall = client.exchange(
                GET(String.format("/programs/%s/brapi/v2/trials", programId))
                        .cookie(new NettyCookie("phylo-token", "test-registered-user")), String.class
        );
        HttpResponse<String> response = getCall.blockingFirst();

        // Parse result.
        JsonObject result = JsonParser.parseString(response.body()).getAsJsonObject().getAsJsonObject("result");
        return result.getAsJsonArray("data");
    }

    private JsonArray getProgramStudies(String programId) {
        Flowable<HttpResponse<String>> getCall = client.exchange(
                GET(String.format("/programs/%s/brapi/v2/studies", programId))
                        .cookie(new NettyCookie("phylo-token", "test-registered-user")), String.class
        );
        HttpResponse<String> response = getCall.blockingFirst();

        // Parse result.
        JsonObject result = JsonParser.parseString(response.body()).getAsJsonObject().getAsJsonObject("result");
        return result.getAsJsonArray("data");
    }

    private JsonArray getProgramObsVarLists(String programId) {
        Flowable<HttpResponse<String>> getCall = client.exchange(
                GET(String.format("/programs/%s/brapi/v2/lists?listType=observationVariables", programId))
                        .cookie(new NettyCookie("phylo-token", "test-registered-user")), String.class
        );
        HttpResponse<String> response = getCall.blockingFirst();

        // Parse result.
        JsonObject result = JsonParser.parseString(response.body()).getAsJsonObject().getAsJsonObject("result");
        return result.getAsJsonArray("data");
    }
}
