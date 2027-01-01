package gov.cms.madie.cqllibraryservice.services;

import ca.uhn.fhir.rest.server.exceptions.InvalidRequestException;
import gov.cms.madie.cqllibraryservice.dto.*;
import gov.cms.madie.cqllibraryservice.exceptions.*;
import gov.cms.madie.cqllibraryservice.locks.CqlLibraryLock;
import gov.cms.madie.cqllibraryservice.models.ExternalLibrary;
import gov.cms.madie.cqllibraryservice.repositories.CqlLibraryRepository;
import gov.cms.madie.cqllibraryservice.repositories.CqlLibraryReviewRepository;
import gov.cms.madie.cqllibraryservice.repositories.ExternalLibraryRepository;
import gov.cms.madie.cqllibraryservice.repositories.LibrarySetRepository;
import gov.cms.madie.cqllibraryservice.utils.LibraryUtils;
import gov.cms.madie.models.access.AclOperation;
import gov.cms.madie.models.access.AclSpecification;
import gov.cms.madie.models.common.*;
import gov.cms.madie.models.dto.CqlLibraryDto;
import gov.cms.madie.models.dto.LibraryUsage;
import gov.cms.madie.models.dto.UserDetailsDto;
import gov.cms.madie.models.library.CqlLibrary;
import gov.cms.madie.models.library.CqlLibraryLockInfo;
import gov.cms.madie.models.library.CqlLibraryReview;
import gov.cms.madie.models.library.LibrarySet;
import gov.cms.madie.models.measure.ElmJson;
import gov.cms.mat.cql.CqlTextParser;
import java.time.Instant;
import java.util.*;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import lombok.AllArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.StringUtils;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;

@Slf4j
@Service
@AllArgsConstructor
public class CqlLibraryService {

  private final ElmTranslatorClient elmTranslatorClient;
  private final LibrarySetRepository librarySetRepository;
  private CqlLibraryRepository cqlLibraryRepository;
  private final ActionLogService actionLogService;
  private LibrarySetService librarySetService;
  private MeasureServiceClient measureServiceClient;
  private final AppConfigService appConfigService;
  private final CqlLibraryLockService cqlLibraryLockService;
  private final UserServiceClient userServiceClient;
  private final CqlLibraryAccessControlService cqlLibraryAccessControlService;
  private final CqlLibraryReviewRepository cqlLibraryReviewRepository;
  private final ExternalLibraryRepository externalLibraryRepository;
  private final LibrarySharingService librarySharingService;

  // External (NPM) libraries are not available to QDM and QI-Core measures
  private static final Set<ModelType> MODELS_WITHOUT_EXTERNAL_LIBRARIES =
      EnumSet.of(ModelType.QDM_5_6, ModelType.QI_CORE, ModelType.QI_CORE_6_0_0);

  public CqlLibrary updateCqlLibrary(CqlLibrary cqlLibrary, String username) {
    if (cqlLibrary == null || StringUtils.isBlank(cqlLibrary.getId())) {
      throw new BadRequestObjectException("CQL Library or CQL Library ID cannot be null.");
    }
    if (StringUtils.isBlank(username)) {
      throw new BadRequestObjectException("Harp id cannot be null or empty.");
    }

    CqlLibrary persistedLibrary = findCqlLibraryById(cqlLibrary.getId(), username);
    cqlLibraryAccessControlService.checkAccessPermissions(persistedLibrary, username);

    enforceDraftState(persistedLibrary);
    enforceLocking(cqlLibrary.getId(), username);
    ensureUniqueName(cqlLibrary, persistedLibrary);
    refreshIncludedLibraries(cqlLibrary, persistedLibrary);
    preserveImmutableFields(cqlLibrary, persistedLibrary);

    cqlLibrary.setLastModifiedAt(Instant.now());
    cqlLibrary.setLastModifiedBy(username);

    CqlLibrary savedLibrary = cqlLibraryRepository.save(cqlLibrary);
    actionLogService.logAction(savedLibrary.getId(), ActionType.UPDATED, username, "actionLog");
    return savedLibrary;
  }

