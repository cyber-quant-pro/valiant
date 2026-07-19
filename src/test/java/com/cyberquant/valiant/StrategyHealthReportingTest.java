package com.cyberquant.valiant;

import com.alibaba.fastjson2.JSONObject;
import com.cyberquant.valiant.management.RuntimeHealthSnapshot.StrategyStatus;
import org.junit.Test;

import static org.junit.Assert.assertEquals;

public class StrategyHealthReportingTest {

    @Test
    public void strategyFailSafeIsVisibleAndCanBeExplicitlyCleared() {
        App app = App.useConfig("strategy-health-test", new JSONObject());

        app.reportStrategyError("position mismatch");
        assertEquals(StrategyStatus.ERROR, app.runtimeHealth().strategyStatus());
        assertEquals("position mismatch", app.runtimeHealth().reason());

        app.clearStrategyError();
    }
}
