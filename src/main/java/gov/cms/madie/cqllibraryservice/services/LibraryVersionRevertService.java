package gov.cms.madie.cqllibraryservice.services;

import gov.cms.madie.cqllibraryservice.exceptions.BadRequestObjectException;
import gov.cms.madie.cqllibraryservice.exceptions.GeneralConflictException;
import gov.cms.madie.cqllibraryservice.exceptions.ResourceNotDraftableException;
import gov.cms.madie.cqllibraryservice.exceptions.ResourceNotFoundException;
import gov.cms.madie.cqllibraryservice.repositories.CqlLibraryRepository;
import gov.cms.madie.models.common.ActionType;
import gov.cms.madie.models.common.Version;
import gov.cms.madie.models.library.CqlLibrary;
import java.time.Instant;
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

  private static final Pattern VERSION_FORMAT = Pattern.compile("^\\d+\\.\\d+\\.\\d{3}$");

  private final CqlLibraryRepository cqlLibraryRepository;
  private final CqlLibraryService cqlLibraryService;
  private final CqlLibraryAccessControlService cqlLibraryAccessControlService;
  private final VersionService versionService;
  private final ActionLogService actionLogService;

  public CqlLibrary revertVersion(
      String id, String inCorrectVersion, String draftVersion, String username) {
    CqlLibrary library = cqlLibraryService.findCqlLibraryById(id, username);
    if (library.getVersion() == null || !library.getVersion().toString().equals(inCorrectVersion)) {
      throw new ResourceNotFoundException(
          String.format(
              "Could not find CQL Library with id of %s and / or a version of %s",
              id, inCorrectVersion));
    }

    cqlLibraryAccessControlService.checkAccessPermissions(library, username);

    List<CqlLibrary> draftsInSet =
        cqlLibraryRepository.findByLibrarySetIdAndDraftAndActive(
            library.getLibrarySetId(), true, true);
    if (CollectionUtils.isNotEmpty(draftsInSet)
        && !draftsInSet.get(0).getId().equals(library.getId())) {
      throw new ResourceNotDraftableException(
          "CQL Library", "Only one draft is permitted per library.");
    }

    if (draftVersion == null || !VERSION_FORMAT.matcher(draftVersion).matches()) {
      throw new BadRequestObjectException(VERSION_FORMAT_ERROR);
    }

    if (!isLessThan(inCorrectVersion, draftVersion)) {
      throw new GeneralConflictException(VERSION_LOWER_ERROR);
    }

    if (isVersionAlreadyAssociated(library.getLibrarySetId(), draftVersion, library.getId())) {
      throw new GeneralConflictException(VERSION_DUPLICATE_ERROR);
    }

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
        library.getId(),
        ActionType.VERSION_REVERT,
        username,
        "actionLog",
        String.format("Reverted from version %s to %s", inCorrectVersion, draftVersion));

    log.info(
        "User [{}] reverted CQL Library [{}] from version [{}] to draft version [{}]",
        username,
        id,
        inCorrectVersion,
        draftVersion);

    return revertedLibrary;
  }

  private boolean isVersionAlreadyAssociated(
      String librarySetId, String draftVersion, String selectedLibraryId) {
    return cqlLibraryRepository.findByLibrarySetIdAndActive(librarySetId, true).stream()
        .anyMatch(
            library ->
                !library.getId().equals(selectedLibraryId)
                    && library.getVersion() != null
                    && library.getVersion().toString().equals(draftVersion));
  }

  private boolean isLessThan(String currentVersion, String draftVersion) {
    String[] currentParts = currentVersion.split("\\.");
    String[] draftParts = draftVersion.split("\\.");
    int length = Math.max(currentParts.length, draftParts.length);

    for (int i = 0; i < length; i++) {
      // parse the parts as integers for comparison; a missing part is treated as zero
      int currentPart = i < currentParts.length ? Integer.parseInt(currentParts[i]) : 0;
      int draftPart = i < draftParts.length ? Integer.parseInt(draftParts[i]) : 0;

      if (draftPart < currentPart) {
        return true;
      } else if (draftPart > currentPart) {
        return false;
      }
    }
    // all parts equal, so the draft version is not lower
    return false;
  }
}
