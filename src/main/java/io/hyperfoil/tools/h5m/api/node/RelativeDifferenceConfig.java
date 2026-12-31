package io.hyperfoil.tools.h5m.api.node;

import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Positive;
import org.eclipse.microprofile.openapi.annotations.media.Schema;
import io.hyperfoil.tools.jjq.mapper.JqMapped;

@Schema(description = "Configuration for the Relative Difference detection algorithm")
@JqMapped
public record RelativeDifferenceConfig(
        Filter filter,
        Filter domainFilter,
        @DecimalMin("0") double threshold,
        @Positive int window,
        @Positive int minPrevious,
        String fingerprintFilter) implements NodeConfiguration {
    public enum Filter { MEAN, MIN, MAX }
}
