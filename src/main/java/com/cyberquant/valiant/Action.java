package com.cyberquant.valiant;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import com.cyberquant.valiant.adapter.MdApi;
import com.cyberquant.valiant.adapter.TdApi;
import com.cyberquant.valiant.type.*;
import com.google.common.collect.Lists;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.checkerframework.checker.units.qual.A;

import java.time.LocalDateTime;
import java.util.List;

import static com.cyberquant.valiant.utils.RequestUtils.*;
import static com.cyberquant.valiant.utils.SymbolUtils.exchange;
import static com.cyberquant.valiant.utils.SymbolUtils.symbol;

@Slf4j
public class Action {

    private final MdApi mdApi;
    private final TdApi tdApi;

    private Action(MdApi mdApi, TdApi tdApi) {
        this.mdApi = mdApi;
        this.tdApi = tdApi;
    }

    static Action with(MdApi mdApi, TdApi tdApi) {
        return new Action(mdApi, tdApi);
    }

    public void userLogin() {
        justDo(this.tdApi.userLogin());
    }

    public void userLogout() {
        justDo(this.tdApi.userLogout());
    }

    public void subscribe(String localSymbol) {
        justDo(this.mdApi.subscribe(symbol(localSymbol)));
    }

    public void unsubscribe(String localSymbol) {
        justDo(this.mdApi.unsubscribe(symbol(localSymbol)));
    }

    public void buyOpen(String localSymbol, double price, int volume) {
        this.tdApi.orderInsert(exchange(localSymbol), symbol(localSymbol), true, price, volume, true);
    }


    public void buyClose(String localSymbol, double price, int volume) {
        this.tdApi.orderInsert(exchange(localSymbol), symbol(localSymbol), true, price, volume, false);
    }


    public void sellOpen(String localSymbol, double price, int volume) {
        this.tdApi.orderInsert(exchange(localSymbol), symbol(localSymbol), false, price, volume,true);
    }


    public void sellClose(String localSymbol, double price, int volume) {
        this.tdApi.orderInsert(exchange(localSymbol), symbol(localSymbol), false, price, volume,false);
    }


    public void cancel(String orderId, String localSymbol) {
        this.tdApi.orderCancel(orderId,exchange(localSymbol),symbol(localSymbol));
    }

    /**
     * 撤掉所有未全部成交的报单
     */
    public void cancelAll() {
        List<Order> orders = queryOrder(null,null,null);
        List<Order> needCancelOrders = orders.stream()
                .filter(o->Lists.newArrayList(Status.NO_TRADE,Status.PART_TRADED).contains(o.getStatus()))
                .toList();
        for (Order order : needCancelOrders) {
            this.tdApi.orderCancel(order.getOrderId(),order.getExchange().name(),order.getSymbol());
        }
    }

    public Account queryAccount() {
        String res = justDoCall(this.tdApi.qryTradingAccount());
        if(StringUtils.isBlank(res)){
            return null;
        }
        return new Account(JSON.parseObject(res));
    }

    public List<Order> queryOrder(String localSymbol, LocalDateTime from,LocalDateTime to) {
        String res = justDoCall(this.tdApi.qryOrder(symbol(localSymbol),null,null));
        if(StringUtils.isBlank(res)){
            return null;
        }
        return JSON.parseArray(res).stream().map(o -> new Order((JSONObject) o)).toList();
    }

    public List<Trade> queryTrade(String localSymbol, LocalDateTime from, LocalDateTime to) {
        String res = justDoCall(this.tdApi.qryTrade(symbol(localSymbol),null,null));
        if(StringUtils.isBlank(res)){
            return null;
        }
        return JSON.parseArray(res).stream().map(o -> new Trade((JSONObject) o)).toList();
    }


    @Deprecated
    public List<Position> queryPosition(String localSymbol) {
        String res = justDoCall(this.tdApi.qryInvestorPosition(symbol(localSymbol)));
        if(StringUtils.isBlank(res)){
            return null;
        }
        System.out.println(res);
        return null;
//        return JSON.parseArray(res).stream().map(o -> new Position((JSONObject) o)).toList();
    }




}
