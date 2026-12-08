package com.odysseusinc.athena.api.v1.controller;

import com.odysseusinc.athena.api.v1.controller.dto.arachne.ArachnePortalResponse;
import com.odysseusinc.athena.exceptions.ValidationException;
import com.odysseusinc.athena.repositories.athena.RegistrationDictionaryRepository;
import com.odysseusinc.athena.repositories.athena.RegistrationDictionaryRepository.Location;
import com.odysseusinc.athena.repositories.athena.RegistrationDictionaryRepository.ProfessionalType;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.util.List;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import static com.odysseusinc.athena.api.v1.controller.dto.arachne.ArachnePortalResponse.ErrorCode.NO_ERROR;

@Tag(name = "UserController")
@RestController
@RequestMapping("/api/v1/users")
public class RegistrationDictionaryController {

    private final RegistrationDictionaryRepository dictionaries;

    public RegistrationDictionaryController(RegistrationDictionaryRepository dictionaries) {
        this.dictionaries = dictionaries;
    }

    private static int validatedLimit(int limit) {
        if (limit < 0 || limit > 250) {
            throw new ValidationException("Limit must be between 0 and 250.");
        }
        return limit;
    }

    private static String validatedQuery(String query) {
        // The UI requests an empty first page and searches literal wildcard characters.
        if (query.length() > 255 || query.codePoints().anyMatch(Character::isISOControl)) {
            throw new ValidationException("Invalid location search.");
        }
        return query;
    }

    private static String validatedId(String id, boolean province) {
        if (id != null && !id.matches("[0-9]{1,19}")
                && !id.matches(province ? "[a-zA-Z]{2}-[a-zA-Z0-9]{1,3}" : "[a-zA-Z]{2}")) {
            throw new ValidationException("Invalid location identifier.");
        }
        return id;
    }

    @GetMapping("/professional-types")
    public ArachnePortalResponse<List<ProfessionalType>> professionalTypes() {
        return new ArachnePortalResponse<>(NO_ERROR, dictionaries.professionalTypes());
    }

    @GetMapping("/countries")
    public ArachnePortalResponse<List<Location>> countries(
            @RequestParam("query") String query, @RequestParam("limit") int limit,
            @RequestParam(value = "includeId", required = false) String includeId) {
        return new ArachnePortalResponse<>(NO_ERROR, dictionaries.countries(
                validatedQuery(query), validatedLimit(limit), validatedId(includeId, false)));
    }

    @GetMapping("/provinces")
    public ArachnePortalResponse<List<Location>> provinces(
            @RequestParam("countryId") String countryId, @RequestParam("query") String query,
            @RequestParam("limit") int limit,
            @RequestParam(value = "includeId", required = false) String includeId) {
        return new ArachnePortalResponse<>(NO_ERROR, dictionaries.provinces(
                validatedId(countryId, false), validatedQuery(query), validatedLimit(limit), validatedId(includeId, true)));
    }
}
