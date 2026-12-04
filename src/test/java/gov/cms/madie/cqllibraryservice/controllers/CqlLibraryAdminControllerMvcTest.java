package gov.cms.madie.cqllibraryservice.controllers;

import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import gov.cms.madie.cqllibraryservice.config.security.SecurityConfig;
import gov.cms.madie.cqllibraryservice.dto.LibraryListDTO;
import gov.cms.madie.cqllibraryservice.exceptions.GeneralConflictException;
import gov.cms.madie.cqllibraryservice.repositories.CqlLibraryRepository;
import gov.cms.madie.cqllibraryservice.repositories.PackageTrackingRepository;
import gov.cms.madie.cqllibraryservice.services.*;
import gov.cms.madie.models.access.AclSpecification;
import gov.cms.madie.models.access.RoleEnum;
import gov.cms.madie.models.common.ActionType;
import gov.cms.madie.models.common.OwnershipType;
import gov.cms.madie.models.common.Version;
import gov.cms.madie.models.library.CqlLibrary;
import gov.cms.madie.models.library.LibrarySet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Captor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import tools.jackson.databind.ObjectMapper;

@ActiveProfiles("test")
@WebMvcTest({CqlLibraryAdminController.class})
@Import(SecurityConfig.class)
public class CqlLibraryAdminControllerMvcTest {

  @MockitoBean CqlLibraryRepository cqlLibraryRepository;
  @MockitoBean VersionService versionService;
  @MockitoBean CqlLibraryService cqlLibraryService;
  @MockitoBean LibrarySetService librarySetService;
  @MockitoBean private CqlDifferentiatorService cqlDifferentiatorService;
  @MockitoBean ActionLogService actionLogService;
  @MockitoBean CqlLibraryLockService cqlLibraryLockService;
  @MockitoBean private UserServiceClient userServiceClient;
  @MockitoBean AdminService adminService;
  @MockitoBean LibraryVersionRevertService libraryVersionRevertService;
  @MockitoBean IgPackageService igPackageService;
  @MockitoBean UserLibraryExportService userLibraryExportService;
  @MockitoBean ExternalLibraryImportService externalLibraryImportService;
  @MockitoBean PackageTrackingRepository packageTrackingRepository;

  @Captor private ArgumentCaptor<CqlLibrary> cqlLibraryArgumentCaptor;

  @Captor private ArgumentCaptor<ActionType> actionTypeArgumentCaptor;

  @Captor private ArgumentCaptor<String> targetIdArgumentCaptor;

  @Autowired private MockMvc mockMvc;

  private static final String TEST_USER_ID = "test-okta-user-id-123";
  public static final String ELM_SEVERITY = "Info";
  public static final String TEST_OKTA = "test-okta";

