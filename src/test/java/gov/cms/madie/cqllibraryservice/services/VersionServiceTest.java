package gov.cms.madie.cqllibraryservice.services;

import static org.hamcrest.CoreMatchers.*;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

import gov.cms.madie.cqllibraryservice.dto.LibraryListDTO;
import gov.cms.madie.cqllibraryservice.dto.LockInfo;
import gov.cms.madie.cqllibraryservice.exceptions.*;
import gov.cms.madie.models.access.AclSpecification;
import gov.cms.madie.models.access.RoleEnum;
import gov.cms.madie.models.common.ActionType;
import gov.cms.madie.models.common.ModelType;
import gov.cms.madie.models.library.CqlLibrary;
import gov.cms.madie.models.library.LibrarySet;
import gov.cms.madie.models.measure.ElmJson;
import gov.cms.madie.models.common.Version;
import gov.cms.madie.cqllibraryservice.repositories.CqlLibraryRepository;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.Arrays;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Captor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class VersionServiceTest {

  @Mock CqlLibraryRepository cqlLibraryRepository;

  @Mock CqlLibraryService cqlLibraryService;

  @Mock ElmTranslatorClient elmTranslatorClient;

  @Mock ActionLogService actionLogService;

  @Mock AppConfigService appConfigService;

  @Mock CqlLibraryLockService cqlLibraryLockService;

  @Mock CqlLibraryAccessControlService cqlLibraryAccessControlService;

  @InjectMocks VersionService versionService;

  @Captor private ArgumentCaptor<CqlLibrary> cqlLibraryArgumentCaptor;

  @Captor private ArgumentCaptor<ActionType> actionTypeArgumentCaptor;

  @Captor private ArgumentCaptor<String> targetIdArgumentCaptor;

  @Captor private ArgumentCaptor<String> userIdArgumentCaptor;

  private CqlLibrary existingCqlLibrary =
      CqlLibrary.builder()
          .id("testCqlLibraryId")
          .createdBy("testUser")
          .draft(true)
          .cql("library testCql version '1.0.000'")
          .librarySetId("testLibrarySetId")
          .version(Version.parse("1.0.000"))
          .model(ModelType.QI_CORE.toString())
          .librarySet(
              LibrarySet.builder().librarySetId("testLibrarySetId").owner("testUser").build())
          .build();
  private CqlLibrary updatedCqlLibrary = existingCqlLibrary.toBuilder().build();

  @Test
  void testCreateVersionThrowsExceptionForResourceNotFound() {
    doThrow(new ResourceNotFoundException("CQL Library", "testCqlLibraryId"))
        .when(cqlLibraryService)
        .findCqlLibraryById(anyString(), anyString());
    assertThrows(
        ResourceNotFoundException.class,
        () -> versionService.createVersion("testCqlLibraryId", true, "testUser", "accesstoken"));
  }

  @Test
  void testCreateVersionThrowsExceptionWhenUserIsNotTheOwner() {
    doThrow(new PermissionDeniedException("CQL Library", "TestName1", "testUser1"))
        .when(cqlLibraryService)
        .findCqlLibraryById(anyString(), anyString());

    assertThrows(
        PermissionDeniedException.class,
        () ->
            versionService.createVersion(
                existingCqlLibrary.getId(), true, "testUser1", "accesstoken"));
  }

  @Test
  void testCreateVersionThrowsExceptionWhenCqlHasErrors() {
    CqlLibrary existingCqlLibrary1 = existingCqlLibrary.toBuilder().cqlErrors(true).build();

    when(cqlLibraryService.findCqlLibraryById(anyString(), anyString()))
        .thenReturn(existingCqlLibrary1);
    assertThrows(
        ResourceCannotBeVersionedException.class,
        () ->
            versionService.createVersion(
                existingCqlLibrary.getId(), true, "testUser", "accesstoken"));
  }

  @Test
  void testCreateVersionThrowsExceptionWhenCqlisEmpty() {
    CqlLibrary existingCqlLibrary1 = existingCqlLibrary.toBuilder().cql("").build();

    when(cqlLibraryService.findCqlLibraryById(anyString(), anyString()))
        .thenReturn(existingCqlLibrary1);
    assertThrows(
        ResourceCannotBeVersionedException.class,
        () ->
            versionService.createVersion(
                existingCqlLibrary.getId(), true, "testUser", "accesstoken"));
  }

  @Test
  void testCreateVersionThrowsExceptionIfLibraryIsNotDraft() {
    CqlLibrary existingCqlLibrary1 = existingCqlLibrary.toBuilder().draft(false).build();

    when(cqlLibraryService.findCqlLibraryById(anyString(), anyString()))
        .thenReturn(existingCqlLibrary1);

    assertThrows(
        BadRequestObjectException.class,
        () ->
            versionService.createVersion(
                existingCqlLibrary.getId(), true, "testUser", "accesstoken"));
  }

  @Test
  void testCreateVersionThrowsRunTimeExceptionIfLibrarySetIDIsNull() {
    CqlLibrary existingCqlLibrary1 = existingCqlLibrary.toBuilder().librarySetId(null).build();

    when(cqlLibraryService.findCqlLibraryById(anyString(), anyString()))
        .thenReturn(existingCqlLibrary1);

    assertThrows(
        RuntimeException.class,
        () ->
            versionService.createVersion(
                existingCqlLibrary.getId(), true, "testUser", "accesstoken"));
  }

  @Test
  void testCreateVersionThrowsElmTranslatorErrorException() {
    when(cqlLibraryService.findCqlLibraryById(anyString(), anyString()))
        .thenReturn(existingCqlLibrary);
    when(cqlLibraryRepository.findMaxVersionByLibrarySetId(anyString()))
        .thenReturn(Optional.of(Version.parse("1.0.0")));
    when(elmTranslatorClient.getElmJson(anyString(), anyString(), anyString(), anyString()))
        .thenReturn(ElmJson.builder().json("{}").xml("<></>").build());
    when(elmTranslatorClient.hasErrors(any(ElmJson.class))).thenReturn(true);
    assertThrows(
        CqlElmTranslationErrorException.class,
        () -> versionService.createVersion("testCqlLibraryId", true, "testUser", "accesstoken"));
  }

  @Test
  void testCreateVersionHandlesHasErrorsException() {
    when(cqlLibraryService.findCqlLibraryById(anyString(), anyString()))
        .thenReturn(existingCqlLibrary);
    when(cqlLibraryRepository.findMaxVersionByLibrarySetId(anyString()))
        .thenReturn(Optional.of(Version.parse("1.0.0")));
    when(elmTranslatorClient.getElmJson(anyString(), anyString(), anyString(), anyString()))
        .thenReturn(ElmJson.builder().json("{}").xml("<></>").build());
    when(elmTranslatorClient.hasErrors(any(ElmJson.class)))
        .thenThrow(
            new CqlElmTranslationServiceException("TEST_ERROR", new RuntimeException("CAUSE")));
    assertThrows(
        CqlElmTranslationServiceException.class,
        () -> versionService.createVersion("testCqlLibraryId", true, "testUser", "accesstoken"));
  }

  @Test
  void testCreateVersionMajorSuccess() {
    when(cqlLibraryService.findCqlLibraryById(anyString(), anyString()))
        .thenReturn(existingCqlLibrary);
    when(cqlLibraryRepository.findMaxVersionByLibrarySetId(anyString()))
        .thenReturn(Optional.of(Version.parse("1.0.0")));
    when(cqlLibraryRepository.save(any(CqlLibrary.class))).thenReturn(updatedCqlLibrary);
    when(elmTranslatorClient.getElmJson(anyString(), anyString(), anyString(), anyString()))
        .thenReturn(ElmJson.builder().json("{}").xml("<></>").build());
    when(elmTranslatorClient.hasErrors(any(ElmJson.class))).thenReturn(false);
    versionService.createVersion("testCqlLibraryId", true, "testUser", "accesstoken");

    verify(cqlLibraryRepository, times(1)).save(cqlLibraryArgumentCaptor.capture());
    CqlLibrary savedValue = cqlLibraryArgumentCaptor.getValue();

    assertFalse(savedValue.isDraft());
    assertThat(savedValue.getVersion().toString(), is(equalTo("2.0.000")));
    // groupId should remain same
    assertThat(savedValue.getLibrarySetId(), is(equalTo(existingCqlLibrary.getLibrarySetId())));

    verify(actionLogService, times(1))
        .logAction(
            targetIdArgumentCaptor.capture(),
            actionTypeArgumentCaptor.capture(),
            anyString(),
            anyString(),
            anyString());
    assertThat(targetIdArgumentCaptor.getValue(), is(equalTo("testCqlLibraryId")));
    assertThat(actionTypeArgumentCaptor.getValue(), is(equalTo(ActionType.VERSIONED_MAJOR)));
  }

  @Test
  void testCreateVersionMinorSuccess() {
    when(cqlLibraryService.findCqlLibraryById(anyString(), anyString()))
        .thenReturn(existingCqlLibrary);
    when(cqlLibraryRepository.findMaxMinorVersionByLibrarySetIdAndVersionMajor(
            anyString(), anyInt()))
        .thenReturn(Optional.of(Version.parse("1.0.0")));
    when(cqlLibraryRepository.save(any(CqlLibrary.class))).thenReturn(updatedCqlLibrary);
    when(elmTranslatorClient.getElmJson(anyString(), anyString(), anyString(), anyString()))
        .thenReturn(ElmJson.builder().json("{}").xml("<></>").build());
    when(elmTranslatorClient.hasErrors(any(ElmJson.class))).thenReturn(false);
    versionService.createVersion("testCqlLibraryId", false, "testUser", "accesstoken");
    verify(cqlLibraryRepository, times(1)).save(cqlLibraryArgumentCaptor.capture());
    CqlLibrary savedValue = cqlLibraryArgumentCaptor.getValue();

    assertFalse(savedValue.isDraft());
    assertThat(savedValue.getVersion().toString(), is(equalTo("1.1.000")));

    verify(actionLogService, times(1))
        .logAction(
            targetIdArgumentCaptor.capture(),
            actionTypeArgumentCaptor.capture(),
            anyString(),
            anyString(),
            anyString());
    assertThat(targetIdArgumentCaptor.getValue(), is(equalTo("testCqlLibraryId")));
    assertThat(actionTypeArgumentCaptor.getValue(), is(equalTo(ActionType.VERSIONED_MINOR)));
  }

  @Test
  void testCreateDraftThrowsExceptionForResourceNotFound() {
    doThrow(new ResourceNotFoundException("CQL Library", "Library1"))
        .when(cqlLibraryService)
        .findCqlLibraryById(anyString(), anyString());
    assertThrows(
        ResourceNotFoundException.class,
        () ->
            versionService.createDraft(
                "testCqlLibraryId", "Library1", ModelType.QI_CORE.getValue(), "testUser"));
  }

  @Test
  void logsDraftActionSuccessfully() {
    String savedCqlLibraryId = "testCqlLibraryId";
    String username = "testUser";
    String version = "1.0.000";

    actionLogService.logAction(
        savedCqlLibraryId,
        ActionType.DRAFTED,
        username,
        "actionLog",
        String.format("Draft created from version %s", version));

    verify(actionLogService, times(1))
        .logAction(
            targetIdArgumentCaptor.capture(),
            actionTypeArgumentCaptor.capture(),
            anyString(),
            anyString(),
            anyString());
    assertThat(targetIdArgumentCaptor.getValue(), is(equalTo("testCqlLibraryId")));
    assertThat(actionTypeArgumentCaptor.getValue(), is(equalTo(ActionType.DRAFTED)));
  }

  @Test
  void testCreateDraftThrowsExceptionForAuthorization() {
    when(cqlLibraryService.findCqlLibraryById(anyString(), anyString()))
        .thenReturn(existingCqlLibrary);
    doNothing().when(cqlLibraryService).checkDuplicateCqlLibraryName(anyString());
    doThrow(new PermissionDeniedException("CQL Library", "testCqlLibraryId", "randomUser"))
        .when(cqlLibraryAccessControlService)
        .checkAccessPermissions(any(CqlLibrary.class), anyString());

    assertThrows(
        PermissionDeniedException.class,
        () ->
            versionService.createDraft(
                "testCqlLibraryId", "Library1", ModelType.QI_CORE.getValue(), "randomUser"));
  }

  private static Stream<Arguments> draftModelTransitions() {
    Set<String> blockedTransitions =
        Set.of(
            "QI_CORE->QI_CORE",
            "QI_CORE_6_0_0->QI_CORE",
            "US_QUALITY_CORE_0_5_0->QI_CORE",
            "US_QUALITY_CORE_0_5_0->QI_CORE_6_0_0");
    return Arrays.stream(ModelType.values())
        .flatMap(
            source ->
                Arrays.stream(ModelType.values())
                    .map(
                        target ->
                            Arguments.of(
                                source,
                                target,
                                !blockedTransitions.contains(source.name() + "->" + target.name())
                                    && ((source == ModelType.QDM_5_6)
                                        == (target == ModelType.QDM_5_6))
                                    && (source != ModelType.QI_CORE
                                        || target == ModelType.QI_CORE_6_0_0
                                        || target == ModelType.US_QUALITY_CORE_0_5_0))));
  }

  @ParameterizedTest(name = "{0} -> {1}: allowed={2}")
  @MethodSource("draftModelTransitions")
  void testCreateDraftValidatesModelCompatibility(
      ModelType source, ModelType target, boolean allowed) {
    CqlLibrary library =
        existingCqlLibrary.toBuilder()
            .cqlLibraryName("TestLibrary")
            .draft(false)
            .model(source.getValue())
            .build();
    when(cqlLibraryService.findCqlLibraryById(library.getId(), "testUser")).thenReturn(library);
    if (source == ModelType.QI_CORE) {
      when(cqlLibraryService.getLibrariesByLibrarySetId(library.getLibrarySetId(), true, null))
          .thenReturn(List.of());
    }

    if (allowed) {
      when(cqlLibraryRepository.save(any(CqlLibrary.class)))
          .thenAnswer(invocation -> invocation.getArgument(0, CqlLibrary.class));

      CqlLibrary draft =
          versionService.createDraft(
              library.getId(), library.getCqlLibraryName(), target.getValue(), "testUser");

      assertEquals(target.getValue(), draft.getModel());
      assertEquals(library.getVersion(), draft.getVersion());
      assertTrue(draft.isDraft());
      verify(cqlLibraryRepository).save(draft);
    } else {
      ResourceNotDraftableException exception =
          assertThrows(
              ResourceNotDraftableException.class,
              () ->
                  versionService.createDraft(
                      library.getId(), library.getCqlLibraryName(), target.getValue(), "testUser"));

      assertThat(
          exception.getMessage(),
          containsString(
              "You cannot draft a "
                  + source.getValue()
                  + " library to a "
                  + target.getValue()
                  + " library."));
      assertEquals(source.getValue(), library.getModel());
      assertFalse(library.isDraft());
      verify(cqlLibraryRepository, never()).save(any(CqlLibrary.class));
      verifyNoInteractions(actionLogService);
    }
  }

  @Test
  void testCreateDraftSuccesfullyDraftsForSharedUser() {
    AclSpecification aclSpecification = new AclSpecification();
    aclSpecification.setUserId("sharedUser");
    aclSpecification.setRoles(Set.of(RoleEnum.SHARED_WITH));
    CqlLibrary existingCqlLibrary1 =
        existingCqlLibrary.toBuilder()
            .draft(false)
            .cql(
                "library testCql version '1.0.000'\nusing QICore version '4.1.1'\nusing FHIR version '4.0.1'")
            .librarySet(
                LibrarySet.builder()
                    .librarySetId("testLibrarySetId")
                    .owner("testUser")
                    .acls(List.of(aclSpecification))
                    .build())
            .build();

    CqlLibrary clonedCqlLibrary = existingCqlLibrary1.toBuilder().build();
    when(cqlLibraryService.findCqlLibraryById(anyString(), anyString()))
        .thenReturn(existingCqlLibrary1);
    when(cqlLibraryRepository.save(any(CqlLibrary.class))).thenReturn(clonedCqlLibrary);
    doNothing().when(cqlLibraryService).checkDuplicateCqlLibraryName(anyString());
    when(cqlLibraryRepository.existsByLibrarySetIdAndDraft(anyString(), anyBoolean()))
        .thenReturn(false);

    LibraryListDTO libraryDto =
        LibraryListDTO.builder().id("testCqlLibraryId").model(ModelType.QI_CORE.getValue()).build();
    when(cqlLibraryService.getLibrariesByLibrarySetId(anyString(), anyBoolean(), any()))
        .thenReturn((List.of(libraryDto)));

    versionService.createDraft(
        "testCqlLibraryId",
        "testNewCqlLibraryName",
        ModelType.QI_CORE_6_0_0.getValue(),
        "sharedUser");
    verify(cqlLibraryRepository, times(1)).save(cqlLibraryArgumentCaptor.capture());
    CqlLibrary savedValue = cqlLibraryArgumentCaptor.getValue();

    assertThat(savedValue.getCqlLibraryName(), is(equalTo("testNewCqlLibraryName")));
    assertTrue(savedValue.isDraft());
    // version and groupId should not change
    assertThat(savedValue.getVersion(), is(equalTo(existingCqlLibrary.getVersion())));
    assertThat(savedValue.getLibrarySetId(), is(equalTo(existingCqlLibrary.getLibrarySetId())));
    assertTrue(savedValue.getCql().contains("using FHIR version '4.0.1'"));
  }

  @Test
  void testCreateDraftSuccess() {
    CqlLibrary existingCqlLibrary1 = existingCqlLibrary.toBuilder().draft(false).build();
    CqlLibrary clonedCqlLibrary = existingCqlLibrary1.toBuilder().build();

    when(cqlLibraryService.findCqlLibraryById(anyString(), anyString()))
        .thenReturn(existingCqlLibrary1);
    when(cqlLibraryRepository.save(any(CqlLibrary.class))).thenReturn(clonedCqlLibrary);
    doNothing().when(cqlLibraryService).checkDuplicateCqlLibraryName(anyString());
    when(cqlLibraryRepository.existsByLibrarySetIdAndDraft(anyString(), anyBoolean()))
        .thenReturn(false);

    LibraryListDTO libraryDto =
        LibraryListDTO.builder().id("testCqlLibraryId").model(ModelType.QI_CORE.getValue()).build();
    when(cqlLibraryService.getLibrariesByLibrarySetId(anyString(), anyBoolean(), any()))
        .thenReturn((List.of(libraryDto)));

    versionService.createDraft(
        "testCqlLibraryId",
        "testNewCqlLibraryName",
        ModelType.QI_CORE_6_0_0.getValue(),
        "testUser");
    verify(cqlLibraryRepository, times(1)).save(cqlLibraryArgumentCaptor.capture());
    CqlLibrary savedValue = cqlLibraryArgumentCaptor.getValue();

    assertThat(savedValue.getCqlLibraryName(), is(equalTo("testNewCqlLibraryName")));
    assertTrue(savedValue.isDraft());
    // version and groupId should not change
    assertThat(savedValue.getVersion(), is(equalTo(existingCqlLibrary.getVersion())));
    assertThat(savedValue.getLibrarySetId(), is(equalTo(existingCqlLibrary.getLibrarySetId())));
    verify(actionLogService, times(1))
        .logAction(
            targetIdArgumentCaptor.capture(),
            actionTypeArgumentCaptor.capture(),
            anyString(),
            anyString(),
            anyString());
    assertThat(targetIdArgumentCaptor.getValue(), is(equalTo("testCqlLibraryId")));
    assertThat(actionTypeArgumentCaptor.getValue(), is(equalTo(ActionType.DRAFTED)));
  }

  @Test
  void testCreateDraftDoesNotAllowQiCoreToQdm() {
    CqlLibrary existingCqlLibrary1 = existingCqlLibrary.toBuilder().draft(false).build();

    when(cqlLibraryService.findCqlLibraryById(anyString(), anyString()))
        .thenReturn(existingCqlLibrary1);
    doNothing().when(cqlLibraryService).checkDuplicateCqlLibraryName(anyString());
    when(cqlLibraryRepository.existsByLibrarySetIdAndDraft(anyString(), anyBoolean()))
        .thenReturn(false);

    LibraryListDTO libraryDto =
        LibraryListDTO.builder().id("testCqlLibraryId").model(ModelType.QI_CORE.getValue()).build();
    when(cqlLibraryService.getLibrariesByLibrarySetId(anyString(), anyBoolean(), any()))
        .thenReturn((List.of(libraryDto)));

    assertThrows(
        ResourceNotDraftableException.class,
        () ->
            versionService.createDraft(
                "testCqlLibraryId",
                "testNewCqlLibraryName",
                ModelType.QDM_5_6.getValue(),
                "testUser"));
    verify(cqlLibraryRepository, never()).save(any(CqlLibrary.class));
  }

  @Test
  void testCreateDraftDoesNotAllowUsQualityCoreToQdm() {
    CqlLibrary existingCqlLibrary1 =
        existingCqlLibrary.toBuilder()
            .model(ModelType.US_QUALITY_CORE_0_5_0.getValue())
            .draft(false)
            .build();

    when(cqlLibraryService.findCqlLibraryById(anyString(), anyString()))
        .thenReturn(existingCqlLibrary1);
    when(cqlLibraryRepository.existsByLibrarySetIdAndDraft(anyString(), anyBoolean()))
        .thenReturn(false);

    assertThrows(
        ResourceNotDraftableException.class,
        () ->
            versionService.createDraft(
                "testCqlLibraryId",
                "testNewCqlLibraryName",
                ModelType.QDM_5_6.getValue(),
                "testUser"));
    verify(cqlLibraryRepository, never()).save(any(CqlLibrary.class));
  }

  @Test
  void testQdmLibraryCanBeDraftedToQdm() {
    CqlLibrary qdmLibrary =
        existingCqlLibrary.toBuilder().model(ModelType.QDM_5_6.getValue()).build();

    assertTrue(versionService.isValidDraftableVersion(qdmLibrary, ModelType.QDM_5_6.getValue()));
  }

  @Test
  void testCreateDraftSuccessWhenModelUpdatesToUsCore() {
    CqlLibrary existingCqlLibrary1 =
        existingCqlLibrary.toBuilder()
            .cql(
                "library testCql version '1.0.000'\nusing QICore version '4.1.1'\nusing FHIR version '4.0.1'")
            .draft(false)
            .build();
    CqlLibrary clonedCqlLibrary = existingCqlLibrary1.toBuilder().build();

    when(cqlLibraryService.findCqlLibraryById(anyString(), anyString()))
        .thenReturn(existingCqlLibrary1);
    when(cqlLibraryRepository.save(any(CqlLibrary.class))).thenReturn(clonedCqlLibrary);
    doNothing().when(cqlLibraryService).checkDuplicateCqlLibraryName(anyString());
    when(cqlLibraryRepository.existsByLibrarySetIdAndDraft(anyString(), anyBoolean()))
        .thenReturn(false);

    LibraryListDTO libraryDto =
        LibraryListDTO.builder().id("testCqlLibraryId").model(ModelType.QI_CORE.getValue()).build();
    when(cqlLibraryService.getLibrariesByLibrarySetId(anyString(), anyBoolean(), any()))
        .thenReturn((List.of(libraryDto)));

    versionService.createDraft(
        "testCqlLibraryId",
        "testNewCqlLibraryName",
        ModelType.US_QUALITY_CORE_0_5_0.getValue(),
        "testUser");
    verify(cqlLibraryRepository, times(1)).save(cqlLibraryArgumentCaptor.capture());
    CqlLibrary savedValue = cqlLibraryArgumentCaptor.getValue();

    assertThat(savedValue.getCqlLibraryName(), is(equalTo("testNewCqlLibraryName")));
    assertTrue(savedValue.isDraft());
    // version and groupId should not change
    assertThat(savedValue.getVersion(), is(equalTo(existingCqlLibrary.getVersion())));
    assertThat(savedValue.getLibrarySetId(), is(equalTo(existingCqlLibrary.getLibrarySetId())));
    assertThat(savedValue.getModel(), is(equalTo(ModelType.US_QUALITY_CORE_0_5_0.getValue())));
    assertThat(
        savedValue.getCql(), containsStringIgnoringCase("using USQualityCore version '0.5.0'"));
  }

  @Test
  void testCreateDraftThrowsExceptionWhenDraftAlreadyExists() {
    CqlLibrary existingCqlLibrary1 =
        existingCqlLibrary.toBuilder().draft(false).librarySetId("testLibrarySetId").build();
    when(cqlLibraryService.findCqlLibraryById(anyString(), anyString()))
        .thenReturn(existingCqlLibrary1);
    doNothing().when(cqlLibraryService).checkDuplicateCqlLibraryName(anyString());
    when(cqlLibraryRepository.existsByLibrarySetIdAndDraft(anyString(), anyBoolean()))
        .thenReturn(true);

    assertThrows(
        ResourceNotDraftableException.class,
        () ->
            versionService.createDraft(
                "testCqlLibraryId",
                "testNewCqlLibraryName",
                ModelType.QI_CORE_6_0_0.getValue(),
                "testUser"));
  }

  @Test
  public void testGetNextVersionReturnsIncrementedMajorVersion() {
    CqlLibrary lib =
        CqlLibrary.builder().librarySetId("librarySet1").version(Version.parse("1.0.0")).build();
    when(cqlLibraryRepository.findMaxVersionByLibrarySetId(anyString()))
        .thenReturn(Optional.of(Version.parse("1.0.0")));
    Version nextVersion = versionService.getNextVersion(lib, true);
    assertThat(nextVersion, is(equalTo(Version.parse("2.0.0"))));
  }

  @Test
  public void testGetNextVersionReturnsIncrementedMajorVersionIgnoringMinor() {
    CqlLibrary lib =
        CqlLibrary.builder().librarySetId("librarySet1").version(Version.parse("1.0.0")).build();
    when(cqlLibraryRepository.findMaxVersionByLibrarySetId(anyString()))
        .thenReturn(Optional.of(Version.parse("2.4.0")));
    Version nextVersion = versionService.getNextVersion(lib, true);
    assertThat(nextVersion, is(equalTo(Version.parse("3.0.0"))));
  }

  @Test
  public void testGetNextVersionReturnsIncrementedMinorVersion() {
    CqlLibrary lib =
        CqlLibrary.builder().librarySetId("librarySet1").version(Version.parse("1.2.0")).build();
    when(cqlLibraryRepository.findMaxMinorVersionByLibrarySetIdAndVersionMajor(
            anyString(), anyInt()))
        .thenReturn(Optional.of(Version.parse("1.3.0")));
    Version nextVersion = versionService.getNextVersion(lib, false);
    assertThat(nextVersion, is(equalTo(Version.parse("1.4.0"))));
  }

  @Test
  public void testRuntimeExceptionIsRethrownForMaxVersion() {
    Exception cause = new RuntimeException("The CAUSE!!");
    when(cqlLibraryRepository.findMaxVersionByLibrarySetId(anyString())).thenThrow(cause);
    CqlLibrary lib =
        CqlLibrary.builder().librarySetId("librarySet1").version(Version.parse("1.0.0")).build();
    assertThrows(
        RuntimeException.class,
        () -> versionService.getNextVersion(lib, true),
        "Unable to update version number");
    verify(cqlLibraryRepository, times(1)).findMaxVersionByLibrarySetId(anyString());
  }

  @Test
  public void testRuntimeExceptionIsRethrownForMaxMinorVersion() {
    Exception cause = new RuntimeException("The CAUSE!!");
    when(cqlLibraryRepository.findMaxMinorVersionByLibrarySetIdAndVersionMajor(
            anyString(), anyInt()))
        .thenThrow(cause);
    CqlLibrary lib =
        CqlLibrary.builder().librarySetId("librarySet1").version(Version.parse("1.0.0")).build();
    assertThrows(
        InternalServerErrorException.class,
        () -> versionService.getNextVersion(lib, false),
        "Unable to update version number");
    verify(cqlLibraryRepository, times(1))
        .findMaxMinorVersionByLibrarySetIdAndVersionMajor(anyString(), anyInt());
  }

  @Test
  public void testIsDraftableReturnsTrueForNull() {
    boolean output = versionService.isDraftable(null);
    assertThat(output, is(true));
  }

  @Test
  public void testIsDraftableReturnsTrueForNoExistingDraft() {
    when(cqlLibraryRepository.existsByLibrarySetIdAndDraft(anyString(), anyBoolean()))
        .thenReturn(false);
    boolean output =
        versionService.isDraftable(CqlLibrary.builder().librarySetId("librarySet1").build());
    assertThat(output, is(true));
  }

  @Test
  public void testIsDraftableReturnsFalseForExistingDraft() {
    when(cqlLibraryRepository.existsByLibrarySetIdAndDraft(anyString(), anyBoolean()))
        .thenReturn(true);
    boolean output =
        versionService.isDraftable(CqlLibrary.builder().librarySetId("librarySet1").build());
    assertThat(output, is(false));
  }

  @Test
  void testIsQiCore411AndHasOtherQiCoreLibraryReturnsFalse() {
    CqlLibrary existingCqlLibrary1 =
        existingCqlLibrary.toBuilder().model(ModelType.QI_CORE_6_0_0.getValue()).build();
    boolean result = versionService.isQiCore411AndHasOtherQiCoreLibrary(existingCqlLibrary1);
    assertFalse(result);
  }

  @Test
  void testIsQiCore411AndHasOtherQiCoreLibraryReturnsFalseNoOtherQiCore() {
    LibraryListDTO libraryDto =
        LibraryListDTO.builder().id("testCqlLibraryId").model(ModelType.QI_CORE.getValue()).build();
    when(cqlLibraryService.getLibrariesByLibrarySetId(anyString(), anyBoolean(), any()))
        .thenReturn((List.of(libraryDto)));
    boolean result = versionService.isQiCore411AndHasOtherQiCoreLibrary(existingCqlLibrary);
    assertFalse(result);
  }

  @Test
  void testIsQiCore411AndHasOtherQiCoreLibraryReturnsFalseQdm() {
    LibraryListDTO libraryDto =
        LibraryListDTO.builder()
            .id("testCqlLibraryId2")
            .model(ModelType.QDM_5_6.getValue())
            .build();
    when(cqlLibraryService.getLibrariesByLibrarySetId(anyString(), anyBoolean(), any()))
        .thenReturn((List.of(libraryDto)));
    boolean result = versionService.isQiCore411AndHasOtherQiCoreLibrary(existingCqlLibrary);
    assertFalse(result);
  }

  @Test
  void testIsQiCore411AndHasOtherQiCoreLibraryReturnsTrue() {
    LibraryListDTO libraryDto =
        LibraryListDTO.builder()
            .id("testCqlLibraryId2")
            .model(ModelType.QI_CORE_6_0_0.getValue())
            .build();
    when(cqlLibraryService.getLibrariesByLibrarySetId(anyString(), anyBoolean(), any()))
        .thenReturn((List.of(libraryDto)));
    boolean result = versionService.isQiCore411AndHasOtherQiCoreLibrary(existingCqlLibrary);
    assertTrue(result);
  }

  @Test
  void testCreateDraftThrowsExceptionForQiCore411DraftOffQiCore600() {
    CqlLibrary existingCqlLibrary1 = existingCqlLibrary.toBuilder().draft(false).build();

    when(cqlLibraryService.findCqlLibraryById(anyString(), anyString()))
        .thenReturn(existingCqlLibrary1);
    doNothing().when(cqlLibraryService).checkDuplicateCqlLibraryName(anyString());
    when(cqlLibraryRepository.existsByLibrarySetIdAndDraft(anyString(), anyBoolean()))
        .thenReturn(false);

    LibraryListDTO libraryDto =
        LibraryListDTO.builder()
            .id("testCqlLibraryId2")
            .model(ModelType.QI_CORE_6_0_0.getValue())
            .build();
    when(cqlLibraryService.getLibrariesByLibrarySetId(anyString(), anyBoolean(), any()))
        .thenReturn((List.of(libraryDto)));

    assertThrows(
        ResourceNotDraftableException.class,
        () ->
            versionService.createDraft(
                "testCqlLibraryId",
                "testNewCqlLibraryName",
                ModelType.QI_CORE.getValue(),
                "testUser"));
  }

  @Test
  void testCreateDraftThrowsExceptionForQiCore600WithQiCore411Model() {
    CqlLibrary existingCqlLibrary1 =
        existingCqlLibrary.toBuilder()
            .draft(false)
            .model(ModelType.QI_CORE_6_0_0.getValue())
            .build();

    when(cqlLibraryService.findCqlLibraryById(anyString(), anyString()))
        .thenReturn(existingCqlLibrary1);
    doNothing().when(cqlLibraryService).checkDuplicateCqlLibraryName(anyString());
    when(cqlLibraryRepository.existsByLibrarySetIdAndDraft(anyString(), anyBoolean()))
        .thenReturn(false);

    assertThrows(
        ResourceNotDraftableException.class,
        () ->
            versionService.createDraft(
                "testCqlLibraryId",
                "testNewCqlLibraryName",
                ModelType.QI_CORE.getValue(),
                "testUser"));
  }

  @Test
  void testCreateDraftQiCore600Successfully() {
    CqlLibrary existingCqlLibrary1 =
        existingCqlLibrary.toBuilder()
            .draft(false)
            .model(ModelType.QI_CORE_6_0_0.getValue())
            .build();
    CqlLibrary clonedCqlLibrary = existingCqlLibrary1.toBuilder().build();
    when(cqlLibraryService.findCqlLibraryById(anyString(), anyString()))
        .thenReturn(existingCqlLibrary1);
    when(cqlLibraryRepository.existsByLibrarySetIdAndDraft(anyString(), anyBoolean()))
        .thenReturn(false);
    when(cqlLibraryRepository.save(any(CqlLibrary.class))).thenReturn(clonedCqlLibrary);

    versionService.createDraft(
        "testCqlLibraryId", "testCqlLibraryName", ModelType.QI_CORE_6_0_0.getValue(), "testUser");

    verify(cqlLibraryRepository, times(1)).save(cqlLibraryArgumentCaptor.capture());
    CqlLibrary savedValue = cqlLibraryArgumentCaptor.getValue();

    assertThat(savedValue.getCqlLibraryName(), is(equalTo("testCqlLibraryName")));
    assertTrue(savedValue.isDraft());
    // version and groupId should not change
    assertThat(savedValue.getVersion(), is(equalTo(existingCqlLibrary.getVersion())));
    assertThat(savedValue.getLibrarySetId(), is(equalTo(existingCqlLibrary.getLibrarySetId())));
  }

  @Test
  void testCreateDraftThrowsExceptionWhenLibraryIsDraft() {
    when(cqlLibraryService.findCqlLibraryById(anyString(), anyString()))
        .thenReturn(existingCqlLibrary);
    doNothing().when(cqlLibraryService).checkDuplicateCqlLibraryName(anyString());

    assertThrows(
        ResourceNotDraftableException.class,
        () ->
            versionService.createDraft(
                "testCqlLibraryId",
                "testNewCqlLibraryName",
                ModelType.QI_CORE_6_0_0.getValue(),
                "testUser"));
  }

  @Test
  void testCreateVersionThrowsResourceLockedExceptionIfLibraryIsLocked() {
    when(cqlLibraryService.findCqlLibraryById(anyString(), anyString()))
        .thenReturn(existingCqlLibrary);
    LockInfo lock = LockInfo.builder().isLocked(true).lockedBy("anotherUser").build();
    when(cqlLibraryLockService.lockCqlLibrary(anyString(), anyString())).thenReturn(lock);

    assertThrows(
        ResourceLockedException.class,
        () -> versionService.createVersion("testCqlLibraryId", true, "testUser", "accesstoken"));
  }

  @Test
  void testCreateVersionSuccessWithLocking() {
    when(cqlLibraryService.findCqlLibraryById(anyString(), anyString()))
        .thenReturn(existingCqlLibrary);
    when(cqlLibraryLockService.lockCqlLibrary(anyString(), anyString())).thenReturn(null);
    when(cqlLibraryRepository.findMaxVersionByLibrarySetId(anyString()))
        .thenReturn(Optional.of(Version.parse("1.0.0")));
    when(cqlLibraryRepository.save(any(CqlLibrary.class))).thenReturn(updatedCqlLibrary);
    when(elmTranslatorClient.getElmJson(anyString(), anyString(), anyString(), anyString()))
        .thenReturn(ElmJson.builder().json("{}").xml("<></>").build());
    when(elmTranslatorClient.hasErrors(any(ElmJson.class))).thenReturn(false);

    versionService.createVersion("testCqlLibraryId", true, "testUser", "accesstoken");

    verify(cqlLibraryRepository, times(1)).save(cqlLibraryArgumentCaptor.capture());
    CqlLibrary savedValue = cqlLibraryArgumentCaptor.getValue();

    assertFalse(savedValue.isDraft());
    assertThat(savedValue.getVersion().toString(), is(equalTo("2.0.000")));
    assertThat(savedValue.getLibrarySetId(), is(equalTo(existingCqlLibrary.getLibrarySetId())));

    verify(actionLogService, times(1))
        .logAction(
            targetIdArgumentCaptor.capture(),
            actionTypeArgumentCaptor.capture(),
            anyString(),
            anyString(),
            anyString());
    assertThat(targetIdArgumentCaptor.getValue(), is(equalTo("testCqlLibraryId")));
    assertThat(actionTypeArgumentCaptor.getValue(), is(equalTo(ActionType.VERSIONED_MAJOR)));
    verify(cqlLibraryLockService, times(1))
        .lockCqlLibrary(targetIdArgumentCaptor.capture(), userIdArgumentCaptor.capture());
    assertThat(userIdArgumentCaptor.getValue(), is(equalTo("testUser")));
    verify(cqlLibraryLockService, times(1))
        .unlockCqlLibrary(targetIdArgumentCaptor.capture(), userIdArgumentCaptor.capture());
  }

  @Test
  void testCreateVersionSuccessWhenLockInfoIsNotLocked() {
    when(cqlLibraryService.findCqlLibraryById(anyString(), anyString()))
        .thenReturn(existingCqlLibrary);
    LockInfo lock = LockInfo.builder().isLocked(false).lockedBy("anotherUser").build();
    when(cqlLibraryLockService.lockCqlLibrary(anyString(), anyString())).thenReturn(lock);

    when(cqlLibraryRepository.findMaxVersionByLibrarySetId(anyString()))
        .thenReturn(Optional.of(Version.parse("1.0.0")));
    when(cqlLibraryRepository.save(any(CqlLibrary.class))).thenReturn(updatedCqlLibrary);
    when(elmTranslatorClient.getElmJson(anyString(), anyString(), anyString(), anyString()))
        .thenReturn(ElmJson.builder().json("{}").xml("<></>").build());
    when(elmTranslatorClient.hasErrors(any(ElmJson.class))).thenReturn(false);

    versionService.createVersion("testCqlLibraryId", true, "testUser", "accesstoken");

    verify(cqlLibraryRepository, times(1)).save(cqlLibraryArgumentCaptor.capture());
    CqlLibrary savedValue = cqlLibraryArgumentCaptor.getValue();

    assertFalse(savedValue.isDraft());
    assertThat(savedValue.getVersion().toString(), is(equalTo("2.0.000")));
    assertThat(savedValue.getLibrarySetId(), is(equalTo(existingCqlLibrary.getLibrarySetId())));

    verify(actionLogService, times(1))
        .logAction(
            targetIdArgumentCaptor.capture(),
            actionTypeArgumentCaptor.capture(),
            anyString(),
            anyString(),
            anyString());
    assertThat(targetIdArgumentCaptor.getValue(), is(equalTo("testCqlLibraryId")));
    assertThat(actionTypeArgumentCaptor.getValue(), is(equalTo(ActionType.VERSIONED_MAJOR)));
    verify(cqlLibraryLockService, times(1))
        .lockCqlLibrary(targetIdArgumentCaptor.capture(), userIdArgumentCaptor.capture());
    assertThat(userIdArgumentCaptor.getValue(), is(equalTo("testUser")));
    verify(cqlLibraryLockService, times(1))
        .unlockCqlLibrary(targetIdArgumentCaptor.capture(), userIdArgumentCaptor.capture());
  }

  @Test
  void testCreateVersionSuccessWhenLockInfoIsLockedBySameUser() {
    when(cqlLibraryService.findCqlLibraryById(anyString(), anyString()))
        .thenReturn(existingCqlLibrary);
    LockInfo lock = LockInfo.builder().isLocked(true).lockedBy("testUser").build();
    when(cqlLibraryLockService.lockCqlLibrary(anyString(), anyString())).thenReturn(lock);
    when(cqlLibraryRepository.findMaxVersionByLibrarySetId(anyString()))
        .thenReturn(Optional.of(Version.parse("1.0.0")));
    when(cqlLibraryRepository.save(any(CqlLibrary.class))).thenReturn(updatedCqlLibrary);
    when(elmTranslatorClient.getElmJson(anyString(), anyString(), anyString(), anyString()))
        .thenReturn(ElmJson.builder().json("{}").xml("<></>").build());
    when(elmTranslatorClient.hasErrors(any(ElmJson.class))).thenReturn(false);

    versionService.createVersion("testCqlLibraryId", true, "testUser", "accesstoken");

    verify(cqlLibraryRepository, times(1)).save(cqlLibraryArgumentCaptor.capture());
    CqlLibrary savedValue = cqlLibraryArgumentCaptor.getValue();

    assertFalse(savedValue.isDraft());
    assertThat(savedValue.getVersion().toString(), is(equalTo("2.0.000")));
    assertThat(savedValue.getLibrarySetId(), is(equalTo(existingCqlLibrary.getLibrarySetId())));

    verify(actionLogService, times(1))
        .logAction(
            targetIdArgumentCaptor.capture(),
            actionTypeArgumentCaptor.capture(),
            anyString(),
            anyString(),
            anyString());
    assertThat(targetIdArgumentCaptor.getValue(), is(equalTo("testCqlLibraryId")));
    assertThat(actionTypeArgumentCaptor.getValue(), is(equalTo(ActionType.VERSIONED_MAJOR)));
    verify(cqlLibraryLockService, times(1))
        .lockCqlLibrary(targetIdArgumentCaptor.capture(), userIdArgumentCaptor.capture());
    assertThat(userIdArgumentCaptor.getValue(), is(equalTo("testUser")));
    verify(cqlLibraryLockService, times(1))
        .unlockCqlLibrary(targetIdArgumentCaptor.capture(), userIdArgumentCaptor.capture());
  }

  @Test
  void testCreateVersionThrowsPersistHapiFhirCqlLibraryExceptionWhenGetElmJson() {
    when(cqlLibraryService.findCqlLibraryById(anyString(), anyString()))
        .thenReturn(existingCqlLibrary);
    when(cqlLibraryRepository.findMaxVersionByLibrarySetId(anyString()))
        .thenReturn(Optional.of(Version.parse("1.0.0")));
    when(elmTranslatorClient.getElmJson(anyString(), anyString(), anyString(), anyString()))
        .thenThrow(new RuntimeException("Elm translator down"));

    assertThrows(
        PersistHapiFhirCqlLibraryException.class,
        () -> versionService.createVersion("testCqlLibraryId", true, "testUser", "accesstoken"));
  }

  @Test
  void testUpdateUsingStatementUSQualityCoreAddsUSCoreWhenNotExists() throws Exception {
    String cql = "using USQualityCore version '0.5.0'\ndefine x: 1";
    String result =
        (String) invokeUpdateUsingStatement(ModelType.US_QUALITY_CORE_0_5_0.getValue(), cql);

    assertTrue(result.contains("using USCore version '6.1.0-derived'"));
    assertTrue(result.contains("using FHIR version '4.0.1'"));
  }

  @Test
  void testUpdateUsingStatementUSQualityCoreReplacesUSCoreWhenExists() throws Exception {
    String cql = "using USQualityCore version '0.5.0'\nusing USCore version '3.0.0'\ndefine x: 1";
    String result =
        (String) invokeUpdateUsingStatement(ModelType.US_QUALITY_CORE_0_5_0.getValue(), cql);

    assertFalse(result.contains("using USCore version '3.0.0'"));
    assertTrue(result.contains("using USCore version '6.1.0-derived'"));
    assertTrue(result.contains("using FHIR version '4.0.1'"));
  }

  @Test
  void testUpdateUsingStatementUSQualityCoreDoesNotAddFHIRWhenExists() throws Exception {
    String cql = "using USQualityCore version '0.5.0'\nusing FHIR version '4.0.0'\ndefine x: 1";
    String result =
        (String) invokeUpdateUsingStatement(ModelType.US_QUALITY_CORE_0_5_0.getValue(), cql);

    assertTrue(result.contains("using USCore version '6.1.0-derived'"));
    assertTrue(result.contains("using FHIR version '4.0.0'"));
    assertFalse(result.contains("using FHIR version '4.0.1'\nusing FHIR"));
  }

  @Test
  void testUpdateUsingStatementUSQualityCoreWithBothUSCoreAndFHIRPresent() throws Exception {
    String cql =
        "using USQualityCore version '0.5.0'\nusing USCore version '5.0.0'\nusing FHIR version '4.0.0'\ndefine x: 1";
    String result =
        (String) invokeUpdateUsingStatement(ModelType.US_QUALITY_CORE_0_5_0.getValue(), cql);

    assertTrue(result.contains("using USCore version '6.1.0-derived'"));
    assertTrue(result.contains("using FHIR version '4.0.0'"));
    assertFalse(result.contains("using FHIR version '4.0.1'"));
  }

  @Test
  void testUpdateUsingStatementQICoreReplacesQICoreOnly() throws Exception {
    String cql = "using QICore version '4.1.1'\ndefine x: 1";
    String result = (String) invokeUpdateUsingStatement(ModelType.QI_CORE_6_0_0.getValue(), cql);

    assertTrue(result.contains("using QICore version '6.0.0'"));
    assertFalse(result.contains("using USCore"));
    assertFalse(result.contains("using FHIR"));
  }

  @Test
  void testUpdateUsingStatementUSQualityCoreMultipleUSCoreMatches() throws Exception {
    String cql =
        "using USQualityCore version '0.5.0'\nusing USCore version '3.0.0'\ndefine x: using USCore version '2.0.0'";
    String result =
        (String) invokeUpdateUsingStatement(ModelType.US_QUALITY_CORE_0_5_0.getValue(), cql);

    assertTrue(result.contains("using USCore version '6.1.0-derived'"));
    assertTrue(result.contains("using FHIR version '4.0.1'"));
  }

  @Test
  void testUpdateUsingStatementUSQualityCoreDoesNotDuplicateDerivedUSCore() throws Exception {
    String cql =
        "library TestLib4 version '5.0.000'\n"
            + "\n"
            + "using USQualityCore version '0.5.0'\n"
            + "using USCore version '6.1.0-derived'\n"
            + "using FHIR version '4.0.1'\n"
            + "\n"
            + "include FHIRHelpers version '1.0.000' called FHIRHelpers\n"
            + "context Patient";
    String result =
        (String) invokeUpdateUsingStatement(ModelType.US_QUALITY_CORE_0_5_0.getValue(), cql);

    assertThat(result, is(equalTo(cql)));
    assertThat(countOccurrences(result, "using USCore version '6.1.0-derived'"), is(equalTo(1)));
    assertThat(countOccurrences(result, "using FHIR version '4.0.1'"), is(equalTo(1)));
  }

  @Test
  void testUpdateUsingStatementUSQualityCoreIsIdempotent() throws Exception {
    String cql = "using USQualityCore version '0.5.0'\ndefine x: 1";
    String firstPass =
        (String) invokeUpdateUsingStatement(ModelType.US_QUALITY_CORE_0_5_0.getValue(), cql);
    String secondPass =
        (String) invokeUpdateUsingStatement(ModelType.US_QUALITY_CORE_0_5_0.getValue(), firstPass);

    assertThat(secondPass, is(equalTo(firstPass)));
  }

  @Test
  void testUpdateUsingStatementUSQualityCoreAddsSingleFhirWhenMultipleUSCoreMatches()
      throws Exception {
    String cql =
        "using USQualityCore version '0.5.0'\nusing USCore version '3.0.0'\ndefine x: using USCore version '2.0.0'";
    String result =
        (String) invokeUpdateUsingStatement(ModelType.US_QUALITY_CORE_0_5_0.getValue(), cql);

    assertThat(countOccurrences(result, "using FHIR version '4.0.1'"), is(equalTo(1)));
  }

  private int countOccurrences(String source, String target) {
    int count = 0;
    int index = 0;
    while ((index = source.indexOf(target, index)) >= 0) {
      count++;
      index += target.length();
    }
    return count;
  }

  private Object invokeUpdateUsingStatement(String model, String cql) throws Exception {
    var method =
        VersionService.class.getDeclaredMethod("updateUsingStatement", String.class, String.class);
    method.setAccessible(true);
    return method.invoke(versionService, model, cql);
  }
}
