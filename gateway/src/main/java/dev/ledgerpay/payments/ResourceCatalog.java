package dev.ledgerpay.payments;

import dev.ledgerpay.common.ApiException;
import dev.ledgerpay.common.LedgerPayProperties;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;

@Service
public class ResourceCatalog {

    private static final Pattern CURRENCY = Pattern.compile("^[A-Z]{3}$");

    private final Map<String, Resource> resources = new LinkedHashMap<>();

    public ResourceCatalog(LedgerPayProperties properties) {
        for (LedgerPayProperties.Resource configured : properties.getResources()) {
            if (configured.getId() == null || configured.getId().isBlank()) {
                throw new IllegalStateException("Every configured resource needs an id");
            }
            if (configured.getAmountMinor() <= 0) {
                throw new IllegalStateException("Resource " + configured.getId() + " needs a positive price");
            }
            if (configured.getCurrency() == null || !CURRENCY.matcher(configured.getCurrency()).matches()) {
                throw new IllegalStateException("Resource " + configured.getId() + " needs a 3-letter currency");
            }
            Resource resource = new Resource(
                    configured.getId(),
                    configured.getAmountMinor(),
                    configured.getCurrency(),
                    configured.isReusable(),
                    configured.getContent() == null ? "" : configured.getContent());
            if (resources.putIfAbsent(resource.id(), resource) != null) {
                throw new IllegalStateException("Duplicate resource id " + resource.id());
            }
        }
    }

    public Resource get(String id) {
        Resource resource = resources.get(id);
        if (resource == null) {
            throw new ApiException("resource_not_found", HttpStatus.NOT_FOUND, "Unknown resource: " + id);
        }
        return resource;
    }
}