  private void enforceDraftState(CqlLibrary persistedLibrary) {
    if (!persistedLibrary.isDraft()) {
      throw new InvalidResourceStateException("CQL Library", persistedLibrary.getId());
    }
  }

  private void enforceLocking(String libraryId, String username) {
    LockInfo lockInfo = cqlLibraryLockService.lockCqlLibrary(libraryId, username);
    if (lockInfo != null && lockInfo.isLocked() && !lockInfo.getLockedBy().equals(username)) {
      throw new ResourceLockedException(
          "Unable to update CQL Library", libraryId, lockInfo.getLockedBy());
    }
  }

  private void ensureUniqueName(CqlLibrary updatedLibrary, CqlLibrary persistedLibrary) {
    if (isCqlLibraryNameChanged(updatedLibrary, persistedLibrary)) {
      checkDuplicateCqlLibraryName(updatedLibrary.getCqlLibraryName());
    }
  }

  private void refreshIncludedLibraries(CqlLibrary updatedLibrary, CqlLibrary persistedLibrary) {
    if (!StringUtils.equals(updatedLibrary.getCql(), persistedLibrary.getCql())) {
      updatedLibrary.setIncludedLibraries(
          LibraryUtils.getIncludedLibraries(updatedLibrary.getCql()));
    }
  }

  private void preserveImmutableFields(CqlLibrary updatedLibrary, CqlLibrary persistedLibrary) {
    updatedLibrary.setLibrarySet(persistedLibrary.getLibrarySet());
    updatedLibrary.setDraft(persistedLibrary.isDraft());
    updatedLibrary.setVersion(persistedLibrary.getVersion());
    updatedLibrary.setCreatedAt(persistedLibrary.getCreatedAt());
    updatedLibrary.setCreatedBy(persistedLibrary.getCreatedBy());
  }

  public Page<LibraryListDTO> getLibrariesByCriteria(
      LibrarySearchCriteria librarySearchCriteria,
      OwnershipType ownershipType,
      Pageable pageReq,
      String username) {

    Page<LibraryListDTO> librariesPage =
        cqlLibraryRepository.searchLibrariesByCriteria(
            username, pageReq, librarySearchCriteria, ownershipType);

    log.debug("Enriching {} libraries with user details", librariesPage.getContent().size());
    enrichWithUserDetails(librariesPage.getContent());

    return librariesPage;
  }

  /**
   * Builds an enriched list of {@link LibraryListDTO} for the given libraries keyed by review
   * status. Fetches the libraries, maps them to DTOs (with review status) and enriches owner
   * display names. The full list is returned (no pagination); ordering is left to the client.
   * Authorization is NOT enforced here; callers (e.g. {@code CqlLibraryReviewService}) must verify
   * access first.
   *
   * @param reviewByLibraryId map of library id to its review document
   * @return the enriched list of {@link LibraryListDTO} for the requested libraries
   */
  public List<LibraryListDTO> getReviewLibraries(Map<String, CqlLibraryReview> reviewByLibraryId) {
    if (reviewByLibraryId == null || reviewByLibraryId.isEmpty()) {
      return List.of();
    }

    List<LibraryListDTO> libraries =
        cqlLibraryRepository.findByIdIn(reviewByLibraryId.keySet()).stream()
            .map(
                library ->
                    LibraryReviewDtoHelper.toReviewLibraryListDTO(
                        library,
                        reviewByLibraryId.get(library.getId()),
                        librarySetService.findByLibrarySetId(library.getLibrarySetId())))
            .collect(Collectors.toList());

    enrichWithUserDetails(libraries);

    return libraries;
  }

  private void enrichWithUserDetails(List<LibraryListDTO> libraries) {
    LibraryUserDetailsHelper.enrichWithUserDetails(libraries, userServiceClient);
  }

  private String getFullName(UserDetailsDto userDetails) {
    return LibraryUserDetailsHelper.getFullName(userDetails);
  }

