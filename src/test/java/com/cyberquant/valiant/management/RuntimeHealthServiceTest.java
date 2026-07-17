package com.cyberquant.valiant.management;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;

import com.cyberquant.valiant.management.RuntimeHealthSnapshot.LifecycleStatus;
import com.cyberquant.valiant.management.RuntimeHealthSnapshot.MarketDataStatus;
import com.cyberquant.valiant.management.RuntimeHealthSnapshot.StrategyStatus;
import org.junit.Test;

import java.util.List;

public class RuntimeHealthServiceTest {

    @Test
    public void publishesImmutableLifecycleAndStoredVersionSnapshots() {
        ApplicationDescriptor descriptor = new ApplicationDescriptor("sar", "instance-1", "1.0.0", "1.2.36",
            1, "1", List.of("config"));
        RuntimeHealthService service = new RuntimeHealthService(descriptor, "loaded", "stored-1",
            StrategyStatus.READY, "healthy");
        RuntimeHealthSnapshot initial = service.snapshot();

        service.transition(StrategyStatus.READY, LifecycleStatus.ACTIVE, MarketDataStatus.HEALTHY, "healthy");
        service.updateStoredConfigVersion("stored-2");
        RuntimeHealthSnapshot current = service.snapshot();

        assertEquals(LifecycleStatus.DORMANT, initial.lifecycleStatus());
        assertEquals(LifecycleStatus.ACTIVE, current.lifecycleStatus());
        assertEquals(MarketDataStatus.HEALTHY, current.marketDataStatus());
        assertEquals("loaded", current.configVersion());
        assertEquals("stored-2", current.storedConfigVersion());
        assertNotEquals(initial, current);

        java.time.Instant unchangedAt = current.updatedAt();
        service.updateStoredConfigVersion("stored-2");
        assertEquals(unchangedAt, service.snapshot().updatedAt());
    }
}
