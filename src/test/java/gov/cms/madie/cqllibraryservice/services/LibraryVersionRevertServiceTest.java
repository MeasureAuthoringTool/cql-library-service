package gov.cms.madie.cqllibraryservice.services;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

import gov.cms.madie.cqllibraryservice.exceptions.BadRequestObjectException;
import gov.cms.madie.cqllibraryservice.exceptions.GeneralConflictException;
import gov.cms.madie.cqllibraryservice.exceptions.HarpIdMismatchException;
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
        libraryVersionRevertService.correctLibraryVersion(
            LIBRARY_ID, "1.0.001", "1.0.000", OWNER, null, false);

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
        () ->
            libraryVersionRevertService.correctLibraryVersion(
                LIBRARY_ID, "2.0.000", "1.0.000", OWNER, null, false));
    verifyNoInteractions(actionLogService);
  }

  @Test
  void revertVersionThrowsWhenLibraryHasNoVersion() {
    CqlLibrary library = versionedLibrary();
    library.setVersion(null);
    when(cqlLibraryService.findCqlLibraryById(LIBRARY_ID, OWNER)).thenReturn(library);

    assertThrows(
        ResourceNotFoundException.class,
        () ->
            libraryVersionRevertService.correctLibraryVersion(
                LIBRARY_ID, "1.0.001", "1.0.000", OWNER, null, false));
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
            libraryVersionRevertService.correctLibraryVersion(
                LIBRARY_ID, "1.0.001", "1.0.000", "other.user", null, false));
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
        () ->
            libraryVersionRevertService.correctLibraryVersion(
                LIBRARY_ID, "1.0.001", "1.0.000", OWNER, null, false));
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
            () ->
                libraryVersionRevertService.correctLibraryVersion(
                    LIBRARY_ID, "1.0.001", "1.0.0", OWNER, null, false));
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
        () ->
            libraryVersionRevertService.correctLibraryVersion(
                LIBRARY_ID, "1.0.001", null, OWNER, null, false));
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
                libraryVersionRevertService.correctLibraryVersion(
                    LIBRARY_ID, "1.0.001", "1.0.002", OWNER, null, false));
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
        () ->
            libraryVersionRevertService.correctLibraryVersion(
                LIBRARY_ID, "1.0.001", "1.0.001", OWNER, null, false));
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
                libraryVersionRevertService.correctLibraryVersion(
                    LIBRARY_ID, "1.0.001", "1.0.000", OWNER, null, false));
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
        libraryVersionRevertService.correctLibraryVersion(
            LIBRARY_ID, "1.0.001", "1.0.000", OWNER, null, false);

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
            .correctLibraryVersion(LIBRARY_ID, "1.0.001", "1.0.000", OWNER, null, false)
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
        libraryVersionRevertService.correctLibraryVersion(
            LIBRARY_ID, "3.2.003", "3.1.999", OWNER, null, false);

    assertEquals("3.1.999", result.getVersion().toString());
    assertTrue(result.getCql().contains("library TestLibrary version '3.1.999'"));
  }

  /*
   * Admin flow. It shares every step below authorization with the owner / shared-user flow,
   * so these cover what differs: the HARP id check, the original error wording, the
   * " by MADiE Admin" audit suffix, and the absence of the new format rule. They replace the
   * revert tests that used to live in AdminServiceTest.
   */

  @Test
  void revertVersionAsAdminRevertsLibraryToDraftAtLowerVersion() {
    CqlLibrary library = versionedLibrary();
    when(cqlLibraryService.findCqlLibraryById(LIBRARY_ID, "admin.user")).thenReturn(library);
    when(cqlLibraryRepository.findByLibrarySetIdAndDraftAndActive(LIBRARY_SET_ID, true, true))
        .thenReturn(Collections.emptyList());
    when(cqlLibraryRepository.findByLibrarySetIdAndActive(LIBRARY_SET_ID, true))
        .thenReturn(List.of(library));
    stubVersionLines();
    when(cqlLibraryRepository.save(any(CqlLibrary.class))).thenAnswer(i -> i.getArgument(0));

    CqlLibrary result =
        libraryVersionRevertService.correctLibraryVersion(
            LIBRARY_ID, "1.0.001", "1.0.000", "admin.user", OWNER, true);

    assertEquals("1.0.000", result.getVersion().toString());
    assertTrue(result.isDraft());
    assertTrue(result.getCql().contains("library TestLibrary version '1.0.000'"));
    assertEquals("admin.user", result.getLastModifiedBy());

    // the admin screen authorizes on the submitted HARP id, not on the acting user
    verify(cqlLibraryAccessControlService, never())
        .checkAccessPermissions(any(CqlLibrary.class), anyString());

    ArgumentCaptor<String> messageCaptor = ArgumentCaptor.forClass(String.class);
    verify(actionLogService)
        .logAction(
            eq(LIBRARY_ID),
            eq(ActionType.VERSION_REVERT),
            eq("admin.user"),
            eq("actionLog"),
            messageCaptor.capture());
    assertEquals(
        "Reverted from version 1.0.001 to 1.0.000 by MADiE Admin", messageCaptor.getValue());
  }

  @Test
  void revertVersionAsAdminThrowsWhenCurrentVersionDoesNotMatch() {
    when(cqlLibraryService.findCqlLibraryById(LIBRARY_ID, "admin.user"))
        .thenReturn(versionedLibrary());

    assertThrows(
        ResourceNotFoundException.class,
        () ->
            libraryVersionRevertService.correctLibraryVersion(
                LIBRARY_ID, "2.0.000", "1.0.000", "admin.user", OWNER, true));
    verifyNoInteractions(actionLogService);
  }

  @Test
  void revertVersionAsAdminThrowsWhenLibraryHasNoVersion() {
    CqlLibrary library = versionedLibrary();
    library.setVersion(null);
    when(cqlLibraryService.findCqlLibraryById(LIBRARY_ID, "admin.user")).thenReturn(library);

    assertThrows(
        ResourceNotFoundException.class,
        () ->
            libraryVersionRevertService.correctLibraryVersion(
                LIBRARY_ID, "1.0.001", "1.0.000", "admin.user", OWNER, true));
  }

  @Test
  void revertVersionAsAdminThrowsWhenHarpIdDoesNotMatchOwner() {
    when(cqlLibraryService.findCqlLibraryById(LIBRARY_ID, "admin.user"))
        .thenReturn(versionedLibrary());

    assertThrows(
        HarpIdMismatchException.class,
        () ->
            libraryVersionRevertService.correctLibraryVersion(
                LIBRARY_ID, "1.0.001", "1.0.000", "admin.user", "someone.else", true));
    verify(cqlLibraryRepository, never()).save(any(CqlLibrary.class));
  }

  @Test
  void revertVersionAsAdminThrowsWhenLibrarySetIsMissing() {
    CqlLibrary library = versionedLibrary();
    library.setLibrarySet(null);
    when(cqlLibraryService.findCqlLibraryById(LIBRARY_ID, "admin.user")).thenReturn(library);

    assertThrows(
        HarpIdMismatchException.class,
        () ->
            libraryVersionRevertService.correctLibraryVersion(
                LIBRARY_ID, "1.0.001", "1.0.000", "admin.user", OWNER, true));
  }

  @Test
  void revertVersionAsAdminThrowsWhenAnotherDraftExistsInTheSet() {
    when(cqlLibraryService.findCqlLibraryById(LIBRARY_ID, "admin.user"))
        .thenReturn(versionedLibrary());
    when(cqlLibraryRepository.findByLibrarySetIdAndDraftAndActive(LIBRARY_SET_ID, true, true))
        .thenReturn(List.of(CqlLibrary.builder().id("other-draft").draft(true).build()));

    assertThrows(
        ResourceNotDraftableException.class,
        () ->
            libraryVersionRevertService.correctLibraryVersion(
                LIBRARY_ID, "1.0.001", "1.0.000", "admin.user", OWNER, true));
  }

  @Test
  void revertVersionAsAdminAllowsRevertWhenTheLibraryItselfIsTheOnlyDraftInTheSet() {
    CqlLibrary library = versionedLibrary();
    when(cqlLibraryService.findCqlLibraryById(LIBRARY_ID, "admin.user")).thenReturn(library);
    when(cqlLibraryRepository.findByLibrarySetIdAndDraftAndActive(LIBRARY_SET_ID, true, true))
        .thenReturn(List.of(CqlLibrary.builder().id(LIBRARY_ID).draft(true).build()));
    when(cqlLibraryRepository.findByLibrarySetIdAndActive(LIBRARY_SET_ID, true))
        .thenReturn(List.of(library));
    stubVersionLines();
    when(cqlLibraryRepository.save(any(CqlLibrary.class))).thenAnswer(i -> i.getArgument(0));

    CqlLibrary result =
        libraryVersionRevertService.correctLibraryVersion(
            LIBRARY_ID, "1.0.001", "0.9.999", "admin.user", OWNER, true);

    assertEquals("0.9.999", result.getVersion().toString());
  }

  @Test
  void revertVersionAsAdminThrowsWithTheOriginalMessageWhenNewVersionIsNotLower() {
    when(cqlLibraryService.findCqlLibraryById(LIBRARY_ID, "admin.user"))
        .thenReturn(versionedLibrary());
    when(cqlLibraryRepository.findByLibrarySetIdAndDraftAndActive(LIBRARY_SET_ID, true, true))
        .thenReturn(Collections.emptyList());

    GeneralConflictException exception =
        assertThrows(
            GeneralConflictException.class,
            () ->
                libraryVersionRevertService.correctLibraryVersion(
                    LIBRARY_ID, "1.0.001", "1.0.002", "admin.user", OWNER, true));
    assertEquals(LibraryVersionRevertService.ADMIN_VERSION_LOWER_ERROR, exception.getMessage());
  }

  @Test
  void revertVersionAsAdminThrowsWhenNewVersionEqualsCurrentVersion() {
    when(cqlLibraryService.findCqlLibraryById(LIBRARY_ID, "admin.user"))
        .thenReturn(versionedLibrary());
    when(cqlLibraryRepository.findByLibrarySetIdAndDraftAndActive(LIBRARY_SET_ID, true, true))
        .thenReturn(Collections.emptyList());

    assertThrows(
        GeneralConflictException.class,
        () ->
            libraryVersionRevertService.correctLibraryVersion(
                LIBRARY_ID, "1.0.001", "1.0.001", "admin.user", OWNER, true));
  }

  @Test
  void revertVersionAsAdminThrowsWithTheOriginalMessageWhenNewVersionWasAlreadyUsed() {
    CqlLibrary library = versionedLibrary();
    when(cqlLibraryService.findCqlLibraryById(LIBRARY_ID, "admin.user")).thenReturn(library);
    when(cqlLibraryRepository.findByLibrarySetIdAndDraftAndActive(LIBRARY_SET_ID, true, true))
        .thenReturn(Collections.emptyList());
    when(cqlLibraryRepository.findByLibrarySetIdAndActive(LIBRARY_SET_ID, true))
        .thenReturn(List.of(library, otherVersion("lib-old", "1.0.000")));

    GeneralConflictException exception =
        assertThrows(
            GeneralConflictException.class,
            () ->
                libraryVersionRevertService.correctLibraryVersion(
                    LIBRARY_ID, "1.0.001", "1.0.000", "admin.user", OWNER, true));
    assertEquals(LibraryVersionRevertService.ADMIN_VERSION_DUPLICATE_ERROR, exception.getMessage());
  }

  @Test
  void rejectsAMalformedDraftVersionInBothFlows() {
    CqlLibrary library = versionedLibrary();
    when(cqlLibraryService.findCqlLibraryById(eq(LIBRARY_ID), anyString())).thenReturn(library);
    when(cqlLibraryRepository.findByLibrarySetIdAndDraftAndActive(LIBRARY_SET_ID, true, true))
        .thenReturn(Collections.emptyList());

    // the #.#.### rule applies to the admin screen as well, with the same message
    for (boolean isAdmin : new boolean[] {false, true}) {
      BadRequestObjectException exception =
          assertThrows(
              BadRequestObjectException.class,
              () ->
                  libraryVersionRevertService.correctLibraryVersion(
                      LIBRARY_ID, "1.0.001", "1.0.0", "admin.user", OWNER, isAdmin));
      assertEquals(LibraryVersionRevertService.VERSION_FORMAT_ERROR, exception.getMessage());
    }

    verify(cqlLibraryRepository, never()).save(any(CqlLibrary.class));
    verifyNoInteractions(actionLogService);
  }

  @Test
  void rejectsABlankOrMissingDraftVersionRatherThanRevertingToZero() {
    CqlLibrary library = versionedLibrary();
    when(cqlLibraryService.findCqlLibraryById(eq(LIBRARY_ID), anyString())).thenReturn(library);
    when(cqlLibraryRepository.findByLibrarySetIdAndDraftAndActive(LIBRARY_SET_ID, true, true))
        .thenReturn(Collections.emptyList());

    // Version.parse would read these as 0.0.000, which must never look like a valid lower version
    for (String draftVersion : new String[] {"   ", null}) {
      for (boolean isAdmin : new boolean[] {false, true}) {
        assertThrows(
            BadRequestObjectException.class,
            () ->
                libraryVersionRevertService.correctLibraryVersion(
                    LIBRARY_ID, "1.0.001", draftVersion, "admin.user", OWNER, isAdmin));
      }
    }

    verify(cqlLibraryRepository, never()).save(any(CqlLibrary.class));
  }
}