  public void checkDuplicateCqlLibraryName(String cqlLibraryName) {
    if (StringUtils.isNotEmpty(cqlLibraryName)
        && cqlLibraryRepository.existsByCqlLibraryName(cqlLibraryName)) {
      throw new DuplicateKeyException("cqlLibraryName", "Library name must be unique.");
    }
  }

  public boolean isCqlLibraryNameChanged(CqlLibrary cqlLibrary, CqlLibrary persistedCqlLibrary) {
    return !Objects.equals(persistedCqlLibrary.getCqlLibraryName(), cqlLibrary.getCqlLibraryName());
  }

  public CqlLibraryDto getVersionedCqlLibrary(
      String name,
      String version,
      Optional<String> model,
      Optional<String> namespaceCanonical,
      Optional<String> namespacePrefix,
      boolean fetchElm,
      String elmErrorSeverity,
      final String accessToken) {
    if (namespaceCanonical.filter(StringUtils::isNotBlank).isPresent()
        && namespacePrefix.filter(StringUtils::isNotBlank).isPresent()) {
      throw new BadRequestObjectException(
          "Only one of namespaceCanonical and namespacePrefix may be provided.");
    }
    ResolvedCqlLibrary resolvedLibrary =
        resolveVersionedCqlLibrary(name, version, model, namespaceCanonical, namespacePrefix);
    if (fetchElm) {
      addElm(
          resolvedLibrary.cqlLibrary(),
          resolvedLibrary.namespaceCanonical(),
          elmErrorSeverity,
          accessToken);
    }
    return resolvedLibrary.cqlLibrary();
  }

  private ResolvedCqlLibrary resolveVersionedCqlLibrary(
      String name,
      String version,
      Optional<String> model,
      Optional<String> namespaceCanonical,
      Optional<String> namespacePrefix) {
    if (namespaceCanonical.isPresent() && StringUtils.isNotBlank(namespaceCanonical.get())) {
      ExternalLibrary externalLibrary =
          getExternalLibraryByCanonical(namespaceCanonical.get(), name, version);
      return new ResolvedCqlLibrary(
          mapExternalLibrary(externalLibrary), externalLibrary.getPackageCanonical());
    }
    if (namespacePrefix.isPresent() && StringUtils.isNotBlank(namespacePrefix.get())) {
      ExternalLibrary externalLibrary =
          getExternalLibraryByPrefix(namespacePrefix.get(), name, version);
      return new ResolvedCqlLibrary(
          mapExternalLibrary(externalLibrary), externalLibrary.getPackageCanonical());
    }
    return new ResolvedCqlLibrary(resolveMadieLibrary(name, version, model), null);
  }

  private CqlLibraryDto resolveMadieLibrary(String name, String version, Optional<String> model) {
    List<CqlLibrary> libs =
        model.isPresent()
            ? cqlLibraryRepository.findAllByCqlLibraryNameAndDraftAndVersionAndModel(
                name, false, Version.parse(version), model.get())
            : cqlLibraryRepository.findAllByCqlLibraryNameAndDraftAndVersion(
                name, false, Version.parse(version));
    if (CollectionUtils.isEmpty(libs)) {
      log.error("Could not find Library resource with name: [{}] Version: [{}]", name, version);
      throw new ResourceNotFoundException("Library", "name", name);
    } else if (libs.size() > 1) {
      log.error("Multiple versioned libraries were found for [{}] Version: [{}]", name, version);
      throw new GeneralConflictException(
          "Multiple versioned libraries were found. "
              + "Please provide additional filters "
              + "to narrow down the results to a single library.");
    }

    CqlLibrary cqlLibrary = libs.get(0);
    LibrarySet librarySet = librarySetService.findByLibrarySetId(cqlLibrary.getLibrarySetId());
    cqlLibrary.setLibrarySet(librarySet);
    if (librarySet != null && StringUtils.isNotBlank(librarySet.getOwner())) {
      UserDetailsDto details = userServiceClient.getSingleUserDetails(librarySet.getOwner());
      cqlLibrary.setOwnerDisplayName(
          LibraryUserDetailsHelper.resolveOwnerDisplayName(details, librarySet.getOwner()));
    }
    return mapMadieLibrary(cqlLibrary);
  }

