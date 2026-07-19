package com.cyberquant.valiant.type;

public enum Status {

    TRADED,
    PART_TRADED,
    NO_TRADE,
    PART_TRADED_NOT_QUEUEING,
    NO_TRADE_NOT_QUEUEING,
    CANCELED,
    UN_KNOWN,
    ;

    public boolean isQueueing() {
        return this == PART_TRADED || this == NO_TRADE;
    }

    public boolean isTerminalWithoutFullFill() {
        return this == PART_TRADED_NOT_QUEUEING || this == NO_TRADE_NOT_QUEUEING || this == CANCELED;
    }

}
