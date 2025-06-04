package com.cyberquant.valiant;

import com.cyberquant.valiant.type.*;

import java.util.List;

public interface Strategy extends LifeCycle{

    default void onTicket(Ticket ticket) {}

    default void onBar(Bar bar) {}

    default void onBatch(List<Bar> batch) {}

    default void onOrder(Order order) {}

    default void onTrade(Trade trade) {}

    default void onContract(Contract contract) {}


}