  private CqlLibraryDto mapExternalLibrary(ExternalLibrary externalLibrary) {
    return CqlLibraryDto.builder()
        .id(externalLibrary.getId())
        .cqlLibraryName(externalLibrary.getLibraryName())
        .model(ModelType.FHIR_4_0_1.getValue())
        .version(externalLibrary.getVersion())
        .librarySetId(externalLibrary.getLibrarySetId())
        .cql(externalLibrary.getCqlContent())
        .publisher(externalLibrary.getPublisher())
        .description(externalLibrary.getDescription())
        .namespacePrefix(externalLibrary.getNamespacePrefix())
        .fhirResource(externalLibrary.getFhirResource())
        .draft(externalLibrary.isDraft())
        .external(true)
        .build();
  }

  private ExternalLibrary getExternalLibraryByCanonical(
      String canonical, String name, String version) {
    return externalLibraryRepository
        .findByPackageCanonicalAndLibraryNameAndVersion(canonical, name, version)
        .orElseThrow(
            () -> {
              log.error(
                  "Could not find Library with canonical: [{}], name: [{}], version: [{}]",
                  canonical,
                  name,
                  version);
              return new ResourceNotFoundException(
                  "Library", "name", name + " in namespace canonical " + canonical);
            });
  }

  private ExternalLibrary getExternalLibraryByPrefix(String prefix, String name, String version) {
    return externalLibraryRepository
        .findByNamespacePrefixAndLibraryNameAndVersion(prefix, name, version)
        .orElseThrow(
            () -> {
              log.error(
                  "Could not find Library with namespace prefix: [{}], name: [{}], version: [{}]",
                  prefix,
                  name,
                  version);
              return new ResourceNotFoundException(
                  "Library", "name", name + " in namespace prefix" + prefix);
            });
  }

  private void addElm(
      CqlLibraryDto cqlLibrary,
      String namespaceCanonical,
      String elmErrorSeverity,
      String accessToken) {
    ElmJson elmJson;
    if (StringUtils.isNotBlank(namespaceCanonical)) {
      elmJson =
          elmTranslatorClient.getElmJson(
              cqlLibrary.getCql(),
              cqlLibrary.getModel(),
              accessToken,
              elmErrorSeverity,
              namespaceCanonical);
    } else {
      elmJson =
          elmTranslatorClient.getElmJson(
              cqlLibrary.getCql(), cqlLibrary.getModel(), accessToken, elmErrorSeverity);
    }
    if (elmTranslatorClient.hasErrors(elmJson)) {
      log.error(
          "CQL-ELM translator found errors in the CQL for library [{}]!",
          cqlLibrary.getCqlLibraryName());
      throw new CqlElmTranslationErrorException(cqlLibrary.getCqlLibraryName());
    }
    cqlLibrary.setElmJson(elmJson.getJson());
    cqlLibrary.setElmXml(elmJson.getXml());
  }

  private record ResolvedCqlLibrary(CqlLibraryDto cqlLibrary, String namespaceCanonical) {}

  private CqlLibraryDto mapMadieLibrary(CqlLibrary cqlLibrary) {
    return CqlLibraryDto.builder()
        .id(cqlLibrary.getId())
        .cqlLibraryName(cqlLibrary.getCqlLibraryName())
        .model(cqlLibrary.getModel())
        .version(cqlLibrary.getVersion().toString())
        .cql(cqlLibrary.getCql())
        .elmJson(cqlLibrary.getElmJson())
        .elmXml(cqlLibrary.getElmXml())
        .publisher(cqlLibrary.getPublisher())
        .description(cqlLibrary.getDescription())
        .experimental(cqlLibrary.isExperimental())
        .draft(cqlLibrary.isDraft())
        .ownerDisplayName(cqlLibrary.getOwnerDisplayName())
        .librarySetId(cqlLibrary.getLibrarySetId())
        .librarySet(cqlLibrary.getLibrarySet())
        .external(false)
        .build();
  }

