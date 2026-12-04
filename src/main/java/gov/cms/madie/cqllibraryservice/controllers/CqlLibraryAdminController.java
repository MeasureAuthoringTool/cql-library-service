package gov.cms.madie.cqllibraryservice.controllers;

import gov.cms.madie.cqllibraryservice.dto.IgPackageInstallRequest;
import gov.cms.madie.cqllibraryservice.dto.LibraryListDTO;
import gov.cms.madie.cqllibraryservice.dto.LibrarySearchCriteria;
import gov.cms.madie.cqllibraryservice.dto.UserLibrariesDTO;
import gov.cms.madie.cqllibraryservice.exceptions.HarpIdMismatchException;
import gov.cms.madie.cqllibraryservice.exceptions.ResourceNotFoundException;
import gov.cms.madie.cqllibraryservice.services.AdminService;
import gov.cms.madie.cqllibraryservice.services.CqlLibraryLockService;
import gov.cms.madie.cqllibraryservice.services.CqlLibraryService;
import gov.cms.madie.cqllibraryservice.services.IgPackageService;
import gov.cms.madie.cqllibraryservice.services.LibraryVersionRevertService;
import gov.cms.madie.cqllibraryservice.services.UserLibraryExportService;
import gov.cms.madie.cqllibraryservice.utils.PaginationUtils;
import gov.cms.madie.models.access.AclOperation;
import gov.cms.madie.models.access.AclSpecification;
import gov.cms.madie.models.common.OwnershipType;
import gov.cms.madie.models.library.CqlLibrary;
import java.security.Principal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.util.CollectionUtils;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.util.HtmlUtils;

@Slf4j
@RestController
@RequestMapping("/cql-libraries/admin")
@RequiredArgsConstructor
public class CqlLibraryAdminController {

  private final CqlLibraryLockService cqlLibraryLockService;
  private final CqlLibraryService cqlLibraryService;
  private final AdminService adminService;
  private final LibraryVersionRevertService libraryVersionRevertService;
  private final IgPackageService igPackageService;
  private final UserLibraryExportService userLibraryExportService;

  @PutMapping("/userProfile/{harpId}/searches")
  @PreAuthorize("hasRole('MADIE-ADMIN')")
  public ResponseEntity<Page<LibraryListDTO>> searchLibrariesForUser(
      @PathVariable("harpId") String harpId,
      @RequestParam(required = false, defaultValue = "ALL", name = "ownershipType")
          OwnershipType ownershipType,
      @RequestBody(required = false) LibrarySearchCriteria librarySearchCriteria,
      @RequestParam(required = false, defaultValue = "10", name = "limit") int limit,
      @RequestParam(required = false, defaultValue = "0", name = "page") int page,
      @RequestParam(required = false, name = "sortInfo") String sortInfo) {
    Pageable pageReq = PaginationUtils.createPageable(page, limit, sortInfo);
    Page<LibraryListDTO> libraries =
        cqlLibraryService.getLibrariesByCriteria(
            librarySearchCriteria, ownershipType, pageReq, harpId.toLowerCase());
    return ResponseEntity.ok(libraries);
  }

  /**
   * Bulk variant of {@link #searchLibrariesForUser} for the Full User Export: returns the owned and
   * shared libraries (latest per family) for many users in a single request.
   *
   * @param harpIds the users to include; when null/empty, every user with libraries is returned
   * @return map of lower-cased HARP id -> owned/shared library lists
   */
  @PutMapping("/bulk-fetch-for-users")
  @PreAuthorize("hasRole('MADIE-ADMIN')")
  public ResponseEntity<Map<String, UserLibrariesDTO>> bulkExportLibrariesForUsers(
      @RequestBody(required = false) List<String> harpIds, Principal principal) {
    log.info(
        "Admin [{}] requested bulk library export for {} user(s)",
        principal != null ? principal.getName() : "unknown",
        CollectionUtils.isEmpty(harpIds) ? "all" : harpIds.size());
    return ResponseEntity.ok(userLibraryExportService.getLibrariesForUsers(harpIds));
  }

  @DeleteMapping("/locks")
  @PreAuthorize("hasRole('MADIE-ADMIN')")
  public ResponseEntity<List<String>> unlockAllByUser(
      @RequestHeader(name = "harpId") String harpId, Principal principal) {
    log.info("Unlock all libraries for the user: " + harpId);
    List<String> messages = cqlLibraryLockService.unlockByUser(harpId.toLowerCase());
    return ResponseEntity.ok(messages);
  }

  @PutMapping("/{id}/acls")
  @PreAuthorize("hasRole('MADIE-ADMIN')")
  public ResponseEntity<List<AclSpecification>> updateAccessControl(
      @PathVariable String id,
      @RequestBody @Validated AclOperation aclOperation,
      @RequestHeader("Authorization") String accessToken) {
    List<AclSpecification> aclSpecifications =
        cqlLibraryService.updateAccessControlList(id, aclOperation, "admin", true, accessToken);
    return ResponseEntity.ok().body(aclSpecifications);
  }

