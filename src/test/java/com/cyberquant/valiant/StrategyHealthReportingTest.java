package com.cyberquant.valiant;

import com.alibaba.fastjson2.JSONObject;
import com.cyberquant.valiant.adapter.TdApi;
import com.cyberquant.valiant.management.RuntimeHealthSnapshot;
import com.cyberquant.valiant.management.RuntimeHealthSnapshot.LifecycleStatus;
import com.cyberquant.valiant.management.RuntimeHealthSnapshot.StrategyStatus;
import org.junit.Test;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.Assert.assertEquals;

public class StrategyHealthReportingTest {

    @Test
    public void strategyFailSafeIsVisibleAndCanBeExplicitlyCleared() {
        App app = App.useConfig("strategy-health-test", new JSONObject());

        app.reportStrategyError("position mismatch");
        assertEquals(StrategyStatus.ERROR, app.runtimeHealth().strategyStatus());
        assertEquals("position mismatch", app.runtimeHealth().reason());

        app.clearStrategyError();
        assertEquals(StrategyStatus.READY, app.runtimeHealth().strategyStatus());
        assertEquals(LifecycleStatus.DORMANT, app.runtimeHealth().lifecycleStatus());
    }

    @Test
    public void clearingStrategyErrorExposesTradingErrorUntilTdRecovers() {
        AtomicBoolean tradingReady = new AtomicBoolean();
        App app = App.useConfig("trading-health-test", new JSONObject());
        TdApi td = new TdApi(app) {
            @Override
            public TradingHealthSnapshot healthSnapshot() {
                boolean ready = tradingReady.get();
                return new TradingHealthSnapshot(ready ? TradingState.READY : TradingState.RECONCILING,
                    ready, ready, "reconciling");
            }
        };
        AppManagement management = new AppManagement(new AppConfig(app.name(), app.config()), () -> null, () -> td);
        management.markActive();
        management.reportStrategyError("position mismatch");
        assertEquals("position mismatch", management.snapshot().reason());

        management.clearStrategyError();
        assertEquals("trading API is not ready: reconciling", management.snapshot().reason());
        tradingReady.set(true);
        assertEquals(StrategyStatus.READY, management.snapshot().strategyStatus());
    }

    @Test
    public void lateHealthSampleAndStrategyErrorPreserveStoppedStatus() throws Exception {
        CompletableFuture<Void> sampling = new CompletableFuture<>();
        CompletableFuture<Void> finishSample = new CompletableFuture<>();
        AppManagement management = new AppManagement(new AppConfig("late-observer", new JSONObject()),
            () -> null, () -> {
                sampling.complete(null);
                finishSample.orTimeout(5, TimeUnit.SECONDS).join();
                return null;
            });
        management.markActive();
        CompletableFuture<RuntimeHealthSnapshot> snapshot = CompletableFuture.supplyAsync(management::snapshot);
        try {
            sampling.get(5, TimeUnit.SECONDS);
            management.stopped("stopped");
            management.reportStrategyError("strategy callback reported after stop");
        } finally {
            finishSample.complete(null);
        }
        RuntimeHealthSnapshot afterStop = snapshot.get(5, TimeUnit.SECONDS);
        assertEquals(LifecycleStatus.STOPPED, afterStop.lifecycleStatus());
        assertEquals(StrategyStatus.STOPPED, afterStop.strategyStatus());
        assertEquals("stopped", afterStop.reason());
    }
}