  private CqlLibrary mapLibraryDtoWithoutVersion(CqlLibraryDto dto) {
    return CqlLibrary.builder()
        .id(dto.getId())
        .cqlLibraryName(dto.getCqlLibraryName())
        .model(dto.getModel())
        .cql(dto.getCql())
        .elmJson(dto.getElmJson())
        .elmXml(dto.getElmXml())
        .publisher(dto.getPublisher())
        .description(dto.getDescription())
        .experimental(dto.isExperimental())
        .draft(dto.isDraft())
        .ownerDisplayName(dto.getOwnerDisplayName())
        .librarySetId(dto.getLibrarySetId())
        .librarySet(dto.getLibrarySet())
        .build();
  }

  public CqlLibrary findCqlLibraryById(String id, String username) {
    CqlLibrary library =
        cqlLibraryRepository
            .findById(id)
            .orElseGet(
                () -> {
                  ExternalLibrary external = findExternalLibraryById(id);
                  CqlLibrary mappedLibrary =
                      mapLibraryDtoWithoutVersion(mapExternalLibrary(external));
                  mappedLibrary.setVersion(Version.parse(external.getVersion()));
                  return mappedLibrary;
                });
    return populateLibraryDetails(library, id, username);
  }

  public CqlLibraryDetailsDTO findCqlLibraryDetailsById(String id, String username) {
    return cqlLibraryRepository
        .findById(id)
        .map(
            library ->
                CqlLibraryDetailsDTO.fromMadieLibrary(
                    populateLibraryDetails(library, id, username)))
        .orElseGet(
            () -> {
              ExternalLibrary external = findExternalLibraryById(id);
              CqlLibrary library = mapLibraryDtoWithoutVersion(mapExternalLibrary(external));
              return new CqlLibraryDetailsDTO(
                  populateLibraryDetails(library, id, username),
                  external.getVersion(),
                  StringUtils.defaultIfBlank(external.getPackageCanonical(), null));
            });
  }

  private ExternalLibrary findExternalLibraryById(String id) {
    return externalLibraryRepository
        .findById(id)
        .orElseThrow(
            () -> {
              log.error("CqlLibrary with library ID [{}] was not found", id);
              return new ResourceNotFoundException("CQL Library", id);
            });
  }

  private CqlLibrary populateLibraryDetails(CqlLibrary library, String id, String username) {
    library.setLibrarySet(librarySetService.findByLibrarySetId(library.getLibrarySetId()));
    CqlLibraryLock lock = cqlLibraryLockService.findByCqlLibraryId(id);
    library.setCqlLibraryLock(
        lock != null && !username.equalsIgnoreCase(lock.getLockedBy())
            ? CqlLibraryLockInfo.builder()
                .cqlLibraryId(lock.getCqlLibraryId())
                .lockedBy(lock.getLockedBy())
                .build()
            : null);
    return library;
  }

  public List<AclSpecification> updateAccessControlList(
      String cqlLibraryId,
      AclOperation aclOperation,
      String performedBy,
      boolean isAdminRole,
      String accessToken) {
    return librarySharingService.updateAccessControlList(
        cqlLibraryId, aclOperation, performedBy, isAdminRole, accessToken);
  }

  public CqlLibrary deleteDraftLibrary(final String id, final String userId, String accessToken) {
    enforceLocking(id, userId);
    CqlLibrary cqlLibrary = findCqlLibraryById(id, userId);
    boolean hasAdminRole = cqlLibraryAccessControlService.hasAdminRole(userId, accessToken);
    if (!hasAdminRole && !userId.equalsIgnoreCase(cqlLibrary.getLibrarySet().getOwner())) {
      throw new PermissionDeniedException("CQL Library", cqlLibrary.getId(), userId);
    }

    enforceDraftState(cqlLibrary);
    cqlLibraryRepository.delete(cqlLibrary);
    cqlLibraryLockService.unlockCqlLibrary(cqlLibrary.getId(), userId);
    return cqlLibrary;
  }

