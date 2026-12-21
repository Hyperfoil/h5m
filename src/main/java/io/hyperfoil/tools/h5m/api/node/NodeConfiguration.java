package io.hyperfoil.tools.h5m.api.node;

import org.eclipse.microprofile.openapi.annotations.media.Schema;

import io.hyperfoil.tools.jjq.mapper.JqKey;
import io.hyperfoil.tools.jjq.mapper.JqKeys;

@Schema(oneOf = {FixedThresholdConfig.class, RelativeDifferenceConfig.class, StdDevAnomalyConfig.class, EDivisiveConfig.class})
@JqKeys(value = {
        @JqKey(value = "windowLen", type = EDivisiveConfig.class),
        @JqKey(value = "windowSize", type = StdDevAnomalyConfig.class),
        @JqKey(value = "threshold", type = RelativeDifferenceConfig.class)
}, defaultSubtype = FixedThresholdConfig.class)
public sealed interface NodeConfiguration permits FixedThresholdConfig, RelativeDifferenceConfig, StdDevAnomalyConfig, EDivisiveConfig {
}
