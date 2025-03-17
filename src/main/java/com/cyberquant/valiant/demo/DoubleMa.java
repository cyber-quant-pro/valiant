package com.cyberquant.valiant.demo;

import com.alibaba.fastjson2.JSON;
import com.cyberquant.valiant.App;
import com.cyberquant.valiant.Strategy;
import com.cyberquant.valiant.type.Bar;
import com.cyberquant.valiant.type.Ticket;
import lombok.extern.slf4j.Slf4j;

@Slf4j
public class DoubleMa implements Strategy {

    @Override
    public void init() {
        log.info("DoubleMa init success");

    }

    @Override
    public void onTicket(Ticket ticket) {
        System.out.println(JSON.toJSONString(ticket));
    }

    @Override
    public void onBar(Bar bar) {
//        App.instance().action().buyOpen(bar.getSymbol(),1000,1, OrderType.FAK);
    }
}
