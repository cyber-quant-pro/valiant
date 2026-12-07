package com.cyberquant.valiant.tool;

import com.alibaba.fastjson2.JSONObject;
import com.cyberquant.valiant.type.BarType;
import com.cyberquant.valiant.type.Contract;
import com.cyberquant.valiant.type.Exchange;
import org.junit.Test;

import java.time.LocalDateTime;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;

public class BarSessionCalendarTest {

    private final BarSessionCalendar calendar = new BarSessionCalendar();

    @Test
    public void standardExchangeUsesFifteenHundredClose() {
        assertEquals(LocalDateTime.of(2026, 7, 17, 14, 59), calendar.barEndExclusive(BarType.TAIL,
            "20260717", Exchange.CZCE, "FG609", null));
        assertEquals(LocalDateTime.of(2026, 7, 17, 15, 0), calendar.barEndExclusive(BarType.DAY,
            "20260717", Exchange.CZCE, "FG609", null));
    }

    @Test
    public void cffexTreasuryUsesFifteenFifteenOnOrdinaryTradingDay() {
        Contract contract = Contract.builder().symbol("T2609").exchange(Exchange.CFFEX)
            .expireDate(LocalDateTime.of(2026, 9, 11, 0, 0)).build();

        assertEquals(LocalDateTime.of(2026, 7, 17, 15, 14), calendar.barEndExclusive(BarType.TAIL,
            "20260717", Exchange.CFFEX, "T2609", contract));
        assertEquals(LocalDateTime.of(2026, 7, 17, 15, 15), calendar.barEndExclusive(BarType.DAY,
            "20260717", Exchange.CFFEX, "T2609", contract));
    }

    @Test
    public void cffexTreasuryUsesElevenThirtyOnExpiryDay() {
        Contract contract = Contract.builder().symbol("T2609").exchange(Exchange.CFFEX)
            .expireDate(LocalDateTime.of(2026, 9, 11, 0, 0)).build();

        assertEquals(LocalDateTime.of(2026, 9, 11, 11, 29), calendar.barEndExclusive(BarType.TAIL,
            "20260911", Exchange.CFFEX, "T2609", contract));
        assertEquals(LocalDateTime.of(2026, 9, 11, 11, 30), calendar.barEndExclusive(BarType.DAY,
            "20260911", Exchange.CFFEX, "T2609", contract));
    }

    @Test
    public void treasuryWithoutExpiryFailsClosed() {
        IllegalStateException error = assertThrows(IllegalStateException.class, () -> calendar.barEndExclusive(
            BarType.DAY, "20260717", Exchange.CFFEX, "T2609", null));

        assertEquals("missing expiry for CFFEX treasury contract: T2609", error.getMessage());
    }

    @Test
    public void unsupportedProxyExchangeFailsClosed() {
        assertThrows(IllegalStateException.class, () -> calendar.barEndExclusive(BarType.DAY,
            "20260717", Exchange.CTP, "FG609", null));
    }

    @Test
    public void contractParserRetainsFuturesExpiryDate() {
        JSONObject data = new JSONObject();
        data.put("instrumentID", "T2609");
        data.put("exchangeID", "CFFEX");
        data.put("instrumentName", "ten-year treasury");
        data.put("productClass", "1");
        data.put("volumeMultiple", 10_000);
        data.put("priceTick", 0.005D);
        data.put("longMarginRatio", 0.02D);
        data.put("shortMarginRatio", 0.02D);
        data.put("isTrading", true);
        data.put("expireDate", "20260911");

        Contract contract = new Contract(data);

        assertEquals(LocalDateTime.of(2026, 9, 11, 0, 0), contract.getExpireDate());
    }
}
