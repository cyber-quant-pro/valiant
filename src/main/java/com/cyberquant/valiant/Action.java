package com.cyberquant.valiant;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import com.cyberquant.valiant.adapter.MdApi;
import com.cyberquant.valiant.adapter.TdApi;
import com.cyberquant.valiant.type.*;
import com.cyberquant.valiant.utils.TimeUtils;
import com.google.common.collect.Lists;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;

import static com.cyberquant.valiant.utils.RequestUtils.*;
import static com.cyberquant.valiant.utils.SymbolUtils.exchange;
import static com.cyberquant.valiant.utils.SymbolUtils.symbol;

/**
 * 策略的行情订阅、账户查询和委托入口。实盘开平仓方法提交限价委托，
 * 报单状态和成交分别通过 {@link Strategy#onOrder} 和 {@link Strategy#onTrade} 回报。
 */
@Slf4j
public class Action {

    final App owner;
    private final MdApi mdApi;
    private final TdApi tdApi;

    Action(App owner, MdApi mdApi, TdApi tdApi) {
        this.owner = owner;
        this.mdApi = mdApi;
        this.tdApi = tdApi;
    }

    Action(App owner) {
        this(owner, null, null);
    }

    Action() {
        this(App.instance());
    }

    final LocalDateTime tradingDay() {
        return owner == null ? null : owner.tradingDay();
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
     * 提交买入开仓限价委托。
     *
     * @param localSymbol 合约
     * @param price       价格
     * @param volume      手数
     */
    public synchronized void buyOpen(String localSymbol, double price, int volume) {
        if (volume <= 0) {
            log.info("buyOpen:tradingDay={},localSymbol={},price={},volume={},volume<=0,ignore this buyOpen", tradingDay(), localSymbol, price, volume);
            return;
        }
        submitOpenLong(localSymbol, price, volume);
        log.info("buyOpen:tradingDay={},localSymbol={},price={},volume={}", tradingDay(), localSymbol, price, volume);
    }

    public synchronized OrderHandle submitOpenLong(String localSymbol, double price, int volume) {
        requirePositiveVolume(volume);
        ensureTradingReadyForOpen(localSymbol);
        return requireTdApiForOrder("open position").submitOrder(exchange(localSymbol), symbol(localSymbol), true, price, volume, true);
    }

    public synchronized OrderHandle submitOpenLong(String localSymbol, double price, int volume, String orderRef) {
        requirePositiveVolume(volume);
        ensureTradingReadyForOpen(localSymbol);
        return requireTdApiForOrder("open position").submitOrder(exchange(localSymbol), symbol(localSymbol), true, price, volume, true, orderRef);
    }

    /**
     * 提交买入开仓限价委托，等同于 {@link #buyOpen}。
     *
     * @param localSymbol 合约
     * @param price       价格
     * @param volume      手数
     */
    public synchronized void openLong(String localSymbol, double price, int volume) {
        buyOpen(localSymbol, price, volume);
    }

    /**
     * 提交卖出开仓限价委托。
     *
     * @param localSymbol 合约
     * @param price       价格
     * @param volume      手数
     */
    public synchronized void sellOpen(String localSymbol, double price, int volume) {
        if (volume <= 0) {
            log.info("sellOpen:tradingDay={},localSymbol={},price={},volume={},volume<=0,ignore this sellOpen", tradingDay(), localSymbol, price, volume);
            return;
        }
        submitOpenShort(localSymbol, price, volume);
        log.info("sellOpen:tradingDay={},localSymbol={},price={},volume={}", tradingDay(), localSymbol, price, volume);
    }

    public synchronized OrderHandle submitOpenShort(String localSymbol, double price, int volume) {
        requirePositiveVolume(volume);
        ensureTradingReadyForOpen(localSymbol);
        return requireTdApiForOrder("open position").submitOrder(exchange(localSymbol), symbol(localSymbol), false, price, volume, true);
    }

    public synchronized OrderHandle submitOpenShort(String localSymbol, double price, int volume, String orderRef) {
        requirePositiveVolume(volume);
        ensureTradingReadyForOpen(localSymbol);
        return requireTdApiForOrder("open position").submitOrder(exchange(localSymbol), symbol(localSymbol), false, price, volume, true, orderRef);
    }

    /**
     * 提交卖出开仓限价委托，等同于 {@link #sellOpen}。
     *
     * @param localSymbol 合约
     * @param price       价格
     * @param volume      手数
     */
    public synchronized void openShort(String localSymbol, double price, int volume) {
        sellOpen(localSymbol, price, volume);
    }

    private void ensureMarketDataReadyForOpen(String localSymbol) {
        if (mdApi != null && mdApi.isTradingReady(localSymbol)) {
            return;
        }
        String health = mdApi == null ? "market data API is disabled" : mdApi.healthSnapshot().toString();
        throw new IllegalStateException("opening position is blocked because market data is not ready: " + health);
    }

    private void ensureTradingReadyForOpen(String localSymbol) {
        ensureMarketDataReadyForOpen(localSymbol);
        if (tdApi == null || !tdApi.isTradingReady()) {
            String health = tdApi == null ? "trading API is disabled" : tdApi.healthSnapshot().toString();
            throw new IllegalStateException("opening position is blocked because trading is not ready: " + health);
        }
    }

    /** 报撤单需要 TD 已完成对账且已启用策略回报分发。 */
    private TdApi requireTdApiForOrder(String operation) {
        if (tdApi == null) {
            throw new IllegalStateException(operation + " is unavailable because the trading API is disabled");
        }
        TdApi.TradingHealthSnapshot health = tdApi.healthSnapshot();
        if (!health.ready()) {
            throw new IllegalStateException(operation + " is unavailable because the trading API is not ready: " + health);
        }
        return tdApi;
    }

    /** 账户查询只要求 TD 会话已完成对账，策略初始化期间也可以调用。 */
    private TdApi requireTdApiForQuery(String operation) {
        if (tdApi == null) {
            throw new IllegalStateException(operation + " is unavailable because the trading API is disabled");
        }
        if (!tdApi.isSessionReady()) {
            throw new IllegalStateException(operation + " is unavailable because the trading session is not ready: "
                + tdApi.healthSnapshot());
        }
        return tdApi;
    }

    private static void requirePositiveVolume(int volume) {
        if (volume <= 0) {
            throw new IllegalArgumentException("volume must be positive");
        }
    }

    /**
     * 提交买入平仓限价委托。
     *
     * @param localSymbol 合约
     * @param price       价格
     * @param volume      手数
     */
    public synchronized void buyClose(String localSymbol, double price, int volume) {
        if (volume <= 0) {
            log.info("buyClose:tradingDay={},localSymbol={},price={},volume={},volume<=0,ignore this buyClose", tradingDay(), localSymbol, price, volume);
            return;
        }
        submitCloseShort(localSymbol, price, volume);
        log.info("buyClose:tradingDay={},localSymbol={},price={},volume={}", tradingDay(), localSymbol, price, volume);
    }

    public synchronized OrderHandle submitCloseShort(String localSymbol, double price, int volume) {
        requirePositiveVolume(volume);
        return requireTdApiForOrder("close position").submitOrder(exchange(localSymbol), symbol(localSymbol), true, price, volume, false);
    }

    public synchronized OrderHandle submitCloseShort(String localSymbol, double price, int volume, String orderRef) {
        requirePositiveVolume(volume);
        return requireTdApiForOrder("close position").submitOrder(exchange(localSymbol), symbol(localSymbol), true, price, volume, false, orderRef);
    }

    /**
     * 提交买入平仓限价委托，等同于 {@link #buyClose}。
     *
     * @param localSymbol 合约
     * @param price       价格
     * @param volume      手数
     */
    public synchronized void closeShort(String localSymbol, double price, int volume) {
        buyClose(localSymbol, price, volume);
    }


    /**
     * 提交卖出平仓限价委托。
     *
     * @param localSymbol 合约
     * @param price       价格
     * @param volume      手数
     */
    public synchronized void sellClose(String localSymbol, double price, int volume) {
        if (volume <= 0) {
            log.info("sellClose:tradingDay={},localSymbol={},price={},volume={},volume<=0,ignore this sellClose", tradingDay(), localSymbol, price, volume);
            return;
        }
        submitCloseLong(localSymbol, price, volume);
        log.info("sellClose:tradingDay={},localSymbol={},price={},volume={}", tradingDay(), localSymbol, price, volume);
    }

    public synchronized OrderHandle submitCloseLong(String localSymbol, double price, int volume) {
        requirePositiveVolume(volume);
        return requireTdApiForOrder("close position").submitOrder(exchange(localSymbol), symbol(localSymbol), false, price, volume, false);
    }

    public synchronized OrderHandle submitCloseLong(String localSymbol, double price, int volume, String orderRef) {
        requirePositiveVolume(volume);
        return requireTdApiForOrder("close position").submitOrder(exchange(localSymbol), symbol(localSymbol), false, price, volume, false, orderRef);
    }

    /** Reserve a CTP OrderRef so the strategy can durably record intent before sending the order. */
    public synchronized String reserveOrderRef() {
        return String.valueOf(nextId());
    }

    /**
     * 提交卖出平仓限价委托，等同于 {@link #sellClose}。
     *
     * @param localSymbol 合约
     * @param price       价格
     * @param volume      手数
     */
    public synchronized void closeLong(String localSymbol, double price, int volume) {
        sellClose(localSymbol, price, volume);
    }


    /**
     * 按查询到的多头和空头持仓手数，分别提交该合约的平仓限价委托。
     *
     * @param localSymbol 合约
     * @param price       价格
     */
    public synchronized void close(String localSymbol, double price) {
        List<Position> positions = queryPosition(localSymbol);

        int longVolume = 0;
        int shortVolume = 0;
        for (Position position : positions) {
            if (PositionType.LONG.equals(position.getPositionType())) {
                longVolume += position.getVolume();
            } else {
                shortVolume += position.getVolume();
            }
        }
        if (longVolume != 0) {
            closeLong(localSymbol, price, longVolume);
        }
        if (shortVolume != 0) {
            closeShort(localSymbol, price, shortVolume);
        }
        log.info("close:tradingDay={},localSymbol={},price={}", tradingDay(), localSymbol, price);
    }

    /**
     * 按现有空头手数提交买平委托，随后按 volume 提交买开委托。后续成交由交易所回报。
     *
     * @param localSymbol 合约
     * @param price       买开的价格
     * @param volume      手数
     */
    public synchronized void switchLong(String localSymbol, double price, int volume) {
        List<Position> positions = queryPosition(localSymbol);
        int shortVolume = 0;
        for (Position position : positions) {
            if (PositionType.SHORT.equals(position.getPositionType())) {
                shortVolume += position.getVolume();
            }
        }
        if (shortVolume != 0) {
            closeShort(localSymbol, price, shortVolume);
        }
        openLong(localSymbol, price, volume);
        log.info("switchLong:tradingDay={},localSymbol={},price={},volume={}", tradingDay(), localSymbol, price, volume);
    }

    /**
     * 按现有多头手数提交卖平委托，随后按 volume 提交卖开委托。后续成交由交易所回报。
     *
     * @param localSymbol 合约
     * @param price       价格
     * @param volume      手数
     */
    public synchronized void switchShort(String localSymbol, double price, int volume) {
        List<Position> positions = queryPosition(localSymbol);
        int longVolume = 0;
        for (Position position : positions) {
            if (PositionType.LONG.equals(position.getPositionType())) {
                longVolume += position.getVolume();
            }
        }
        if (longVolume != 0) {
            closeLong(localSymbol, price, longVolume);
        }
        openShort(localSymbol, price, volume);
        log.info("switchShort:tradingDay={},localSymbol={},price={},volume={}", tradingDay(), localSymbol, price, volume);
    }


    /**
     * 按交易所报单编号提交撤单请求。
     *
     * @param orderId     订单ID
     * @param localSymbol 合约
     */
    public synchronized void cancel(String orderId, String localSymbol) {
        submitCancel(orderId, localSymbol);
        log.info("cancel:tradingDay={},orderId={},localSymbol={}", tradingDay(), orderId, localSymbol);
    }

    /**
     * Submit a cancellation and expose its asynchronous CTP acknowledgement.
     * Final cancellation is still reported through {@code Strategy.onOrder}.
     */
    public synchronized CompletableFuture<Void> submitCancel(String orderId, String localSymbol) {
        if (StringUtils.isBlank(orderId)) {
            throw new IllegalArgumentException("exchange order id is blank");
        }
        return requireTdApiForOrder("cancel order").orderCancel(orderId, exchange(localSymbol), symbol(localSymbol))
            .thenApply(ignored -> null);
    }

    /**
     * 查询当前账户的活动委托并逐笔请求撤单。
     */
    public synchronized void cancelAll() {
        List<Order> orders = queryOrder(null, null, null);
        List<Order> needCancelOrders = orders.stream().filter(o -> o.getStatus() != null
            && o.getStatus().isActive()).toList();
        for (Order order : needCancelOrders) {
            requireTdApiForOrder("cancel order").orderCancel(order.getOrderId(), order.getExchange().name(), order.getSymbol());
        }
        log.info("cancelAll:tradingDay={},orderCount={}", tradingDay(), needCancelOrders.size());
    }

    /**
     * 账户查询
     *
     * @return 返回当前账户信息，包含权益/保证金占用/可用余额
     */
    public synchronized Account queryAccount() {
        String res = justDoCall(requireTdApiForQuery("query account").qryTradingAccount());
        if (StringUtils.isBlank(res)) {
            return null;
        }
        return new Account(JSON.parseObject(res));
    }


    /**
     * 查询当前账户的报单信息
     *
     * @param localSymbol 合约  可以为空
     * @param from        保留参数，当前查询按合约返回交易日内的报单
     * @param to          保留参数，与 from 一同忽略
     * @return 符合条件的报单信息
     */
    public synchronized List<Order> queryOrder(String localSymbol, LocalDateTime from, LocalDateTime to) {
        String res = justDoCall(requireTdApiForQuery("query order").qryOrder(symbol(localSymbol), null, null));
        if (StringUtils.isBlank(res) || Constants.nullStr(res)) {
            return Lists.newArrayList();
        }
        Object o = JSON.parse(res);
        if (o instanceof JSONArray) {
            return ((JSONArray) o).stream().map(d -> new Order((JSONObject) d)).toList();
        } else {
            return Lists.newArrayList(new Order((JSONObject) o));
        }

    }

    public synchronized Order queryOrder(String orderId){
        String res = justDoCall(requireTdApiForQuery("query order").qryOrder(orderId));
        if (StringUtils.isBlank(res) || Constants.nullStr(res)) {
            return null;
        }
        Object o = JSON.parse(res);
        return new Order((JSONObject) o);
    }

    /** Query an order by the client-side CTP OrderRef rather than exchange OrderSysID. */
    public synchronized Order queryOrderByRef(String orderRef) {
        if (StringUtils.isBlank(orderRef)) {
            return null;
        }
        List<Order> matches = queryOrder(null, null, null).stream()
            .filter(order -> Objects.equals(orderRef, order.getOrderRef()))
            .toList();
        if (matches.size() > 1) {
            throw new IllegalStateException("multiple broker orders share OrderRef " + orderRef
                + "; use exchange OrderSysID and contract identity instead");
        }
        return matches.isEmpty() ? null : matches.getFirst();
    }

    /**
     * 查询当前账户的成交信息,注意，只会返回当前交易日的
     *
     * @param localSymbol 合约 可以为空
     * @param from        时间-开始 可以为空
     * @param to          时间-结束 可以为空
     * @return 符合条件的成交信息
     */
    public synchronized List<Trade> queryTrade(String localSymbol, LocalDateTime from, LocalDateTime to) {
        String res = justDoCall(requireTdApiForQuery("query trade").qryTrade(symbol(localSymbol), TimeUtils.formatDate(from), TimeUtils.formatDate(to)));
        if (StringUtils.isBlank(res) || Constants.nullStr(res)) {
            return Lists.newArrayList();
        }
        Object o = JSON.parse(res);
        if (o instanceof JSONArray) {
            return ((JSONArray) o).stream().map(d -> new Trade((JSONObject) d)).toList();
        } else {
            return Lists.newArrayList(new Trade((JSONObject) o));
        }
    }


    /**
     * 查询当前账户的持仓信息
     *
     * @param localSymbol 合约，可以为空
     * @return 符合条件的持仓信息
     */
    public synchronized List<Position> queryPosition(String localSymbol) {
        String res = justDoCall(requireTdApiForQuery("query position").qryInvestorPosition(symbol(localSymbol)));
        if (StringUtils.isBlank(res) || Constants.nullStr(res)) {
            return Lists.newArrayList();
        }
        Object o = JSON.parse(res);
        if (o instanceof JSONArray) {
            return ((JSONArray) o).stream()
                    .map(d -> new Position((JSONObject) d))
                    .filter(p->p.getVolume()>0)
                    .toList();
        } else {
            return Lists.newArrayList(new Position((JSONObject) o));
        }
    }

    public synchronized List<PositionDetail> queryPositionDetail(String localSymbol) {
        String res = justDoCall(requireTdApiForQuery("query position detail").qryInvestorPositionDetail(symbol(localSymbol)));
        if (StringUtils.isBlank(res) || Constants.nullStr(res)) {
            return Lists.newArrayList();
        }
        Object o = JSON.parse(res);
        if (o instanceof JSONArray) {
            return ((JSONArray) o).stream()
                    .map(d -> new PositionDetail((JSONObject) d))
                    .filter(pd->pd.getVolume()>0)
                    .toList();
        } else {
            return Lists.newArrayList(new PositionDetail((JSONObject) o));
        }
    }

    public TdApi tdApi() {
        return this.tdApi;
    }

    public MdApi mdApi() {
        return this.mdApi;
    }


}
