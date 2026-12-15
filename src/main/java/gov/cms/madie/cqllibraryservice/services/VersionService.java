package gov.cms.madie.cqllibraryservice.services;

import gov.cms.madie.cqllibraryservice.dto.LibraryListDTO;
import gov.cms.madie.cqllibraryservice.dto.LockInfo;
import gov.cms.madie.cqllibraryservice.exceptions.*;
import gov.cms.madie.models.common.ActionType;
import gov.cms.madie.models.common.ModelType;
import gov.cms.madie.models.library.CqlLibrary;
import gov.cms.madie.models.measure.ElmJson;
import gov.cms.madie.models.common.Version;
import gov.cms.madie.cqllibraryservice.repositories.CqlLibraryRepository;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

@Slf4j
@RequiredArgsConstructor
@Service
public class VersionService {

  private final CqlLibraryService cqlLibraryService;
  private final ActionLogService actionLogService;
  private final CqlLibraryRepository cqlLibraryRepository;
  private final ElmTranslatorClient elmTranslatorClient;
  private final AppConfigService appConfigService;
  private final CqlLibraryLockService cqlLibraryLockService;
  private final CqlLibraryAccessControlService cqlLibraryAccessControlService;
  private static final String USCORE_PATTERN = "using USCore version '6.1.0-derived'";
  private static final String FHIR_PATTERN = "using FHIR version '4.0.1'";
  private static final String VERSION_LITERAL = "'[^']*'";

  public CqlLibrary createVersion(String id, boolean isMajor, String username, String accessToken) {
    CqlLibrary cqlLibrary = cqlLibraryService.findCqlLibraryById(id, username);
    validateCqlLibrary(cqlLibrary, username);

    LockInfo lockInfo = cqlLibraryLockService.lockCqlLibrary(id, username);
    log.info("user: [{}] is trying to lock Library: [{}]", username, id);
    if (lockInfo != null && lockInfo.isLocked() && !lockInfo.getLockedBy().equals(username)) {
      log.info(
          "user: [{}] can't version Library: [{}], because library is locked by: [{}]",
          username,
          id,
          lockInfo.getLockedBy());
      throw new ResourceLockedException(
          "Unable to version library. Locked while being edited by " + lockInfo.getLockedBy());
    }

    cqlLibrary.setDraft(false);
    cqlLibrary.setLastModifiedAt(Instant.now());
    cqlLibrary.setLastModifiedBy(username);

    String existingCqlLibraryLine =
        generateLibraryContentLine(cqlLibrary.getCqlLibraryName(), cqlLibrary.getVersion());
    Version next = getNextVersion(cqlLibrary, isMajor);
    cqlLibrary.setVersion(next);
    String synchedCqlLibraryLine = generateLibraryContentLine(cqlLibrary.getCqlLibraryName(), next);
    cqlLibrary.setCql(cqlLibrary.getCql().replace(existingCqlLibraryLine, synchedCqlLibraryLine));

    try {
      final ElmJson elmJson =
          elmTranslatorClient.getElmJson(
              cqlLibrary.getCql(), cqlLibrary.getModel(), accessToken, "Error");
      if (elmTranslatorClient.hasErrors(elmJson)) {
        throw new CqlElmTranslationErrorException(cqlLibrary.getCqlLibraryName());
      }
      cqlLibrary.setElmJson(elmJson.getJson());
      cqlLibrary.setElmXml(elmJson.getXml());
    } catch (CqlElmTranslationServiceException | CqlElmTranslationErrorException e) {
      throw e;
    } catch (Exception e) {
      log.error(
          "User [{}] cannot create a version for CQL Library with id [{}]"
              + "as there was an issue calling the Hapi Fhir service",
          username,
          cqlLibrary.getId(),
          e);
      throw new PersistHapiFhirCqlLibraryException("CQL Library", cqlLibrary.getId(), username);
    }

    var savedCqlLibrary = cqlLibraryRepository.save(cqlLibrary);

    actionLogService.logAction(
        cqlLibrary.getId(),
        isMajor ? ActionType.VERSIONED_MAJOR : ActionType.VERSIONED_MINOR,
        username,
        "actionLog",
        String.format("Versioned to %s", cqlLibrary.getVersion()));

    log.info(
        "User [{}] successfully versioned cql library with ID [{}]",
        username,
        savedCqlLibrary.getId());

    cqlLibraryLockService.unlockCqlLibrary(id, username);
    log.info("user: [{}] had unlocked Library: [{}]", username, id);

    return savedCqlLibrary;
  }

  public String generateLibraryContentLine(String cqlLibraryName, Version version) {
    return "library " + cqlLibraryName + " version " + "\'" + version + "\'";
  }

