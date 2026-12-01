package com.sparrowwallet.frigate.io;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

public class ScanConfigTest {
    private static int effectiveMaxLabels(String computeBackend, Integer maxLabels) {
        Config.ScanConfig scan = new Config().getScan();
        scan.setComputeBackend(computeBackend);
        scan.setMaxLabels(maxLabels);
        return scan.getEffectiveMaxLabels();
    }

    @Test
    public void maxLabelsIsLimitedUnlessBackendIsCpu() {
        for(String computeBackend : new String[] {null, "AUTO", "GPU"}) {
            assertEquals(Config.ScanConfig.DEFAULT_MAX_LABELS, effectiveMaxLabels(computeBackend, null));
            assertEquals(5, effectiveMaxLabels(computeBackend, 5));
            assertEquals(15, effectiveMaxLabels(computeBackend, 15));
            assertEquals(15, effectiveMaxLabels(computeBackend, 16));
        }
        assertEquals(16, effectiveMaxLabels("CPU", 16));
    }
}
