package com.cyberquant.valiant;

import com.cyberquant.valiant.type.Status;
import org.junit.Test;

import static com.cyberquant.gallant.ctp4jConstants.THOST_FTDC_OST_NoTradeNotQueueing;
import static com.cyberquant.gallant.ctp4jConstants.THOST_FTDC_OST_NoTradeQueueing;
import static com.cyberquant.gallant.ctp4jConstants.THOST_FTDC_OST_PartTradedNotQueueing;
import static com.cyberquant.gallant.ctp4jConstants.THOST_FTDC_OST_PartTradedQueueing;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class OrderStatusMappingTest {

    @Test
    public void queueingAndNotQueueingStatesRemainDistinct() {
        assertEquals(Status.NO_TRADE,
            Constants.STATUS_TYPE_MAP.get(Character.toString(THOST_FTDC_OST_NoTradeQueueing)));
        assertEquals(Status.PART_TRADED,
            Constants.STATUS_TYPE_MAP.get(Character.toString(THOST_FTDC_OST_PartTradedQueueing)));
        assertEquals(Status.NO_TRADE_NOT_QUEUEING,
            Constants.STATUS_TYPE_MAP.get(Character.toString(THOST_FTDC_OST_NoTradeNotQueueing)));
        assertEquals(Status.PART_TRADED_NOT_QUEUEING,
            Constants.STATUS_TYPE_MAP.get(Character.toString(THOST_FTDC_OST_PartTradedNotQueueing)));

        assertTrue(Status.NO_TRADE.isQueueing());
        assertTrue(Status.PART_TRADED.isQueueing());
        assertFalse(Status.NO_TRADE_NOT_QUEUEING.isQueueing());
        assertTrue(Status.PART_TRADED_NOT_QUEUEING.isTerminalWithoutFullFill());
    }
}
