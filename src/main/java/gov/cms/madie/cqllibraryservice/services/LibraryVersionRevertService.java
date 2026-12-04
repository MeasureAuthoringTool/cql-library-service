package gov.cms.madie.cqllibraryservice.services;

import gov.cms.madie.cqllibraryservice.exceptions.BadRequestObjectException;
import gov.cms.madie.cqllibraryservice.exceptions.GeneralConflictException;
import gov.cms.madie.cqllibraryservice.exceptions.HarpIdMismatchException;
import gov.cms.madie.cqllibraryservice.exceptions.ResourceNotDraftableException;
import gov.cms.madie.cqllibraryservice.exceptions.ResourceNotFoundException;
import gov.cms.madie.cqllibraryservice.repositories.CqlLibraryRepository;
import gov.cms.madie.models.common.ActionType;
import gov.cms.madie.models.common.Version;
import gov.cms.madie.models.library.CqlLibrary;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Pattern;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.collections4.CollectionUtils;
import org.springframework.stereotype.Service;

@Slf4j
@Service
@RequiredArgsConstructor
public class LibraryVersionRevertService {

  public static final String VERSION_FORMAT_ERROR =
      "New Draft Version # must be in the format #.#.###";
  public static final String VERSION_LOWER_ERROR =
      "New Draft Version # must be lower than existing version number";
  public static final String VERSION_DUPLICATE_ERROR =
      "New Draft Version # must not be a version that has been used previously for this library";

  public static final String ADMIN_VERSION_LOWER_ERROR =
      "New version # must be lower than the intended final version number";
  public static final String ADMIN_VERSION_DUPLICATE_ERROR =
      "New version # must not be one that has been used previously for this library";

  private static final Pattern VERSION_FORMAT = Pattern.compile("^\\d+\\.\\d+\\.\\d{3}$");

  private static final Comparator<Version> VERSION_ORDER =
      Comparator.comparingInt(Version::getMajor)
          .thenComparingInt(Version::getMinor)
          .thenComparingInt(Version::getRevisionNumber);

  private final CqlLibraryRepository cqlLibraryRepository;
  private final CqlLibraryService cqlLibraryService;
  private final CqlLibraryAccessControlService cqlLibraryAccessControlService;
  private final VersionService versionService;
  private final ActionLogService actionLogService;

  public CqlLibrary revertToDraftVersion(
      String id,
      String inCorrectVersion,
      String draftVersion,
      String username,
      String ownerHarpId,
      boolean isAdmin) {
    CqlLibrary library = findLibraryAtVersion(id, inCorrectVersion, username);

    if (isAdmin) {
      verifyHarpIdMatchesLibrarySetOwner(library, ownerHarpId);
    } else {
      // owner or shared-with user only
      cqlLibraryAccessControlService.checkAccessPermissions(library, username);
    }

    verifyNoOtherDraftInSet(library);

    // also the guarantee that draftVersion is non-null and canonical for the checks below
    if (draftVersion == null || !VERSION_FORMAT.matcher(draftVersion).matches()) {
      throw new BadRequestObjectException(VERSION_FORMAT_ERROR);
    }
    verifyDraftVersionIsLower(
        inCorrectVersion, draftVersion, isAdmin ? ADMIN_VERSION_LOWER_ERROR : VERSION_LOWER_ERROR);
    verifyDraftVersionIsUnused(
        library, draftVersion, isAdmin ? ADMIN_VERSION_DUPLICATE_ERROR : VERSION_DUPLICATE_ERROR);

    CqlLibrary revertedLibrary =
        applyRevert(
            library,
            draftVersion,
            username,
            String.format(
                "Reverted from version %s to %s%s",
                inCorrectVersion, draftVersion, isAdmin ? " by MADiE Admin" : ""));

    log.info(
        "{} [{}] reverted CQL Library [{}] from version [{}] to draft version [{}]",
        isAdmin ? "Admin user" : "User",
        username,
        id,
        inCorrectVersion,
        draftVersion);

    return revertedLibrary;
  }

  private void verifyHarpIdMatchesLibrarySetOwner(CqlLibrary library, String harpId) {
    if (library.getLibrarySet() == null
        || !library.getLibrarySet().getOwner().equalsIgnoreCase(harpId)) {
      throw new HarpIdMismatchException(
          harpId,
          library.getLibrarySet() == null ? null : library.getLibrarySet().getOwner(),
          library.getId());
    }
  }

  private CqlLibrary findLibraryAtVersion(String id, String inCorrectVersion, String username) {
    CqlLibrary library = cqlLibraryService.findCqlLibraryById(id, username);
    if (library.getVersion() == null || !library.getVersion().toString().equals(inCorrectVersion)) {
      throw new ResourceNotFoundException(
          String.format(
              "Could not find CQL Library with id of %s and / or a version of %s",
              id, inCorrectVersion));
    }
    return library;
  }

  /** Only one draft is permitted per library set. */
  private void verifyNoOtherDraftInSet(CqlLibrary library) {
    List<CqlLibrary> draftsInSet =
        cqlLibraryRepository.findByLibrarySetIdAndDraftAndActive(
            library.getLibrarySetId(), true, true);
    if (CollectionUtils.isNotEmpty(draftsInSet)
        && !draftsInSet.get(0).getId().equals(library.getId())) {
      throw new ResourceNotDraftableException(
          "CQL Library", "Only one draft is permitted per library.");
    }
  }

  private void verifyDraftVersionIsLower(
      String inCorrectVersion, String draftVersion, String error) {
    if (VERSION_ORDER.compare(Version.parse(draftVersion), Version.parse(inCorrectVersion)) >= 0) {
      throw new GeneralConflictException(error);
    }
  }


  private void verifyDraftVersionIsUnused(CqlLibrary library, String draftVersion, String error) {
    Version requestedVersion = Version.parse(draftVersion);
    boolean alreadyUsed =
        cqlLibraryRepository.findByLibrarySetIdAndActive(library.getLibrarySetId(), true).stream()
            .anyMatch(
                candidate ->
                    !candidate.getId().equals(library.getId())
                        && candidate.getVersion() != null
                        && VERSION_ORDER.compare(requestedVersion, candidate.getVersion()) == 0);
    if (alreadyUsed) {
      throw new GeneralConflictException(error);
    }
  }

  private CqlLibrary applyRevert(
      CqlLibrary library, String draftVersion, String username, String auditMessage) {
    Version newDraftVersion = Version.parse(draftVersion);
    library.setCql(
        library
            .getCql()
            .replace(
                versionService.generateLibraryContentLine(
                    library.getCqlLibraryName(), library.getVersion()),
                versionService.generateLibraryContentLine(
                    library.getCqlLibraryName(), newDraftVersion)));
    library.setVersion(newDraftVersion);
    library.setDraft(true);
    library.setLastModifiedAt(Instant.now());
    library.setLastModifiedBy(username);

    CqlLibrary revertedLibrary = cqlLibraryRepository.save(library);

    actionLogService.logAction(
        library.getId(), ActionType.VERSION_REVERT, username, "actionLog", auditMessage);

    return revertedLibrary;
  }
}
