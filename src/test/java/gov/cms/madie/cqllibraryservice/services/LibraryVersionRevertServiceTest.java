package gov.cms.madie.cqllibraryservice.services;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

import gov.cms.madie.cqllibraryservice.exceptions.BadRequestObjectException;
import gov.cms.madie.cqllibraryservice.exceptions.GeneralConflictException;
import gov.cms.madie.cqllibraryservice.exceptions.PermissionDeniedException;
import gov.cms.madie.cqllibraryservice.exceptions.ResourceNotDraftableException;
import gov.cms.madie.cqllibraryservice.exceptions.ResourceNotFoundException;
import gov.cms.madie.cqllibraryservice.repositories.CqlLibraryRepository;
import gov.cms.madie.models.common.ActionType;
import gov.cms.madie.models.common.Version;
import gov.cms.madie.models.library.CqlLibrary;
import gov.cms.madie.models.library.LibrarySet;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class LibraryVersionRevertServiceTest {

  private static final String LIBRARY_ID = "lib-1";
  private static final String LIBRARY_SET_ID = "lib-set-1";
  private static final String OWNER = "owner.user";

  @Mock private CqlLibraryRepository cqlLibraryRepository;
  @Mock private CqlLibraryService cqlLibraryService;
  @Mock private CqlLibraryAccessControlService cqlLibraryAccessControlService;
  @Mock private VersionService versionService;
  @Mock private ActionLogService actionLogService;

  @InjectMocks private LibraryVersionRevertService libraryVersionRevertService;

  private CqlLibrary versionedLibrary() {
    return CqlLibrary.builder()
        .id(LIBRARY_ID)
        .librarySetId(LIBRARY_SET_ID)
        .cqlLibraryName("TestLibrary")
        .version(Version.parse("1.0.001"))
        .draft(false)
        .active(true)
        .cql("library TestLibrary version '1.0.001'\nusing FHIR version '4.0.1'")
        .librarySet(LibrarySet.builder().librarySetId(LIBRARY_SET_ID).owner(OWNER).build())
        .build();
  }

  private void stubVersionLines() {
    when(versionService.generateLibraryContentLine(eq("TestLibrary"), any(Version.class)))
        .thenAnswer(
            invocation ->
                "library TestLibrary version '" + invocation.getArgument(1).toString() + "'");
  }

  private CqlLibrary otherVersion(String id, String version) {
    return CqlLibrary.builder()
        .id(id)
        .librarySetId(LIBRARY_SET_ID)
        .version(Version.parse(version))
        .active(true)
        .build();
  }

  @Test
  void revertVersionRevertsLibraryToDraftAtLowerVersionAndLogsAction() {
    CqlLibrary library = versionedLibrary();
    when(cqlLibraryService.findCqlLibraryById(LIBRARY_ID, OWNER)).thenReturn(library);
    when(cqlLibraryRepository.findByLibrarySetIdAndDraftAndActive(LIBRARY_SET_ID, true, true))
        .thenReturn(Collections.emptyList());
    when(cqlLibraryRepository.findByLibrarySetIdAndActive(LIBRARY_SET_ID, true))
        .thenReturn(List.of(library));
    stubVersionLines();
    when(cqlLibraryRepository.save(any(CqlLibrary.class))).thenAnswer(i -> i.getArgument(0));

    CqlLibrary result =
        libraryVersionRevertService.revertVersion(LIBRARY_ID, "1.0.001", "1.0.000", OWNER);

    assertEquals("1.0.000", result.getVersion().toString());
    assertTrue(result.isDraft());
    assertTrue(result.getCql().contains("library TestLibrary version '1.0.000'"));
    assertEquals(OWNER, result.getLastModifiedBy());
    assertNotNull(result.getLastModifiedAt());
    verify(cqlLibraryAccessControlService).checkAccessPermissions(library, OWNER);

    ArgumentCaptor<String> messageCaptor = ArgumentCaptor.forClass(String.class);
    verify(actionLogService)
        .logAction(
            eq(LIBRARY_ID),
            eq(ActionType.VERSION_REVERT),
            eq(OWNER),
            eq("actionLog"),
            messageCaptor.capture());
    // no " by MADiE Admin" suffix: this is the owner / shared-user flow
    assertEquals("Reverted from version 1.0.001 to 1.0.000", messageCaptor.getValue());
  }

  @Test
  void revertVersionThrowsWhenCurrentVersionDoesNotMatch() {
    when(cqlLibraryService.findCqlLibraryById(LIBRARY_ID, OWNER)).thenReturn(versionedLibrary());

    assertThrows(
        ResourceNotFoundException.class,
        () -> libraryVersionRevertService.revertVersion(LIBRARY_ID, "2.0.000", "1.0.000", OWNER));
    verifyNoInteractions(actionLogService);
  }

  @Test
  void revertVersionThrowsWhenLibraryHasNoVersion() {
    CqlLibrary library = versionedLibrary();
    library.setVersion(null);
    when(cqlLibraryService.findCqlLibraryById(LIBRARY_ID, OWNER)).thenReturn(library);

    assertThrows(
        ResourceNotFoundException.class,
        () -> libraryVersionRevertService.revertVersion(LIBRARY_ID, "1.0.001", "1.0.000", OWNER));
  }

  @Test
  void revertVersionThrowsWhenUserIsNeitherOwnerNorShared() {
    CqlLibrary library = versionedLibrary();
    when(cqlLibraryService.findCqlLibraryById(LIBRARY_ID, "other.user")).thenReturn(library);
    doThrow(new PermissionDeniedException("CQL Library", LIBRARY_ID, "other.user"))
        .when(cqlLibraryAccessControlService)
        .checkAccessPermissions(library, "other.user");

    assertThrows(
        PermissionDeniedException.class,
        () ->
            libraryVersionRevertService.revertVersion(
                LIBRARY_ID, "1.0.001", "1.0.000", "other.user"));
    verify(cqlLibraryRepository, never()).save(any(CqlLibrary.class));
  }

  @Test
  void revertVersionThrowsWhenLibrarySetAlreadyHasAnotherDraft() {
    CqlLibrary library = versionedLibrary();
    when(cqlLibraryService.findCqlLibraryById(LIBRARY_ID, OWNER)).thenReturn(library);
    when(cqlLibraryRepository.findByLibrarySetIdAndDraftAndActive(LIBRARY_SET_ID, true, true))
        .thenReturn(List.of(otherVersion("lib-draft", "1.0.002")));

    assertThrows(
        ResourceNotDraftableException.class,
        () -> libraryVersionRevertService.revertVersion(LIBRARY_ID, "1.0.001", "1.0.000", OWNER));
  }

  @Test
  void revertVersionThrowsWhenDraftVersionIsMalformed() {
    CqlLibrary library = versionedLibrary();
    when(cqlLibraryService.findCqlLibraryById(LIBRARY_ID, OWNER)).thenReturn(library);
    when(cqlLibraryRepository.findByLibrarySetIdAndDraftAndActive(LIBRARY_SET_ID, true, true))
        .thenReturn(Collections.emptyList());

    BadRequestObjectException exception =
        assertThrows(
            BadRequestObjectException.class,
            () -> libraryVersionRevertService.revertVersion(LIBRARY_ID, "1.0.001", "1.0.0", OWNER));
    assertEquals(LibraryVersionRevertService.VERSION_FORMAT_ERROR, exception.getMessage());
  }

  @Test
  void revertVersionThrowsWhenDraftVersionIsNull() {
    CqlLibrary library = versionedLibrary();
    when(cqlLibraryService.findCqlLibraryById(LIBRARY_ID, OWNER)).thenReturn(library);
    when(cqlLibraryRepository.findByLibrarySetIdAndDraftAndActive(LIBRARY_SET_ID, true, true))
        .thenReturn(Collections.emptyList());

    assertThrows(
        BadRequestObjectException.class,
        () -> libraryVersionRevertService.revertVersion(LIBRARY_ID, "1.0.001", null, OWNER));
  }

  @Test
  void revertVersionThrowsWhenDraftVersionIsNotLowerThanCurrent() {
    CqlLibrary library = versionedLibrary();
    when(cqlLibraryService.findCqlLibraryById(LIBRARY_ID, OWNER)).thenReturn(library);
    when(cqlLibraryRepository.findByLibrarySetIdAndDraftAndActive(LIBRARY_SET_ID, true, true))
        .thenReturn(Collections.emptyList());

    GeneralConflictException exception =
        assertThrows(
            GeneralConflictException.class,
            () ->
                libraryVersionRevertService.revertVersion(LIBRARY_ID, "1.0.001", "1.0.002", OWNER));
    assertEquals(LibraryVersionRevertService.VERSION_LOWER_ERROR, exception.getMessage());
  }

  @Test
  void revertVersionThrowsWhenDraftVersionEqualsCurrent() {
    CqlLibrary library = versionedLibrary();
    when(cqlLibraryService.findCqlLibraryById(LIBRARY_ID, OWNER)).thenReturn(library);
    when(cqlLibraryRepository.findByLibrarySetIdAndDraftAndActive(LIBRARY_SET_ID, true, true))
        .thenReturn(Collections.emptyList());

    assertThrows(
        GeneralConflictException.class,
        () -> libraryVersionRevertService.revertVersion(LIBRARY_ID, "1.0.001", "1.0.001", OWNER));
  }

  @Test
  void revertVersionThrowsWhenDraftVersionWasAlreadyUsedInTheLibrarySet() {
    CqlLibrary library = versionedLibrary();
    when(cqlLibraryService.findCqlLibraryById(LIBRARY_ID, OWNER)).thenReturn(library);
    when(cqlLibraryRepository.findByLibrarySetIdAndDraftAndActive(LIBRARY_SET_ID, true, true))
        .thenReturn(Collections.emptyList());
    when(cqlLibraryRepository.findByLibrarySetIdAndActive(LIBRARY_SET_ID, true))
        .thenReturn(List.of(library, otherVersion("lib-old", "1.0.000")));

    GeneralConflictException exception =
        assertThrows(
            GeneralConflictException.class,
            () ->
                libraryVersionRevertService.revertVersion(LIBRARY_ID, "1.0.001", "1.0.000", OWNER));
    assertEquals(LibraryVersionRevertService.VERSION_DUPLICATE_ERROR, exception.getMessage());
  }

  @Test
  void revertVersionAllowsTheSelectedLibrarysOwnVersionToBeVacated() {
    CqlLibrary library = versionedLibrary();
    when(cqlLibraryService.findCqlLibraryById(LIBRARY_ID, OWNER)).thenReturn(library);
    when(cqlLibraryRepository.findByLibrarySetIdAndDraftAndActive(LIBRARY_SET_ID, true, true))
        .thenReturn(Collections.emptyList());
    // the selected library itself is excluded from the previously-used check
    when(cqlLibraryRepository.findByLibrarySetIdAndActive(LIBRARY_SET_ID, true))
        .thenReturn(List.of(library));
    stubVersionLines();
    when(cqlLibraryRepository.save(any(CqlLibrary.class))).thenAnswer(i -> i.getArgument(0));

    CqlLibrary result =
        libraryVersionRevertService.revertVersion(LIBRARY_ID, "1.0.001", "1.0.000", OWNER);

    assertEquals("1.0.000", result.getVersion().toString());
  }

  @Test
  void revertVersionAllowsTheExistingDraftOfTheSameLibrary() {
    CqlLibrary library = versionedLibrary();
    when(cqlLibraryService.findCqlLibraryById(LIBRARY_ID, OWNER)).thenReturn(library);
    when(cqlLibraryRepository.findByLibrarySetIdAndDraftAndActive(LIBRARY_SET_ID, true, true))
        .thenReturn(List.of(library));
    when(cqlLibraryRepository.findByLibrarySetIdAndActive(LIBRARY_SET_ID, true))
        .thenReturn(List.of(library));
    stubVersionLines();
    when(cqlLibraryRepository.save(any(CqlLibrary.class))).thenAnswer(i -> i.getArgument(0));

    assertEquals(
        "1.0.000",
        libraryVersionRevertService
            .revertVersion(LIBRARY_ID, "1.0.001", "1.0.000", OWNER)
            .getVersion()
            .toString());
  }

  @Test
  void revertVersionComparesVersionPartsNumericallyAcrossMinorBoundaries() {
    CqlLibrary library = versionedLibrary();
    library.setVersion(Version.parse("3.2.003"));
    library.setCql("library TestLibrary version '3.2.003'");
    when(cqlLibraryService.findCqlLibraryById(LIBRARY_ID, OWNER)).thenReturn(library);
    when(cqlLibraryRepository.findByLibrarySetIdAndDraftAndActive(LIBRARY_SET_ID, true, true))
        .thenReturn(Collections.emptyList());
    when(cqlLibraryRepository.findByLibrarySetIdAndActive(LIBRARY_SET_ID, true))
        .thenReturn(List.of(library));
    stubVersionLines();
    when(cqlLibraryRepository.save(any(CqlLibrary.class))).thenAnswer(i -> i.getArgument(0));

    CqlLibrary result =
        libraryVersionRevertService.revertVersion(LIBRARY_ID, "3.2.003", "3.1.999", OWNER);

    assertEquals("3.1.999", result.getVersion().toString());
    assertTrue(result.getCql().contains("library TestLibrary version '3.1.999'"));
  }
}
