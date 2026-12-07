package com.cyberquant.valiant.type;

import com.alibaba.fastjson2.JSONObject;
import com.cyberquant.valiant.App;
import com.cyberquant.valiant.adapter.MdApi;
import org.junit.Test;

import java.lang.reflect.Field;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;

public class TickTest {

    private static final Clock RECEIVE_CLOCK = Clock.fixed(Instant.parse("2026-07-16T16:00:00Z"),
        ZoneId.of("Asia/Shanghai"));

    @Test
    public void parsesCompleteCtpTickWithMillisecondEventTime() {
        JSONObject data = validTick();
        data.put("actionDay", "20260716");

        Tick tick = Tick.from(data, RECEIVE_CLOCK);

        assertEquals("FG609", tick.getSymbol());
        assertEquals(Exchange.DCE, tick.getExchange());
        assertEquals("20260717", tick.getTradingDay());
        assertEquals(LocalDateTime.of(2026, 7, 16, 23, 59, 59, 123_000_000), tick.getTime());
        assertEquals(1234.5D, tick.getLastPrice(), 0D);
    }

    @Test
    public void dceMissingActionDayUsesNearestReceiveDateAcrossMidnight() {
        Tick tick = Tick.from(validTick(), RECEIVE_CLOCK);

        assertEquals(LocalDateTime.of(2026, 7, 16, 23, 59, 59, 123_000_000), tick.getTime());
    }

    @Test
    public void czceUsesTheOwningAppDayWhileLegacyParsingUsesTheCurrentAppDay() throws Exception {
        Field currentApp = App.class.getDeclaredField("app");
        currentApp.setAccessible(true);
        App previous = App.instance();
        try {
            App owner = appWithTradingDay("tick-owner", "20260720");
            appWithTradingDay("tick-other", "20260721");
            JSONObject data = validTick();
            data.put("exchangeID", "CZCE");
            data.put("actionDay", "20260716");

            assertEquals("20260720", Tick.from(data, owner::tradingDay).getTradingDay());
            assertEquals("20260721", Tick.from(data).getTradingDay());
        } finally {
            currentApp.set(null, previous);
        }
    }

    @Test
    public void onlyCzceReadsTheSessionDayAndUsesTheQuoteDayIfUnavailable() {
        JSONObject data = validTick();
        data.put("actionDay", "20260716");
        assertEquals("20260717", Tick.from(data, () -> {
            throw new AssertionError("DCE must not query the session trading day");
        }).getTradingDay());

        data.put("exchangeID", "CZCE");
        assertEquals("20260717", Tick.from(data, () -> null).getTradingDay());
        assertEquals("20260717", Tick.from(data, () -> {
            throw new IllegalStateException("session day unavailable");
        }).getTradingDay());
    }

    @Test
    public void nonDceMissingActionDayIsRejectedInsteadOfUsingCurrentTime() {
        JSONObject data = validTick();
        data.put("exchangeID", "SHFE");

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
            () -> Tick.from(data, RECEIVE_CLOCK));

        org.junit.Assert.assertTrue(error.getMessage().contains("actionDay"));
    }

    @Test
    public void missingCriticalPriceIsRejected() {
        JSONObject data = validTick();
        data.remove("lastPrice");

        assertThrows(IllegalArgumentException.class, () -> Tick.from(data, RECEIVE_CLOCK));
    }

    @Test
    public void invalidMillisecondRangeIsRejected() {
        JSONObject data = validTick();
        data.put("updateMillisec", 1000);

        assertThrows(IllegalArgumentException.class, () -> Tick.from(data, RECEIVE_CLOCK));
    }

    private static App appWithTradingDay(String name, String tradingDay) throws ReflectiveOperationException {
        App app = App.useConfig(name, new JSONObject());
        Field md = App.class.getDeclaredField("mdApi");
        md.setAccessible(true);
        md.set(app, new MdApi(app) {
            @Override
            public String getTradingDay() {
                return tradingDay;
            }
        });
        return app;
    }

    private static JSONObject validTick() {
        JSONObject data = new JSONObject();
        data.put("instrumentID", "FG609");
        data.put("exchangeID", "DCE");
        data.put("tradingDay", "20260717");
        data.put("updateTime", "23:59:59");
        data.put("updateMillisec", 123);
        data.put("lastPrice", 1234.5D);
        data.put("volume", 42);
        data.put("openInterest", 88);
        return data;
    }
}
