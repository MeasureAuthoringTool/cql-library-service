package gov.cms.madie.cqllibraryservice.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonUnwrapped;
import gov.cms.madie.models.library.CqlLibrary;

public record CqlLibraryDetailsDTO(
    @JsonUnwrapped @JsonIgnoreProperties("version") CqlLibrary library,
    String version,
    @JsonInclude(JsonInclude.Include.NON_NULL) String namespaceCanonical) {

  public static CqlLibraryDetailsDTO fromMadieLibrary(CqlLibrary library) {
    return new CqlLibraryDetailsDTO(
        library, library.getVersion() == null ? null : library.getVersion().toString(), null);
  }
}