  public List<LibraryUsage> findLibraryUsage(String libraryName) {
    if (StringUtils.isBlank(libraryName)) {
      throw new BadRequestObjectException("Please provide library name.");
    }
    // check if library exists before finding usage and delete
    if (!cqlLibraryRepository.existsByCqlLibraryName(libraryName)) {
      throw new ResourceNotFoundException("Library", "name", libraryName);
    }
    return cqlLibraryRepository.findLibraryUsageByLibraryName(libraryName);
  }

  /**
   * Library is being used if any of its version is either included in other library or measure
   *
   * @param name - library name
   * @param accessToken accessToken
   * @return true/false
   */
  public boolean isLibraryBeinUsed(String name, String accessToken) {
    // check usage in libraries
    List<LibraryUsage> usageInLibraries = findLibraryUsage(name);
    if (CollectionUtils.isEmpty(usageInLibraries)) {
      // check usage in measures
      List<LibraryUsage> usageInMeasures =
          measureServiceClient.getLibraryUsageInMeasures(name, accessToken);
      return CollectionUtils.isNotEmpty(usageInMeasures);
    }
    return true;
  }

  /**
   * This method deletes cql library and its versions permanently, if none of the versions is being
   * used either in measure or another library
   *
   * @param name - library name
   * @param accessToken - auth token
   */
  public void deleteLibraryAlongWithVersions(String name, String accessToken, String harpId) {
    if (isLibraryBeinUsed(name, accessToken)) {
      throw new GeneralConflictException(
          "Library is being used actively, hence can not be deleted.");
    }
    List<CqlLibrary> libraries = cqlLibraryRepository.findAllByCqlLibraryName(name);
    for (CqlLibrary cqlLibrary : libraries) {
      LibrarySet librarySet = librarySetService.findByLibrarySetId(cqlLibrary.getLibrarySetId());

      if (!librarySet.getOwner().equals(harpId)) {
        throw new HarpIdMismatchException(harpId, librarySet.getOwner(), cqlLibrary.getId());
      }
    }
    cqlLibraryRepository.deleteAll(libraries);
  }

  /**
   * Deletes a single CQL library version permanently by its document ID
   *
   * @param id - MongoDB document ID of the library to delete
   * @param harpId - HARP ID of the library owner, validated against the actual owner to prevent
   *     unintended deletions
   * @param username - username of the admin performing the deletion, used for audit logging
   * @return the deleted CqlLibrary
   */
  public CqlLibrary deleteCqlLibraryById(String id, String harpId, String username) {
    CqlLibrary library =
        cqlLibraryRepository
            .findById(id)
            .orElseThrow(() -> new ResourceNotFoundException("CqlLibrary", "id", id));

    LibrarySet librarySet = librarySetService.findByLibrarySetId(library.getLibrarySetId());

    if (librarySet == null) {
      throw new ResourceNotFoundException("LibrarySet", "librarySetId", library.getLibrarySetId());
    }

    if (!librarySet.getOwner().equalsIgnoreCase(harpId)) {
      throw new HarpIdMismatchException(harpId, librarySet.getOwner(), library.getId());
    }

    cqlLibraryRepository.delete(library);
    actionLogService.logAction(id, ActionType.DELETED, username, "actionLog");

    return library;
  }

  public List<LibraryListDTO> findLibrariesByNameAndModel(
      String libraryName, String model, List<String> usingModels) {
    if (StringUtils.isBlank(libraryName) || StringUtils.isBlank(model)) {
      throw new BadRequestObjectException("Please provide library name and model.");
    }
    List<LibraryListDTO> libraries =
        new ArrayList<>(
            cqlLibraryRepository.findLibrariesByNameAndModelOrderByNameAscAndVersionDsc(
                libraryName, model));
    enrichWithUserDetails(libraries);
    if (!MODELS_WITHOUT_EXTERNAL_LIBRARIES.contains(ModelType.valueOfName(model))) {
      libraries.addAll(findExternalLibrariesByName(libraryName, usingModels));
    }
    return libraries;
  }