  private void validateCqlLibrary(CqlLibrary cqlLibrary, String username) {
    cqlLibraryAccessControlService.checkAccessPermissions(cqlLibrary, username);

    if (!cqlLibrary.isDraft()) {
      log.error(
          "User [{}] attempted to version CQL Library with id [{}] which is not in a draft state",
          username,
          cqlLibrary.getId());
      throw new BadRequestObjectException("CQL Library", cqlLibrary.getId(), username);
    }

    if (cqlLibrary.isCqlErrors()) {
      log.error(
          "User [{}] cannot create a version for CQL Library with id [{}] "
              + "as the Cql has errors in it",
          username,
          cqlLibrary.getId());

      throw new ResourceCannotBeVersionedException(
          "CQL Library", cqlLibrary.getId(), username, "the Cql has errors in it");
    }

    if (cqlLibrary.getCql().length() == 0) {
      log.error(
          "User [{}] cannot create a version for CQL Library with id [{}] "
              + "as there is no associated Cql with this library",
          username,
          cqlLibrary.getId());
      throw new ResourceCannotBeVersionedException(
          "CQL Library",
          cqlLibrary.getId(),
          username,
          "there is no associated Cql with this library");
    }
  }

  public CqlLibrary createDraft(String id, String cqlLibraryName, String model, String username) {
    CqlLibrary cqlLibrary = cqlLibraryService.findCqlLibraryById(id, username);

    if (!Objects.equals(cqlLibraryName, cqlLibrary.getCqlLibraryName())) {
      cqlLibraryService.checkDuplicateCqlLibraryName(cqlLibraryName);
    }

    cqlLibraryAccessControlService.checkAccessPermissions(cqlLibrary, username);

    if (cqlLibrary.isDraft()) {
      throw new ResourceNotDraftableException(
          "CQL Library", "Only versioned library can be drafted.");
    }
    if (!isDraftable(cqlLibrary)) {
      throw new ResourceNotDraftableException(
          "CQL Library", "A draft already exists for the CQL Library Group.");
    }
    if (isQiCore411AndHasOtherQiCoreLibrary(cqlLibrary)) {
      throw new ResourceNotDraftableException(
          "CQL Library", "You cannot draft a 4.1.1 library when a newer version is available.");
    }
    if (!isValidDraftableVersion(cqlLibrary, model)) {
      throw new ResourceNotDraftableException(
          "CQL Library",
          "You cannot draft a " + cqlLibrary.getModel() + " library to a " + model + " library.");
    }

    CqlLibrary clonedCqlLibrary = cqlLibrary.toBuilder().build(); // creates a shallow copy
    // Clear ID so that the unique GUID from MongoDB will be applied
    clonedCqlLibrary.setId(null);
    clonedCqlLibrary.setCqlLibraryName(cqlLibraryName);
    clonedCqlLibrary.setDraft(true);
    var now = Instant.now();
    clonedCqlLibrary.setCreatedAt(now);
    clonedCqlLibrary.setCreatedBy(username);
    clonedCqlLibrary.setLastModifiedAt(now);
    clonedCqlLibrary.setLastModifiedBy(username);
    if (!cqlLibraryName.equals(cqlLibrary.getCqlLibraryName())) {
      clonedCqlLibrary.setCql(
          cqlLibrary
              .getCql()
              .replaceFirst(
                  ".*?[\n\r]",
                  "library " + cqlLibraryName + " version '" + cqlLibrary.getVersion() + "'\n"));
    }

    clonedCqlLibrary.setModel(model);
    clonedCqlLibrary.setCql(updateUsingStatement(model, cqlLibrary.getCql()));

    var savedCqlLibrary = cqlLibraryRepository.save(clonedCqlLibrary);

    log.info(
        "User [{}] successfully created a draft cql library with ID [{}]",
        username,
        savedCqlLibrary.getId());
    actionLogService.logAction(
        savedCqlLibrary.getId(),
        ActionType.DRAFTED,
        username,
        "actionLog",
        String.format("Draft created from version %s", cqlLibrary.getVersion()));
    return savedCqlLibrary;
  }

  public Version getNextVersion(CqlLibrary cqlLibrary, boolean isMajor) {
    // get the max major/minor version and increment it
    try {
      if (isMajor) {
        Version version =
            cqlLibraryRepository
                .findMaxVersionByLibrarySetId(cqlLibrary.getLibrarySetId())
                .orElse(new Version());
        return version.toBuilder().major(version.getMajor() + 1).minor(0).build();
      } else {
        Version version =
            cqlLibraryRepository
                .findMaxMinorVersionByLibrarySetIdAndVersionMajor(
                    cqlLibrary.getLibrarySetId(), cqlLibrary.getVersion().getMajor())
                .orElse(new Version());
        return version.toBuilder().minor(version.getMinor() + 1).build();
      }
    } catch (RuntimeException ex) {
      log.error("VersionController::updateVersion Exception while updating version number", ex);
      throw new InternalServerErrorException("Unable to update version number", ex);
    }
  }

