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

    private MdApi mdApi;
    private TdApi tdApi;

    Action() {
    }

    private Action(MdApi mdApi, TdApi tdApi) {
        this.mdApi = mdApi;
        this.tdApi = tdApi;
    }

    static Action with(MdApi mdApi, TdApi tdApi) {
        return new Action(mdApi, tdApi);
    }

    /**
     * 登入
     */
    public void userLogin() {
        justDo(this.tdApi.userLogin());
    }

    /**
     * 登出
     */
    public void userLogout() {
        justDo(this.tdApi.userLogout());
    }

    /**
     * 订阅合约数据
     *
     * @param symbol 合约
     */
    public void subscribe(String symbol) {
        justDo(this.mdApi.subscribe(symbol));
    }

    /**
     * 批量订阅合约
     *
     * @param symbols 合约列表
     */
    public void subscribe(List<String> symbols) {
        justDo(this.mdApi.subscribe(symbols));
    }

    /**
     * 取消订阅
     *
     * @param symbol 合约
     */
    public void unsubscribe(String symbol) {
        justDo(this.mdApi.unsubscribe(symbol));
    }

    /**
     * 买开
     *
     * @param localSymbol 合约
     * @param price       价格
     * @param volume      手数
     */
    public void buyOpen(String localSymbol, double price, int volume) {
        if (volume <= 0) {
            log.info("buyOpen:tradingDay={},localSymbol={},price={},volume={},volume<=0,ignore this buyOpen", App.instance().tradingDay(), localSymbol, price, volume);
            return;
        }

        this.tdApi.orderInsert(exchange(localSymbol), symbol(localSymbol), true, price, volume, true);
        log.info("buyOpen:tradingDay={},localSymbol={},price={},volume={}", App.instance().tradingDay(), localSymbol, price, volume);
    }


    /**
     * 买平
     *
     * @param localSymbol 合约
     * @param price       价格
     * @param volume      手数
     */
    public void buyClose(String localSymbol, double price, int volume) {
        if (volume <= 0) {
            log.info("buyClose:tradingDay={},localSymbol={},price={},volume={},volume<=0,ignore this buyClose", App.instance().tradingDay(), localSymbol, price, volume);
            return;
        }
        this.tdApi.orderInsert(exchange(localSymbol), symbol(localSymbol), true, price, volume, false);
        log.info("buyClose:tradingDay={},localSymbol={},price={},volume={}", App.instance().tradingDay(), localSymbol, price, volume);
    }


    /**
     * 卖开
     *
     * @param localSymbol 合约
     * @param price       价格
     * @param volume      手数
     */
    public void sellOpen(String localSymbol, double price, int volume) {
        if (volume <= 0) {
            log.info("sellOpen:tradingDay={},localSymbol={},price={},volume={},volume<=0,ignore this sellOpen", App.instance().tradingDay(), localSymbol, price, volume);
            return;
        }
        this.tdApi.orderInsert(exchange(localSymbol), symbol(localSymbol), false, price, volume, true);
        log.info("sellOpen:tradingDay={},localSymbol={},price={},volume={}", App.instance().tradingDay(), localSymbol, price, volume);
    }


    /**
     * 卖平
     *
     * @param localSymbol 合约
     * @param price       价格
     * @param volume      手数
     */
    public void sellClose(String localSymbol, double price, int volume) {
        if (volume <= 0) {
            log.info("sellClose:tradingDay={},localSymbol={},price={},volume={},volume<=0,ignore this sellClose", App.instance().tradingDay(), localSymbol, price, volume);
            return;
        }
        this.tdApi.orderInsert(exchange(localSymbol), symbol(localSymbol), false, price, volume, false);
        log.info("sellClose:tradingDay={},localSymbol={},price={},volume={}", App.instance().tradingDay(), localSymbol, price, volume);
    }

    /**
     * 平仓
     * 即平掉当前合约的所有仓位
     *
     * @param localSymbol 合约
     * @param price       价格
     */
    public void close(String localSymbol, double price) {
        List<Position> positions = queryPosition(localSymbol);
        int sellVolume = 0;
        int buyVolume = 0;
        for (Position position : positions) {
            if (Direction.BUY.equals(position.getDirection())) {
                buyVolume += position.getVolume();
            } else {
                sellVolume += position.getVolume();
            }
        }
        if (buyVolume != 0) {
            buyClose(localSymbol, price, buyVolume);
        }
        if (sellVolume != 0) {
            sellClose(localSymbol, price, sellVolume);
        }
        log.info("close:tradingDay={},localSymbol={},price={}", App.instance().tradingDay(), localSymbol, price);
    }

    /**
     * 转多
     * <p>
     * 1.如果当前存在空头仓位，则以传入价格平掉所有空头仓位。
     * 2.以传入价格开对应的空头仓位
     *
     * @param localSymbol 合约
     * @param price       买开的价格
     * @param volume      手数
     */
    public void buySwitch(String localSymbol, double price, int volume) {
        List<Position> positions = queryPosition(localSymbol);
        int sellVolume = 0;
        for (Position position : positions) {
            if (Direction.SELL.equals(position.getDirection())) {
                sellVolume += position.getVolume();
            }
        }
        if (sellVolume != 0) {
            sellClose(localSymbol, price, sellVolume);
        }
        buyOpen(localSymbol, price, volume);
        log.info("buySwitch:tradingDay={},localSymbol={},price={},volume={}", App.instance().tradingDay(), localSymbol, price, volume);
    }

    /**
     * 转空
     * 1.如果当前存在多头仓位，则以传入价格平掉所有多头仓位
     * 2.以传入价格开对应的多头仓位
     *
     * @param localSymbol 合约
     * @param price       价格
     * @param volume      手数
     */
    public void sellSwitch(String localSymbol, double price, int volume) {
        List<Position> positions = queryPosition(localSymbol);
        int buyVolume = 0;
        for (Position position : positions) {
            if (Direction.BUY.equals(position.getDirection())) {
                buyVolume += position.getVolume();
            }
        }
        if (buyVolume != 0) {
            buyClose(localSymbol, price, buyVolume);
        }
        sellOpen(localSymbol, price, volume);
        log.info("sellSwitch:tradingDay={},localSymbol={},price={},volume={}", App.instance().tradingDay(), localSymbol, price, volume);
    }


    /**
     * 撤单
     *
     * @param orderId     订单ID
     * @param localSymbol 合约
     */
    public void cancel(String orderId, String localSymbol) {
        this.tdApi.orderCancel(orderId, exchange(localSymbol), symbol(localSymbol));
        log.info("cancel:tradingDay={},orderId={},localSymbol={}", App.instance().tradingDay(), orderId, localSymbol);
    }

    /**
     * 全撤
     */
    public void cancelAll() {
        List<Order> orders = queryOrder(null, null, null);
        List<Order> needCancelOrders = orders.stream().filter(o -> Lists.newArrayList(Status.NO_TRADE, Status.PART_TRADED).contains(o.getStatus())).toList();
        for (Order order : needCancelOrders) {
            this.tdApi.orderCancel(order.getOrderId(), order.getExchange().name(), order.getSymbol());
        }
        log.info("cancelAll:tradingDay={},needCancelOrders={}", App.instance().tradingDay(), needCancelOrders);
    }

    /**
     * 账户查询
     *
     * @return 返回当前账户信息，包含权益/保证金占用/可用余额
     */
    public Account queryAccount() {
        String res = justDoCall(this.tdApi.qryTradingAccount());
        if (StringUtils.isBlank(res)) {
            return null;
        }
        return new Account(JSON.parseObject(res));
    }


    /**
     * 查询当前账户的报单信息
     *
     * @param localSymbol 合约  可以为空
     * @param from        时间-开始  可以为空
     * @param to          时间-结束  可以为空
     * @return 符合条件的报单信息
     */
    public List<Order> queryOrder(String localSymbol, LocalDateTime from, LocalDateTime to) {
        String res = justDoCall(this.tdApi.qryOrder(symbol(localSymbol), null, null));
        if (StringUtils.isBlank(res)) {
            return null;
        }
        return JSON.parseArray(res).stream().map(o -> new Order((JSONObject) o)).toList();
    }

    /**
     * 查询当前账户的成交信息
     *
     * @param localSymbol 合约 可以为空
     * @param from        时间-开始 可以为空
     * @param to          时间-结束 可以为空
     * @return 符合条件的成交信息
     */
    public List<Trade> queryTrade(String localSymbol, LocalDateTime from, LocalDateTime to) {
        String res = justDoCall(this.tdApi.qryTrade(symbol(localSymbol), null, null));
        if (StringUtils.isBlank(res)) {
            return null;
        }
        return JSON.parseArray(res).stream().map(o -> new Trade((JSONObject) o)).toList();
    }


    /**
     * 查询当前账户的持仓信息
     *
     * @param localSymbol 合约，可以为空
     * @return 符合条件的持仓信息
     */
    public List<Position> queryPosition(String localSymbol) {
        String res = justDoCall(this.tdApi.qryInvestorPosition(symbol(localSymbol)));
        if (StringUtils.isBlank(res)) {
            return null;
        }
        return JSON.parseArray(res).stream().map(o -> new Position((JSONObject) o)).toList();
    }

    public TdApi tdApi() {
        return this.tdApi;
    }

    public MdApi mdApi() {
        return this.mdApi;
    }


}