  private List<LibraryListDTO> findExternalLibrariesByName(
      String libraryName, List<String> usingModels) {
    Set<String> parentModels =
        CollectionUtils.isEmpty(usingModels)
            ? Set.of()
            : usingModels.stream()
                .map(StringUtils::trim)
                .filter(StringUtils::isNotBlank)
                .collect(Collectors.toSet());
    return externalLibraryRepository
        .searchByQualifiedLibraryName(Pattern.quote(libraryName))
        .stream()
        // all models used by the external library must be declared by the parent
        .filter(library -> parentModels.containsAll(getUsingModels(library.getCqlContent())))
        .map(this::mapExternalLibraryListDto)
        .sorted(
            Comparator.comparing(LibraryListDTO::getCqlLibraryName)
                .thenComparing(
                    LibraryListDTO::getExternalVersion,
                    Comparator.nullsLast(Comparator.reverseOrder())))
        .toList();
  }

  // models declared by the using statements of the given CQL, as name:version
  private Set<String> getUsingModels(String cql) {
    if (StringUtils.isBlank(cql)) {
      return Set.of();
    }
    return new CqlTextParser(cql)
        .getAllUsings().stream()
            .filter(using -> StringUtils.isNotBlank(using.getLibraryType()))
            .map(
                using ->
                    StringUtils.strip(using.getLibraryType().trim(), "\"")
                        + ":"
                        + using.getVersion())
            .collect(Collectors.toSet());
  }

  private LibraryListDTO mapExternalLibraryListDto(ExternalLibrary externalLibrary) {
    return LibraryListDTO.builder()
        .id(externalLibrary.getId())
        .librarySetId(externalLibrary.getLibrarySetId())
        .cqlLibraryName(externalLibrary.getLibraryName())
        .namespacePrefix(externalLibrary.getNamespacePrefix())
        .externalVersion(externalLibrary.getVersion())
        .externalLibrary(true)
        .draft(externalLibrary.isDraft())
        .model(ModelType.FHIR_4_0_1.getValue())
        .ownerDisplayName(
            StringUtils.defaultIfBlank(
                externalLibrary.getPublisher(), externalLibrary.getCreatedBy()))
        .createdAt(externalLibrary.getDateImported())
        .build();
  }

  /**
   * Get the versioned libraries that belongs to given set id. If the set id does not belong to a
   * MADiE library, the versions of the external (NPM) library with the set id are returned.
   *
   * @param librarySetId - set id of a Library
   * @return LibrarySetDTO - DTO containing all the versioned libraries for a set id and library set
   *     itself
   */
  public LibrarySetDTO getLibrarySetBySetId(String librarySetId) {
    if (StringUtils.isBlank(librarySetId)) {
      throw new BadRequestObjectException("Please provide library set ID.");
    }
    List<CqlLibraryDto> libraries =
        cqlLibraryRepository.findByLibrarySetIdAndDraftAndActive(librarySetId, false, true).stream()
            .map(this::mapMadieLibrary)
            .toList();
    if (libraries.isEmpty()) {
      libraries =
          externalLibraryRepository.findAllByLibrarySetId(librarySetId).stream()
              .map(this::mapExternalLibrary)
              .toList();
    }
    if (libraries.isEmpty()) {
      return null;
    }
    LibrarySet librarySet = librarySetRepository.findByLibrarySetId(librarySetId).orElse(null);
    return LibrarySetDTO.builder().libraries(libraries).librarySet(librarySet).build();
  }

  public List<LibraryListDTO> getLibrariesByLibrarySetId(
      String librarySetId,
      boolean sortByLatestVersion,
      LibrarySearchCriteria librarySearchCriteria) {
    if (StringUtils.isBlank(librarySetId)) {
      throw new BadRequestObjectException("Please provide library set ID.");
    }

    List<LibraryListDTO> librariesByLibrarySetId =
        cqlLibraryRepository.findLibrariesByLibrarySetId(
            librarySetId, sortByLatestVersion, librarySearchCriteria);

    log.debug("Enriching {} libraries with user details", librariesByLibrarySetId.size());

    if (CollectionUtils.isNotEmpty(librariesByLibrarySetId)
        && librariesByLibrarySetId.get(0).getLibrarySet() != null) {
      UserDetailsDto singleUserDetails =
          userServiceClient.getSingleUserDetails(
              librariesByLibrarySetId.get(0).getLibrarySet().getOwner());
      if (singleUserDetails != null) {
        librariesByLibrarySetId.forEach(
            library -> library.setOwnerDisplayName(getFullName(singleUserDetails)));
      }
    }

    enrichWithReviewStatus(librarySetId, librariesByLibrarySetId);
    return librariesByLibrarySetId;
  }