  /**
   * Returns false if there is already a draft for any version of this CQL Library group.
   *
   * @param cqlLibrary CQL Library to check
   * @return false if there is already a draft for any version of this CQL Library group, true
   *     otherwise.
   */
  public boolean isDraftable(CqlLibrary cqlLibrary) {
    if (cqlLibrary == null) {
      return true;
    }
    return !cqlLibraryRepository.existsByLibrarySetIdAndDraft(cqlLibrary.getLibrarySetId(), true);
  }

  boolean isQiCore411AndHasOtherQiCoreLibrary(CqlLibrary cqlLibrary) {
    boolean isQiCore411AndHasOtherQiCoreLibrary = false;
    if (ModelType.QI_CORE.getValue().equalsIgnoreCase(cqlLibrary.getModel())) {

      List<LibraryListDTO> cqlLibraries =
          cqlLibraryService.getLibrariesByLibrarySetId(cqlLibrary.getLibrarySetId(), true, null);
      Optional<LibraryListDTO> libsWithSameSet =
          cqlLibraries.stream()
              .filter(
                  (library) ->
                      !library.getId().equals(cqlLibrary.getId())
                          && library.getModel().equals(ModelType.QI_CORE_6_0_0.getValue()))
              .findFirst();
      isQiCore411AndHasOtherQiCoreLibrary = libsWithSameSet.isPresent() ? true : false;
    }
    return isQiCore411AndHasOtherQiCoreLibrary;
  }

  /**
   * Determines whether a library can be drafted to the requested model. QDM libraries can only be
   * drafted to QDM, and FHIR-based libraries cannot be drafted to QDM. QI-Core 4.1.1 libraries can
   * only be drafted to QI-Core 6.0.0 or US Quality Core 0.5.0. US Quality Core cannot be drafted to
   * QI-Core, and QI-Core 6.0.0 cannot be drafted to QI-Core 4.1.1.
   *
   * @param cqlLibrary the source library
   * @param model the target model
   * @return whether the draft transition is allowed
   */
  boolean isValidDraftableVersion(CqlLibrary cqlLibrary, String model) {
    ModelType source = ModelType.valueOfName(cqlLibrary.getModel());
    ModelType target = ModelType.valueOfName(model);
    if ((source == ModelType.QDM_5_6) != (target == ModelType.QDM_5_6)) {
      return false;
    }
    if (source == ModelType.QI_CORE) {
      return target == ModelType.QI_CORE_6_0_0 || target == ModelType.US_QUALITY_CORE_0_5_0;
    }
    if (source == ModelType.US_QUALITY_CORE_0_5_0) {
      return target != ModelType.QI_CORE && target != ModelType.QI_CORE_6_0_0;
    }
    if (source == ModelType.QI_CORE || source == ModelType.QI_CORE_6_0_0) {
      return target != ModelType.QI_CORE;
    }
    return true;
  }

  private String updateUsingStatement(String model, String cql) {
    Pattern qicorePattern = Pattern.compile("using QICore .*version " + VERSION_LITERAL);
    Matcher matcher = qicorePattern.matcher(cql);

    Pattern usCorePattern = Pattern.compile("using USCore .*version " + VERSION_LITERAL);
    Matcher usCoreMatcher = usCorePattern.matcher(cql);
    Pattern fhirPattern = Pattern.compile("using FHIR .*version " + VERSION_LITERAL);
    Matcher fhirMatcher = fhirPattern.matcher(cql);

    String standards = "QICore";
    if (model.equalsIgnoreCase(ModelType.US_QUALITY_CORE_0_5_0.getValue())) {
      standards = "USQualityCore";
    }
    if (matcher.find()) {
      cql =
          matcher.replaceAll(
              "using "
                  + standards
                  + " version '"
                  + model.substring(model.lastIndexOf("v") + 1)
                  + "'");
    }

    if (model.equalsIgnoreCase(ModelType.US_QUALITY_CORE_0_5_0.getValue())) {

      usCoreMatcher.reset(cql);
      if (usCoreMatcher.find()) {
        cql = usCoreMatcher.replaceAll(USCORE_PATTERN);
      } else {
        cql =
            cql.replaceFirst(
                "(using USQualityCore .*version " + VERSION_LITERAL + ")", "$1\n" + USCORE_PATTERN);
      }

      fhirMatcher.reset(cql);
      if (!fhirMatcher.find()) {
        cql = cql.replaceFirst(Pattern.quote(USCORE_PATTERN), USCORE_PATTERN + "\n" + FHIR_PATTERN);
      }
    }
    return cql;
  }
}
