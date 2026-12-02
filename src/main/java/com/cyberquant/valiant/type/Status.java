package com.cyberquant.valiant.type;

public enum Status {

    TRADED,
    PART_TRADED,
    NO_TRADE,
    PART_TRADED_NOT_QUEUEING,
    NO_TRADE_NOT_QUEUEING,
    CANCELED,
    UN_KNOWN,
    NOT_TOUCHED,
    TOUCHED,
    ;

    public boolean isQueueing() {
        return this == PART_TRADED || this == NO_TRADE;
    }

    /** Broker states that can still become a fill and therefore remain under supervision. */
    public boolean isActive() {
        return isQueueing() || this == UN_KNOWN || this == NOT_TOUCHED || this == TOUCHED;
    }

    public boolean isTerminalWithoutFullFill() {
        return this == PART_TRADED_NOT_QUEUEING || this == NO_TRADE_NOT_QUEUEING || this == CANCELED;
    }

}