  private void enrichWithReviewStatus(String librarySetId, List<LibraryListDTO> libraries) {
    if (CollectionUtils.isEmpty(libraries)) {
      return;
    }

    Map<String, ReviewStatus> statusByLibraryId =
        cqlLibraryReviewRepository.findAllByLibrarySetId(librarySetId).stream()
            .filter(review -> review.getLibraryId() != null && review.getStatus() != null)
            .collect(
                Collectors.toMap(
                    CqlLibraryReview::getLibraryId,
                    CqlLibraryReview::getStatus,
                    (existing, duplicate) -> existing));

    LibraryReviewDtoHelper.applyReviewStatus(libraries, statusByLibraryId);
  }

  public boolean hasAssociatedLibraries(LibraryListDTO library) {
    return cqlLibraryRepository.countAllByLibrarySetIdAndActiveAndIdIsNot(
            library.getLibrarySetId(), true, library.getId())
        > 0;
  }

  public Map<String, List<SharedUser>> getSharedLibraries(
      List<String> libraryIds, String username) {
    return librarySharingService.getSharedLibraries(libraryIds, username);
  }

  public Map<String, List<AclSpecification>> shareLibraries(
      Map<String, List<String>> libraryUserIdMap, String performedBy, String accessToken) {
    return librarySharingService.shareLibraries(libraryUserIdMap, performedBy, accessToken);
  }

  public Map<String, List<AclSpecification>> unshareLibraries(
      Map<String, List<String>> libraryUserIdMap, String username, String accessToken) {
    return librarySharingService.unshareLibraries(libraryUserIdMap, username, accessToken);
  }

  public List<String> transferLibraries(
      List<String> libraryIds,
      String harpId,
      boolean retainShareAccess,
      String conductedBy,
      String accessToken) {
    cqlLibraryAccessControlService.validateHarpId(harpId, accessToken);

    List<String> failedLibraries = new ArrayList<>();
    boolean isAdmin = cqlLibraryAccessControlService.hasAdminRole(conductedBy, accessToken);
    for (String libraryId : libraryIds) {
      try {
        CqlLibrary cqlLibrary = findCqlLibraryById(libraryId, harpId);
        if (!isAdmin) {
          cqlLibraryAccessControlService.checkOwnership(cqlLibrary, conductedBy);
        }
        librarySetService.updateOwnership(
            cqlLibrary.getLibrarySetId(), harpId, retainShareAccess, conductedBy, isAdmin);
      } catch (RuntimeException e) {
        log.warn(
            "User [{}] failed to change ownership of library [{}] to user [{}]",
            conductedBy,
            libraryId,
            harpId,
            e);
        failedLibraries.add(libraryId);
      }
    }
    return failedLibraries;
  }

  public List<Action> getCqlLibraryHistory(String cqlLibraryId, String userName) {
    if (StringUtils.isBlank(cqlLibraryId)) {
      throw new InvalidRequestException("Cql Library ID cannot be null or empty.");
    }
    Optional<CqlLibrary> persistedCqlLibrary = cqlLibraryRepository.findById(cqlLibraryId);
    if (persistedCqlLibrary.isEmpty()) {
      throw new ResourceNotFoundException("Cql Library does not exist: " + cqlLibraryId);
    }
    List<Action> cqlLibraryHistory =
        actionLogService.findCqlLibraryHistory(
            cqlLibraryId, persistedCqlLibrary.get().getLibrarySetId());
    librarySetService.populatePerformedByDisplayNames(cqlLibraryHistory);
    log.info(
        "User [{}] successfully retrieved the history of the cql library with ID [{}]",
        userName,
        cqlLibraryId);
    return cqlLibraryHistory;
  }
}