  @Test
  void testSearchLibrariesForUserDelegatesWithProfileHarpId() throws Exception {
    LibraryListDTO library = LibraryListDTO.builder().id("library-1").build();
    when(cqlLibraryService.getLibrariesByCriteria(
            any(), eq(OwnershipType.OWNED), any(Pageable.class), eq("profile_user")))
        .thenReturn(new PageImpl<>(List.of(library)));

    mockMvc
        .perform(
            put("/cql-libraries/admin/userProfile/PROFILE_USER/searches?ownershipType=OWNED")
                .with(csrf())
                .with(user(TEST_USER_ID).roles("MADIE-ADMIN"))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.content[0].id", equalTo("library-1")));

    verify(cqlLibraryService)
        .getLibrariesByCriteria(
            any(), eq(OwnershipType.OWNED), any(Pageable.class), eq("profile_user"));
  }

  @Test
  void testSearchLibrariesForUserAcceptsBearerAuthenticatedAdminWithoutCsrf() throws Exception {
    when(cqlLibraryService.getLibrariesByCriteria(
            any(), eq(OwnershipType.OWNED), any(Pageable.class), eq("profile_user")))
        .thenReturn(new PageImpl<>(List.of()));

    mockMvc
        .perform(
            put("/cql-libraries/admin/userProfile/PROFILE_USER/searches?ownershipType=OWNED")
                .with(jwt().authorities(new SimpleGrantedAuthority("ROLE_MADIE-ADMIN")))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{}"))
        .andExpect(status().isOk());
  }

  @Test
  void testCorrectLibraryVersionReturnsRevertedLibrary() throws Exception {
    CqlLibrary reverted =
        CqlLibrary.builder()
            .id("lib-1")
            .cqlLibraryName("TestLibrary")
            .version(Version.parse("1.0.000"))
            .draft(true)
            .build();
    when(libraryVersionRevertService.correctLibraryVersion(
            eq("lib-1"), eq("1.0.001"), eq("1.0.000"), anyString(), eq("owner1"), eq(true)))
        .thenReturn(reverted);

    mockMvc
        .perform(
            put("/cql-libraries/admin/lib-1/correct-version")
                .with(csrf())
                .with(user(TEST_USER_ID).roles("MADIE-ADMIN"))
                .header("Authorization", TEST_OKTA)
                .header("harpId", "owner1")
                .param("inCorrectVersion", "1.0.001")
                .param("draftVersion", "1.0.000"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.id", equalTo("lib-1")))
        .andExpect(jsonPath("$.version", equalTo("1.0.000")))
        .andExpect(jsonPath("$.draft", equalTo(true)));

    verify(libraryVersionRevertService)
        .correctLibraryVersion(
            eq("lib-1"), eq("1.0.001"), eq("1.0.000"), anyString(), eq("owner1"), eq(true));
  }

  @Test
  void testCorrectLibraryVersionIsForbiddenForNonAdminUsers() throws Exception {
    mockMvc
        .perform(
            put("/cql-libraries/admin/lib-1/correct-version")
                .with(csrf())
                .with(user(TEST_USER_ID).roles("MADIE-USER"))
                .header("Authorization", TEST_OKTA)
                .header("harpId", "owner1")
                .param("inCorrectVersion", "1.0.001")
                .param("draftVersion", "1.0.000"))
        .andExpect(status().isForbidden());

    verify(libraryVersionRevertService, never())
        .correctLibraryVersion(
            anyString(), anyString(), anyString(), anyString(), any(), anyBoolean());
  }

  @Test
  void testCorrectLibraryVersionReturnsConflictWhenNewVersionIsNotLower() throws Exception {
    when(libraryVersionRevertService.correctLibraryVersion(
            anyString(), anyString(), anyString(), anyString(), any(), anyBoolean()))
        .thenThrow(
            new GeneralConflictException(
                "New version # must be lower than the intended final version number"));

    mockMvc
        .perform(
            put("/cql-libraries/admin/lib-1/correct-version")
                .with(csrf())
                .with(user(TEST_USER_ID).roles("MADIE-ADMIN"))
                .header("Authorization", TEST_OKTA)
                .header("harpId", "owner1")
                .param("inCorrectVersion", "1.0.001")
                .param("draftVersion", "1.0.002"))
        .andExpect(status().isConflict())
        .andExpect(
            jsonPath("$.message")
                .value("New version # must be lower than the intended final version number"));
  }

  @Test
  public void testAdminLibraryGetSharedWith() throws Exception {
    CqlLibrary testLibrary = CqlLibrary.builder().id("12345").build();
    AclSpecification acl1 = new AclSpecification();
    acl1.setUserId("raoulduke");
    acl1.setRoles(Set.of(RoleEnum.SHARED_WITH));

    List<AclSpecification> acls = List.of(acl1);
    LibrarySet librarySet = LibrarySet.builder().acls(acls).owner("owner1").build();
    testLibrary.setLibrarySet(librarySet);
    when(cqlLibraryService.findCqlLibraryById(anyString(), anyString())).thenReturn(testLibrary);

    mockMvc
        .perform(
            MockMvcRequestBuilders.get("/cql-libraries/admin/sharedWith?libraryids=12345")
                .with(csrf())
                .with(user(TEST_USER_ID).roles("MADIE-ADMIN"))
                .header("Authorization", TEST_OKTA)
                .header("harpId", "owner1"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$[0].libraryId", equalTo("12345")))
        .andExpect(jsonPath("$[0].sharedWith.[0].userId", equalTo("raoulduke")));
  }

  @Test
  public void testAdminLibraryGetSharedWithHarpIdMismatchException() throws Exception {
    CqlLibrary testLibrary = CqlLibrary.builder().id("12345").build();
    AclSpecification acl1 = new AclSpecification();
    acl1.setUserId("raoulduke");
    acl1.setRoles(Set.of(RoleEnum.SHARED_WITH));

    List<AclSpecification> acls = List.of(acl1);
    LibrarySet librarySet = LibrarySet.builder().acls(acls).owner("owner1").build();
    testLibrary.setLibrarySet(librarySet);
    when(cqlLibraryService.findCqlLibraryById(anyString(), anyString())).thenReturn(testLibrary);

    MvcResult result =
        mockMvc
            .perform(
                MockMvcRequestBuilders.get("/cql-libraries/admin/sharedWith?libraryids=12345")
                    .with(csrf())
                    .with(user(TEST_USER_ID).roles("MADIE-ADMIN"))
                    .header("Authorization", TEST_OKTA)
                    .header("harpId", "owner2"))
            .andExpect(
                jsonPath("$.message")
                    .value(
                        "Response could not be completed because the HARP id of owner2 passed in"
                            + " does not match the owner of the library with the library id of"
                            + " 12345. The owner of the library is owner1"))
            .andReturn();

    assertEquals(HttpStatus.CONFLICT.value(), result.getResponse().getStatus());
  }

  @Test
  public void testAdminLibraryGetSharedWithNone() throws Exception {
    CqlLibrary testLibrary = CqlLibrary.builder().id("12345").build();

    LibrarySet librarySet = LibrarySet.builder().acls(null).owner("owner1").build();
    testLibrary.setLibrarySet(librarySet);
    when(cqlLibraryService.findCqlLibraryById(anyString(), anyString())).thenReturn(testLibrary);

    mockMvc
        .perform(
            MockMvcRequestBuilders.get("/cql-libraries/admin/sharedWith?libraryids=12345")
                .with(csrf())
                .with(user(TEST_USER_ID).roles("MADIE-ADMIN"))
                .header("Authorization", TEST_OKTA)
                .header("harpId", "owner1"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$[0].libraryId", equalTo("12345")))
        .andExpect(jsonPath("$[0].sharedWith", equalTo(null)));
  }

  @Test
  public void testAdminLibraryGetSharedWithResourceNotFoundException() throws Exception {
    when(cqlLibraryService.findCqlLibraryById(anyString(), anyString())).thenReturn(null);

    MvcResult result =
        mockMvc
            .perform(
                MockMvcRequestBuilders.get("/cql-libraries/admin/sharedWith?libraryids=12345")
                    .with(csrf())
                    .with(user(TEST_USER_ID).roles("MADIE-ADMIN"))
                    .header("Authorization", TEST_OKTA)
                    .header("harpId", "owner1"))
            .andReturn();

    assertEquals(HttpStatus.NOT_FOUND.value(), result.getResponse().getStatus());
  }

  @Test
  public void testAdminMultipleLibrariesGetSharedWith() throws Exception {
    CqlLibrary lib1 = CqlLibrary.builder().id("12345").build();
    CqlLibrary lib2 = CqlLibrary.builder().id("6789").build();
    AclSpecification acl1 = new AclSpecification();
    acl1.setUserId("raoulduke");
    acl1.setRoles(Set.of(RoleEnum.SHARED_WITH));

    List<AclSpecification> acls = List.of(acl1);
    LibrarySet librarySet = LibrarySet.builder().acls(acls).owner("owner1").build();
    lib1.setLibrarySet(librarySet);
    lib2.setLibrarySet(librarySet);
    when(cqlLibraryService.findCqlLibraryById(eq("12345"), anyString())).thenReturn(lib1);
    when(cqlLibraryService.findCqlLibraryById(eq("6789"), anyString())).thenReturn(lib2);

    mockMvc
        .perform(
            MockMvcRequestBuilders.get("/cql-libraries/admin/sharedWith?libraryids=12345,6789")
                .with(csrf())
                .with(user(TEST_USER_ID).roles("MADIE-ADMIN"))
                .header("Authorization", TEST_OKTA)
                .header("harpId", "owner1"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$[0].libraryId", equalTo("12345")))
        .andExpect(jsonPath("$[1].libraryId", equalTo("6789")))
        .andExpect(jsonPath("$[0].sharedWith.[0].userId", equalTo("raoulduke")));
  }

  @Test
  void testDeleteLibraryAlongWithVersions() throws Exception {
    doNothing()
        .when(cqlLibraryService)
        .deleteLibraryAlongWithVersions(anyString(), anyString(), anyString());
    MvcResult result =
        mockMvc
            .perform(
                delete("/cql-libraries/admin/Test/delete-all-versions")
                    .with(user(TEST_USER_ID).roles("MADIE-ADMIN"))
                    .with(csrf())
                    .header("Authorization", TEST_OKTA)
                    .header("harpId", "owner1"))
            .andReturn();
    assertEquals(result.getResponse().getStatus(), HttpStatus.OK.value());
    assertEquals(
        result.getResponse().getContentAsString(),
        "The library and all its associated versions have been removed successfully.");
  }

  @Test
  void testDeleteLibraryAlongWithVersionsMissingAdminKey() throws Exception {
    doNothing()
        .when(cqlLibraryService)
        .deleteLibraryAlongWithVersions(anyString(), anyString(), anyString());
    MvcResult result =
        mockMvc
            .perform(
                delete("/cql-libraries/admin/Test/delete-all-versions")
                    .with(user(TEST_USER_ID).roles("MADIE-USER"))
                    .with(csrf())
                    .header("Authorization", TEST_OKTA)
                    .header("harpId", "owner1"))
            .andReturn();
    assertEquals(HttpStatus.FORBIDDEN.value(), result.getResponse().getStatus());
  }

  @Test
  void exportSharedWithReturnsExcelFile() throws Exception {
    byte[] excelContent = "mock excel content".getBytes();
    when(adminService.exportSharedWithLibraries(any(), anyString(), anyString()))
        .thenReturn(excelContent);

    MvcResult result =
        mockMvc
            .perform(
                put("/cql-libraries/admin/shared-access-report")
                    .with(csrf())
                    .with(user(TEST_USER_ID).roles("MADIE-ADMIN"))
                    .header("Authorization", TEST_OKTA)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(new ObjectMapper().writeValueAsString(List.of("lib1", "lib2"))))
            .andExpect(status().isOk())
            .andExpect(
                header()
                    .string(
                        HttpHeaders.CONTENT_DISPOSITION,
                        "attachment; filename=\"LibrarySharingExport.xlsx\""))
            .andExpect(
                header()
                    .string(
                        HttpHeaders.CONTENT_TYPE,
                        "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"))
            .andExpect(content().bytes(excelContent))
            .andReturn();
    assertEquals(HttpStatus.OK.value(), result.getResponse().getStatus());
  }

  @Test
  void exportSharedWithReturnsExcelFileForSingleLibrary() throws Exception {
    byte[] excelContent = "mock excel content".getBytes();
    when(adminService.exportSharedWithLibraries(eq(List.of("singleLib")), anyString(), anyString()))
        .thenReturn(excelContent);

    MvcResult result =
        mockMvc
            .perform(
                put("/cql-libraries/admin/shared-access-report")
                    .with(csrf())
                    .with(user(TEST_USER_ID).roles("MADIE-ADMIN"))
                    .header("Authorization", TEST_OKTA)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(new ObjectMapper().writeValueAsString(List.of("singleLib"))))
            .andExpect(status().isOk())
            .andExpect(content().bytes(excelContent))
            .andReturn();
    assertEquals(HttpStatus.OK.value(), result.getResponse().getStatus());
  }

  @Test
  void exportSharedWithForbiddenForNonAdminUser() throws Exception {
    MvcResult result =
        mockMvc
            .perform(
                put("/cql-libraries/admin/shared-access-report")
                    .with(csrf())
                    .with(user(TEST_USER_ID).roles("MADIE-USER"))
                    .header("Authorization", TEST_OKTA)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(new ObjectMapper().writeValueAsString(List.of("lib1"))))
            .andExpect(status().isForbidden())
            .andReturn();
    assertEquals(HttpStatus.FORBIDDEN.value(), result.getResponse().getStatus());
  }

  @Test
  void exportSharedWithBadRequestForEmptyLibraryList() throws Exception {
    when(adminService.exportSharedWithLibraries(any(), anyString(), anyString()))
        .thenThrow(
            new IllegalArgumentException(
                "Please provide at least one library id to export the shared access report."));

    MvcResult result =
        mockMvc
            .perform(
                put("/cql-libraries/admin/shared-access-report")
                    .with(csrf())
                    .with(user(TEST_USER_ID).roles("MADIE-ADMIN"))
                    .header("Authorization", TEST_OKTA)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(new ObjectMapper().writeValueAsString(List.of())))
            .andReturn();

    assertEquals(HttpStatus.BAD_REQUEST.value(), result.getResponse().getStatus());
  }

  @Test
  void testDeleteCqlLibraryByIdForbiddenForNonAdmin() throws Exception {
    MvcResult result =
        mockMvc
            .perform(
                delete("/cql-libraries/admin/libId123")
                    .with(user(TEST_USER_ID).roles("MADIE-USER"))
                    .with(csrf())
                    .header("harpId", "owner1"))
            .andReturn();
    assertEquals(HttpStatus.FORBIDDEN.value(), result.getResponse().getStatus());
  }

  @Test
  void testDeleteCqlLibraryByIdNotFound() throws Exception {
    when(cqlLibraryService.deleteCqlLibraryById(anyString(), anyString(), anyString()))
        .thenThrow(
            new gov.cms.madie.cqllibraryservice.exceptions.ResourceNotFoundException(
                "CqlLibrary", "id", "libId123"));

    MvcResult result =
        mockMvc
            .perform(
                delete("/cql-libraries/admin/libId123")
                    .with(user(TEST_USER_ID).roles("MADIE-ADMIN"))
                    .with(csrf())
                    .header("harpId", "owner1"))
            .andReturn();
    assertEquals(HttpStatus.NOT_FOUND.value(), result.getResponse().getStatus());
  }

  @Test
  void testDeleteCqlLibraryByIdHarpIdMismatch() throws Exception {
    when(cqlLibraryService.deleteCqlLibraryById(anyString(), anyString(), anyString()))
        .thenThrow(
            new gov.cms.madie.cqllibraryservice.exceptions.HarpIdMismatchException(
                "owner2", "owner1", "libId123"));

    MvcResult result =
        mockMvc
            .perform(
                delete("/cql-libraries/admin/libId123")
                    .with(user(TEST_USER_ID).roles("MADIE-ADMIN"))
                    .with(csrf())
                    .header("harpId", "owner2"))
            .andExpect(
                jsonPath("$.message")
                    .value(
                        "Response could not be completed because the HARP id of owner2 passed in"
                            + " does not match the owner of the library with the library id of"
                            + " libId123. The owner of the library is owner1"))
            .andReturn();
    assertEquals(HttpStatus.CONFLICT.value(), result.getResponse().getStatus());
  }

  @Test
  void testDeleteCqlLibraryByIdSuccess() throws Exception {
    CqlLibrary library = CqlLibrary.builder().id("libId123").cqlLibraryName("TestLib").build();
    when(cqlLibraryService.deleteCqlLibraryById(anyString(), anyString(), anyString()))
        .thenReturn(library);

    MvcResult result =
        mockMvc
            .perform(
                delete("/cql-libraries/admin/libId123")
                    .with(user(TEST_USER_ID).roles("MADIE-ADMIN"))
                    .with(csrf())
                    .header("harpId", "owner1"))
            .andExpect(jsonPath("$.id", equalTo("libId123")))
            .andExpect(jsonPath("$.cqlLibraryName", equalTo("TestLib")))
            .andReturn();
    assertEquals(HttpStatus.OK.value(), result.getResponse().getStatus());
  }

  @Test
  void exportSharedWithUnauthorizedWithoutAuthentication() throws Exception {
    MvcResult result =
        mockMvc
            .perform(
                put("/cql-libraries/admin/shared-access-report")
                    .with(csrf())
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(new ObjectMapper().writeValueAsString(List.of("lib1"))))
            .andExpect(status().isUnauthorized())
            .andReturn();
    assertEquals(HttpStatus.UNAUTHORIZED.value(), result.getResponse().getStatus());
  }

  @Test
  void testInstallIgPackageSuccess() throws Exception {
    doNothing().when(igPackageService).installIgPackage(anyString(), anyString(), anyString());

    String requestBody = "{\"packageId\":\"hl7.fhir.us.qicore\",\"packageVersion\":\"7.0.2\"}";

    MvcResult result =
        mockMvc
            .perform(
                MockMvcRequestBuilders.post("/cql-libraries/admin/ig-packages")
                    .with(csrf())
                    .with(user(TEST_USER_ID).roles("MADIE-ADMIN"))
                    .header("Authorization", TEST_OKTA)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(requestBody))
            .andExpect(status().isAccepted())
            .andExpect(content().string(org.hamcrest.Matchers.containsString("hl7.fhir.us.qicore")))
            .andExpect(content().string(org.hamcrest.Matchers.containsString("7.0.2")))
            .andReturn();
    assertEquals(HttpStatus.ACCEPTED.value(), result.getResponse().getStatus());
  }

  @Test
  void testInstallIgPackageForbiddenForNonAdmin() throws Exception {
    String requestBody = "{\"packageId\":\"hl7.fhir.us.qicore\",\"packageVersion\":\"7.0.2\"}";

    MvcResult result =
        mockMvc
            .perform(
                MockMvcRequestBuilders.post("/cql-libraries/admin/ig-packages")
                    .with(csrf())
                    .with(user(TEST_USER_ID).roles("MADIE-USER"))
                    .header("Authorization", TEST_OKTA)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(requestBody))
            .andExpect(status().isForbidden())
            .andReturn();
    assertEquals(HttpStatus.FORBIDDEN.value(), result.getResponse().getStatus());
  }

  @Test
  void testInstallIgPackageBadRequestWhenPackageIdMissing() throws Exception {
    String requestBody = "{\"packageVersion\":\"7.0.2\"}";

    MvcResult result =
        mockMvc
            .perform(
                MockMvcRequestBuilders.post("/cql-libraries/admin/ig-packages")
                    .with(csrf())
                    .with(user(TEST_USER_ID).roles("MADIE-ADMIN"))
                    .header("Authorization", TEST_OKTA)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(requestBody))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.validationErrors.packageId").value("Package ID is required."))
            .andReturn();
    assertEquals(HttpStatus.BAD_REQUEST.value(), result.getResponse().getStatus());
  }

  @Test
  void testInstallIgPackageBadRequestWhenPackageVersionMissing() throws Exception {
    String requestBody = "{\"packageId\":\"hl7.fhir.us.qicore\"}";

    MvcResult result =
        mockMvc
            .perform(
                MockMvcRequestBuilders.post("/cql-libraries/admin/ig-packages")
                    .with(csrf())
                    .with(user(TEST_USER_ID).roles("MADIE-ADMIN"))
                    .header("Authorization", TEST_OKTA)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(requestBody))
            .andExpect(status().isBadRequest())
            .andExpect(
                jsonPath("$.validationErrors.packageVersion").value("Package Version is required."))
            .andReturn();
    assertEquals(HttpStatus.BAD_REQUEST.value(), result.getResponse().getStatus());
  }

  @Test
  void testInstallIgPackageBadRequestWhenBodyEmpty() throws Exception {
    String requestBody = "{}";

    MvcResult result =
        mockMvc
            .perform(
                MockMvcRequestBuilders.post("/cql-libraries/admin/ig-packages")
                    .with(csrf())
                    .with(user(TEST_USER_ID).roles("MADIE-ADMIN"))
                    .header("Authorization", TEST_OKTA)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(requestBody))
            .andExpect(status().isBadRequest())
            .andReturn();
    assertEquals(HttpStatus.BAD_REQUEST.value(), result.getResponse().getStatus());
  }

  @Test
  void testInstallIgPackageUnauthorizedWithoutAuthentication() throws Exception {
    String requestBody = "{\"packageId\":\"hl7.fhir.us.qicore\",\"packageVersion\":\"7.0.2\"}";

    MvcResult result =
        mockMvc
            .perform(
                MockMvcRequestBuilders.post("/cql-libraries/admin/ig-packages")
                    .with(csrf())
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(requestBody))
            .andExpect(status().isUnauthorized())
            .andReturn();
    assertEquals(HttpStatus.UNAUTHORIZED.value(), result.getResponse().getStatus());
  }
}
