package com.cyberquant.valiant;

import com.cyberquant.valiant.type.*;

public interface Strategy {

    default void init(){}

    default void onTicket(Ticket ticket) {}

    default void onBar(Bar bar) {}

    default void onOrder(Order order) {}

    default void onTrade(Trade trade) {}

    default void onContract(Contract contract) {}


}