  @GetMapping("/sharedWith")
  @PreAuthorize("hasRole('MADIE-ADMIN')")
  public ResponseEntity<List<Map<String, Object>>> getLibrarySharedWith(
      @RequestHeader(name = "harpId") String harpId,
      @RequestParam(name = "libraryids") String libraryids,
      Principal principal) {
    final String username = principal.getName().toLowerCase();
    List<Map<String, Object>> results = new ArrayList<>();
    String[] ids = StringUtils.split(libraryids, ",");
    for (String id : ids) {
      CqlLibrary library = cqlLibraryService.findCqlLibraryById(id, username);
      if (library != null) {
        if (!library.getLibrarySet().getOwner().equalsIgnoreCase(harpId)) {
          throw new HarpIdMismatchException(
              harpId, library.getLibrarySet().getOwner(), library.getId());
        }
        Map<String, Object> result = new LinkedHashMap<>();

        result.put("libraryName", library.getCqlLibraryName());
        result.put("libraryId", library.getId());
        result.put("libraryOwner", library.getLibrarySet().getOwner());
        result.put("sharedWith", library.getLibrarySet().getAcls());
        results.add(result);
      } else {
        throw new ResourceNotFoundException(id);
      }
    }
    return ResponseEntity.ok(results);
  }

  @PutMapping("/{id}/correct-version")
  @PreAuthorize("hasRole('MADIE-ADMIN')")
  public ResponseEntity<CqlLibrary> correctLibraryVersion(
      @RequestHeader(name = "harpId") String harpId,
      Principal principal,
      @PathVariable String id,
      @RequestParam String inCorrectVersion,
      @RequestParam String draftVersion) {
    final String username = principal.getName().toLowerCase();
    log.info(
        "Admin user [{}] is attempting to revert library [{}] from version [{}] to [{}]",
        username,
        id,
        HtmlUtils.htmlEscape(inCorrectVersion),
        HtmlUtils.htmlEscape(draftVersion));
    return ResponseEntity.ok(
        libraryVersionRevertService.correctLibraryVersion(
            id, inCorrectVersion, draftVersion, username, harpId, true));
  }

  @DeleteMapping("/{id}")
  @PreAuthorize("hasRole('MADIE-ADMIN')")
  public ResponseEntity<CqlLibrary> deleteCqlLibraryById(
      Principal principal, @PathVariable String id, @RequestHeader(name = "harpId") String harpId) {
    CqlLibrary deleted =
        cqlLibraryService.deleteCqlLibraryById(
            id, harpId.toLowerCase(), principal.getName().toLowerCase());

    return ResponseEntity.ok(deleted);
  }

  @DeleteMapping("/{libraryName}/delete-all-versions")
  @PreAuthorize("hasRole('MADIE-ADMIN')")
  public ResponseEntity<String> deleteLibraryAlongWithVersions(
      @PathVariable String libraryName,
      @RequestHeader("Authorization") String accessToken,
      @RequestHeader(name = "harpId") String harpId) {
    cqlLibraryService.deleteLibraryAlongWithVersions(
        libraryName, accessToken, harpId.toLowerCase());
    return ResponseEntity.ok()
        .body("The library and all its associated versions have been removed successfully.");
  }

  @PutMapping("/shared-access-report")
  @PreAuthorize("hasRole('MADIE-ADMIN')")
  public ResponseEntity<byte[]> exportSharedWith(
      Principal principal,
      @RequestBody List<String> libraryids,
      @RequestHeader("Authorization") String accessToken) {
    final String username = principal.getName().toLowerCase();
    log.info("User [{}] is attempting to export Library Access Report", username);

    return ResponseEntity.ok()
        .header(
            HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"LibrarySharingExport.xlsx\"")
        .header(
            HttpHeaders.CONTENT_TYPE,
            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet")
        .body(adminService.exportSharedWithLibraries(libraryids, username, accessToken));
  }

  /**
   * Asynchronous operation that initiates the installation of an IG (Implementation Guide) package
   * for a given package ID (e.g. {@code hl7.fhir.us.qicore}) and version (e.g. {@code 6.0.0}). It
   * downloads the IG(including its transitive dependencies) and then imports the CQL Libraries from
   * it(including its transitive dependencies).
   *
   * @param principal the currently authenticated user
   * @param request the IG package installation request containing the {@code packageId} and {@code
   *     packageVersion} to install
   * @return a {@link ResponseEntity} with HTTP status {@code 202 Accepted} and a confirmation
   *     message indicating that the installation has been started
   */
  @PostMapping("/ig-packages")
  @PreAuthorize("hasRole('MADIE-ADMIN')")
  public ResponseEntity<String> installIgPackage(
      Principal principal, @RequestBody @Validated IgPackageInstallRequest request) {
    final String username = principal.getName().toLowerCase();
    String sanitizedPackageId = HtmlUtils.htmlEscape(request.getPackageId());
    String sanitizedPackageVersion = HtmlUtils.htmlEscape(request.getPackageVersion());
    log.info(
        "Admin user [{}] is initiating IG package installation for package [{}] version [{}]",
        username,
        sanitizedPackageId,
        sanitizedPackageVersion);
    igPackageService.installIgPackage(sanitizedPackageId, sanitizedPackageVersion, username);
    return ResponseEntity.accepted()
        .body(
            "IG package installation has been started for package "
                + sanitizedPackageId
                + "#"
                + sanitizedPackageVersion);
  }
}
