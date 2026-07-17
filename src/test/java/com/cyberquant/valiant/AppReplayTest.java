package com.cyberquant.valiant;

import com.alibaba.fastjson2.JSONObject;
import com.cyberquant.valiant.type.Bar;
import com.cyberquant.valiant.type.BarType;
import org.junit.Test;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;

public class AppReplayTest {

    @Test
    public void replayBatchIsSortedAndIsolatedAcrossCallbacks() {
        App app = App.useConfig("replay-isolation", testConfig());
        List<String> firstBatchSymbols = new ArrayList<>();
        List<String> secondBarSymbols = new ArrayList<>();
        app.addStrategy(new Strategy() {
            @Override
            public void onBar(Bar bar) {
                bar.setSymbol("mutated");
            }

            @Override
            public void onBatch(List<Bar> batch) {
                firstBatchSymbols.addAll(batch.stream().map(Bar::getSymbol).toList());
            }
        });
        app.addStrategy(new Strategy() {
            @Override
            public void onBar(Bar bar) {
                secondBarSymbols.add(bar.getSymbol());
            }
        });

        app.dispatchReplayBatch(List.of(bar("B609"), bar("A609")));

        assertEquals(List.of("A609", "B609"), firstBatchSymbols);
        assertEquals(List.of("A609", "B609"), secondBarSymbols);
    }

    @Test
    public void replayStopsBeforeBatchWhenOnBarFails() {
        App app = App.useConfig("replay-failure", testConfig());
        AtomicInteger batchCallbacks = new AtomicInteger();
        app.addStrategy(new Strategy() {
            @Override
            public void onBar(Bar bar) {
                throw new IllegalStateException("injected replay failure");
            }

            @Override
            public void onBatch(List<Bar> batch) {
                batchCallbacks.incrementAndGet();
            }
        });

        assertThrows(IllegalStateException.class, () -> app.dispatchReplayBatch(List.of(bar("A609"))));
        assertEquals(0, batchCallbacks.get());
    }

    private static JSONObject testConfig() {
        JSONObject config = new JSONObject();
        config.put("pattern", "test");
        return config;
    }

    private static Bar bar(String symbol) {
        Bar bar = new Bar();
        bar.setTradingDay("20260716");
        bar.setSymbol(symbol);
        bar.setTime(LocalDateTime.of(2026, 7, 16, 10, 10));
        bar.setType(BarType.MINUTE);
        return bar;
    }
}
