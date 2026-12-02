package com.cyberquant.valiant.adapter;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import com.cyberquant.gallant.*;
import com.cyberquant.valiant.App;
import com.cyberquant.valiant.constants.Ctp;
import com.cyberquant.valiant.logging.AuditLog;
import com.cyberquant.valiant.logging.LogEvents;
import com.cyberquant.valiant.logging.LoggingContext;
import com.cyberquant.valiant.LifeCycle;
import com.cyberquant.valiant.tool.AccountHolder;
import com.cyberquant.valiant.tool.TimeoutCanceller;
import com.cyberquant.valiant.type.Contract;
import com.cyberquant.valiant.type.Direction;
import com.cyberquant.valiant.type.Offset;
import com.cyberquant.valiant.type.Account;
import com.cyberquant.valiant.type.Order;
import com.cyberquant.valiant.type.OrderHandle;
import com.cyberquant.valiant.type.Position;
import com.cyberquant.valiant.type.PositionDetail;
import com.cyberquant.valiant.type.Trade;
import com.cyberquant.valiant.utils.ContractUtils;
import com.cyberquant.valiant.utils.PostUtils;
import com.cyberquant.valiant.utils.RequestUtils;
import com.cyberquant.valiant.utils.SymbolUtils;
import com.google.common.util.concurrent.ThreadFactoryBuilder;
import lombok.SneakyThrows;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;

import java.util.ArrayDeque;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static com.cyberquant.valiant.utils.RequestUtils.*;


@Slf4j
public class TdApi implements LifeCycle {

    private static final int REGISTER_FRONT_REQ_ID = -1000;

    private static final long ORDER_CONTEXT_RETENTION_SECONDS = 60;

    private static final int ORDER_NOTIFICATION_QUEUE_CAPACITY = 100;

    private static final long ORDER_NOTIFICATION_SHUTDOWN_TIMEOUT_SECONDS = 5;

    private static final long ORDER_NOTIFICATION_FORCE_SHUTDOWN_TIMEOUT_SECONDS = 6;

    private static final int STRATEGY_EVENT_BUFFER_CAPACITY = 1_024;

    private static final int RECOVERY_QUEUE_CAPACITY = 4;

    private final App app;

    private final ThreadPoolExecutor orderNotificationExecutor;

    private final ThreadPoolExecutor recoveryExecutor;

    private CThostFtdcTraderApi api;
    private CtpTraderCallback spi;

    private volatile int frontId;

    private volatile int sessionId;

    private final ConcurrentMap<Integer, OrderContext> pendingOrders = new ConcurrentHashMap<>();

    /** Order ownership survives acknowledgement cleanup and is scoped to this TD session/trading day. */
    private final Set<String> ownedOrderRefs = ConcurrentHashMap.newKeySet();

    private final Set<String> ownedOrderSysIds = ConcurrentHashMap.newKeySet();

    private final AtomicBoolean recoveryScheduled = new AtomicBoolean();

    private final Set<String> deliveredTradeKeys = ConcurrentHashMap.newKeySet();

    private final Object strategyEventLock = new Object();

    private final ArrayDeque<StrategyEvent> pendingStrategyEvents = new ArrayDeque<>();

    private volatile TradingState tradingState = TradingState.CREATED;

    private volatile String tradingStateReason = "not initialized";

    private volatile boolean strategyDispatchReady;

    private volatile ReconciliationSnapshot reconciliationSnapshot = ReconciliationSnapshot.empty();

    private volatile String reconciledTradingDay;

    private final AtomicLong tradeEventSequence = new AtomicLong();

    private final AtomicInteger reconciliationPositionRequestId = new AtomicInteger();

    private volatile long reconciliationTradeCut;

    private final JSONObject connectInfo;

    public TdApi(App app) {
        this.app = app;
        this.connectInfo = app.config().getJSONObject("connectInfo");
        this.orderNotificationExecutor = createOrderNotificationExecutor();
        this.recoveryExecutor = createRecoveryExecutor();
    }

    private static String errorMsgOf(int res) {

        if (res == -1) {
            return "网络连接失败";
        } else if (res == -2) {
            return "未处理请求超过许可数";
        } else if (res == -3) {
            return "每秒发送请求数超过许可数";
        } else {
            return "未知错误";
        }
    }

    @SneakyThrows
    public void init() {

        //目前使用的ctp4j已经默认加载了动态链接库，但是必须要有种方法，能够强制替换这个库，使用对应的库
        Optional<String> tdLibPath = Optional.ofNullable(app.config().getJSONObject("connectInfo")).map(c -> c.getString("tdLibPath"));
        tdLibPath.ifPresent(System::load);

        Optional<String> dcLibPath = Optional.ofNullable(app.config().getJSONObject("connectInfo")).map(c -> c.getString("dcLibPath"));
        dcLibPath.ifPresent(System::load);

        api = CThostFtdcTraderApi.CreateFtdcTraderApi();
        transitionTo(TradingState.CONNECTING, "waiting for trading front");

        log.info("td address:{}", connectInfo.getString("tdAddress"));
        log.info("td api version:{}", CThostFtdcTraderApi.GetApiVersion());
        log.info("trading day:{}", api.GetTradingDay());

        CompletableFuture<Void> f = registerFront();
        spi = new CtpTraderCallback();
        api.RegisterSpi(spi);
        api.SubscribePrivateTopic(THOST_TE_RESUME_TYPE.THOST_TERT_QUICK);
        api.SubscribePublicTopic(THOST_TE_RESUME_TYPE.THOST_TERT_QUICK);

        api.Init();
        f.join();

        //素质三连
        establishSession(true);

        log.info("tdApi init success");

    }

    @Override
    public void destroy() {
        synchronized (strategyEventLock) {
            strategyDispatchReady = false;
            pendingStrategyEvents.clear();
        }
        transitionTo(TradingState.STOPPED, "trading API stopped");
        CThostFtdcTraderApi currentApi = api;
        api = null;
        spi = null;
        try {
            if (currentApi != null) {
                currentApi.Release();
            }
        } finally {
            pendingOrders.clear();
            ownedOrderRefs.clear();
            ownedOrderSysIds.clear();
            shutdownOrderNotificationExecutor();
            shutdownExecutor(recoveryExecutor, "trading recovery executor");
        }
        log.info("tdApi destroy success");
    }

    private void shutdownOrderNotificationExecutor() {
        orderNotificationExecutor.shutdown();
        try {
            if (!orderNotificationExecutor.awaitTermination(ORDER_NOTIFICATION_SHUTDOWN_TIMEOUT_SECONDS,
                TimeUnit.SECONDS)) {
                int droppedNotifications = orderNotificationExecutor.shutdownNow().size();
                log.error("order notification executor forced to stop, droppedNotifications={}", droppedNotifications);
                if (!orderNotificationExecutor.awaitTermination(ORDER_NOTIFICATION_FORCE_SHUTDOWN_TIMEOUT_SECONDS,
                    TimeUnit.SECONDS)) {
                    throw new IllegalStateException("order notification executor did not terminate");
                }
            }
        } catch (InterruptedException e) {
            orderNotificationExecutor.shutdownNow();
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted while stopping order notification executor", e);
        }
    }

    private static ThreadPoolExecutor createOrderNotificationExecutor() {
        ThreadFactory threadFactory = new ThreadFactoryBuilder().setNameFormat("order-notification-%d")
            .setDaemon(true).setUncaughtExceptionHandler((thread, throwable) ->
                log.error("order notification executor uncaught exception", throwable)).build();
        return new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(ORDER_NOTIFICATION_QUEUE_CAPACITY), threadFactory,
            new ThreadPoolExecutor.AbortPolicy());
    }

    private static ThreadPoolExecutor createRecoveryExecutor() {
        ThreadFactory threadFactory = new ThreadFactoryBuilder().setNameFormat("td-recovery-%d")
            .setDaemon(true).setUncaughtExceptionHandler((thread, throwable) ->
                log.error("trading recovery executor uncaught exception", throwable)).build();
        return new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(RECOVERY_QUEUE_CAPACITY), threadFactory, new ThreadPoolExecutor.AbortPolicy());
    }

    private static void shutdownExecutor(ThreadPoolExecutor executor, String name) {
        executor.shutdown();
        try {
            if (!executor.awaitTermination(ORDER_NOTIFICATION_SHUTDOWN_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                int dropped = executor.shutdownNow().size();
                log.error("{} forced to stop, droppedTasks={}", name, dropped);
            }
        } catch (InterruptedException e) {
            executor.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    boolean enqueueOrderFailureNotification(String localSymbol, Offset offset, Direction direction, int volume,
        String reason) {
        try {
            orderNotificationExecutor.execute(() -> PostUtils.orderRejected(localSymbol, offset, direction, volume,
                reason));
            return true;
        } catch (RejectedExecutionException e) {
            int queueDepth = orderNotificationExecutor.getQueue().size();
            log.error("order failure notification rejected, symbol={}, offset={}, direction={}, volume={}, "
                + "queueDepth={}", localSymbol, offset, direction, volume, queueDepth, e);
            return false;
        }
    }

    private void establishSession(boolean loadContracts) {
        transitionTo(TradingState.AUTHENTICATING, "authenticating trading session");
        justDo(authenticate());
        transitionTo(TradingState.LOGGING_IN, "logging in trading session");
        justDo(userLogin());
        LoggingContext.updateTradingDay(api.GetTradingDay());
        String currentTradingDay = api.GetTradingDay();
        if (!Objects.equals(reconciledTradingDay, currentTradingDay)) {
            deliveredTradeKeys.clear();
            pendingOrders.clear();
            ownedOrderRefs.clear();
            ownedOrderSysIds.clear();
            reconciledTradingDay = currentTradingDay;
        }
        justDo(settlementInfoConfirm());
        if (loadContracts) {
            loadContracts();
        }
        transitionTo(TradingState.RECONCILING, "reconciling broker state");
        ReconciliationSnapshot snapshot = queryReconciliationSnapshot();
        reconciliationSnapshot = snapshot;
        snapshot.trades().forEach(trade -> deliveredTradeKeys.add(tradeKey(trade)));
        applyReconciliationSnapshot(snapshot);
        transitionTo(TradingState.READY, "trading session reconciled");
    }

    private void loadContracts() {
        JSONArray instruments = JSON.parseArray(justDoCall(qryInstrument()));
        List<Contract> contracts = instruments == null ? List.of() : instruments.stream().map(item -> {
            JSONObject data = (JSONObject) JSON.toJSON(item);
            return new Contract(data);
        }).toList();
        contracts.forEach(contract -> {
            SymbolUtils.updateSymbolExchangeMapping(contract.getSymbol(), contract.getExchange().name());
            ContractUtils.put(contract);
        });
        contracts.forEach(contract -> app.strategyList().forEach(strategy -> strategy.onContract(contract)));
        log.info("contracts query success,total:{}", contracts.size());
    }

    private ReconciliationSnapshot queryReconciliationSnapshot() {
        Account account = parseOne(justDoCall(qryTradingAccount()), Account::new);
        pauseBetweenQueries();
        List<Order> orders = parseMany(justDoCall(qryOrder(null, null, null)), Order::new);
        pauseBetweenQueries();
        List<Trade> trades = parseMany(justDoCall(qryTrade(null, null, null)), Trade::new);
        pauseBetweenQueries();
        List<PositionDetail> details = parseMany(justDoCall(qryInvestorPositionDetail(null)), PositionDetail::new);
        pauseBetweenQueries();
        List<Position> positions = parseMany(justDoCall(qryReconciliationPosition()), Position::new);
        log.info("trading state reconciled, positions={}, details={}, orders={}, trades={}", positions.size(),
            details.size(), orders.size(), trades.size());
        return new ReconciliationSnapshot(account, positions, details, orders, trades);
    }

    private CompletableFuture<String> qryReconciliationPosition() {
        CThostFtdcQryInvestorPositionField request = new CThostFtdcQryInvestorPositionField();
        request.setBrokerID(connectInfo.getString("brokerId"));
        request.setInvestorID(connectInfo.getString("investorId"));
        int requestId = RequestUtils.nextId();
        reconciliationPositionRequestId.set(requestId);
        return call(currentRequestId -> api.ReqQryInvestorPosition(request, currentRequestId), requestId);
    }

    private static void pauseBetweenQueries() {
        try {
            Thread.sleep(500);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted while pacing CTP reconciliation queries", e);
        }
    }

    private static <T> T parseOne(String response, java.util.function.Function<JSONObject, T> mapper) {
        if (StringUtils.isBlank(response) || com.cyberquant.valiant.Constants.nullStr(response)) {
            return null;
        }
        return mapper.apply(JSON.parseObject(response));
    }

    private static <T> List<T> parseMany(String response, java.util.function.Function<JSONObject, T> mapper) {
        if (StringUtils.isBlank(response) || com.cyberquant.valiant.Constants.nullStr(response)) {
            return List.of();
        }
        Object parsed = JSON.parse(response);
        if (parsed instanceof JSONArray array) {
            return array.stream().map(item -> mapper.apply((JSONObject) item)).toList();
        }
        return List.of(mapper.apply((JSONObject) parsed));
    }

    private void applyReconciliationSnapshot(ReconciliationSnapshot snapshot) {
        AccountHolder holder = app.tool(AccountHolder.class);
        if (holder != null) {
            holder.reconcile(snapshot.account(), snapshot.positions(), snapshot.positionDetails());
        }
    }

    /** Enable strategy order/fill delivery after the market-data dispatcher and tools are ready. */
    public void activateStrategyDispatch() {
        synchronized (strategyEventLock) {
            if (tradingState != TradingState.READY || app.action() == null || app.action().mdApi() == null
                || !app.action().mdApi().isStrategyDispatchReady()) {
                return;
            }
            applyReconciliationSnapshot(reconciliationSnapshot);
            strategyDispatchReady = true;
            while (!pendingStrategyEvents.isEmpty()) {
                StrategyEvent event = pendingStrategyEvents.removeFirst();
                dispatchStrategyEvent(event.trade() != null && event.sequence() <= reconciliationTradeCut
                    ? event.withoutCacheUpdate() : event);
            }
        }
    }

    private void pauseStrategyDispatch() {
        synchronized (strategyEventLock) {
            strategyDispatchReady = false;
        }
    }

    public synchronized boolean isTradingReady() {
        return tradingState == TradingState.READY && strategyDispatchReady;
    }

    /**
     * Returns whether login, settlement confirmation and broker reconciliation have completed.
     * Read-only broker queries are valid at this point even though strategy callback dispatch and
     * order submission remain disabled until the rest of the application has initialized.
     */
    public synchronized boolean isSessionReady() {
        return tradingState == TradingState.READY;
    }

    public synchronized int executeWithTradingGuard(boolean open, String symbol,
        java.util.function.IntSupplier submitter) {
        if (!isTradingReady()) {
            throw new IllegalStateException("order submission is blocked: " + healthSnapshot());
        }
        return open ? app.executeWithMarketDataGuard(symbol, submitter) : submitter.getAsInt();
    }

    public TradingHealthSnapshot healthSnapshot() {
        return new TradingHealthSnapshot(tradingState, tradingState == TradingState.READY && strategyDispatchReady,
            strategyDispatchReady, tradingStateReason);
    }

    private synchronized void transitionTo(TradingState state, String reason) {
        tradingState = state;
        tradingStateReason = reason;
        log.info("trading state changed,state={},reason={}", state, reason);
    }

    public String getTradingDay() {
        CThostFtdcTraderApi currentApi = api;
        return currentApi == null ? null : currentApi.GetTradingDay();
    }

    public CompletableFuture<Void> registerFront() {
        CTPRequest register = requestId -> {
            String tdAddress = connectInfo.getString("tdAddress");
            String[] address = tdAddress.split(",");
            for (String addr : address) {
                api.RegisterFront(addr);
            }
            return 0;
        };
        return run(register, REGISTER_FRONT_REQ_ID);
    }

    public CompletableFuture<Void> authenticate() {
        CThostFtdcReqAuthenticateField req = new CThostFtdcReqAuthenticateField();
        req.setUserID(connectInfo.getString("userId"));
        req.setBrokerID(connectInfo.getString("brokerId"));
        req.setAuthCode(connectInfo.getString("authCode"));
        req.setAppID(connectInfo.getString("appId"));
        req.setUserProductInfo(connectInfo.getString("productInfo"));
        int requestId = RequestUtils.nextId();
        AuditLog.info(LogEvents.CTP_AUTH_REQUESTED, "ctpRequestId={}", requestId);
        return run(currentRequestId -> api.ReqAuthenticate(req, currentRequestId), requestId);
    }

    public CompletableFuture<Void> userLogin() {
        CThostFtdcReqUserLoginField req = new CThostFtdcReqUserLoginField();
        req.setUserID(connectInfo.getString("userId"));
        req.setBrokerID(connectInfo.getString("brokerId"));
        req.setPassword(connectInfo.getString("password"));
        int requestId = RequestUtils.nextId();
        AuditLog.info(LogEvents.CTP_LOGIN_REQUESTED, "ctpRequestId={}", requestId);
        return run(currentRequestId -> api.ReqUserLogin(req, currentRequestId), requestId);
    }

    public CompletableFuture<Void> userLogout() {
        CThostFtdcUserLogoutField req = new CThostFtdcUserLogoutField();
        req.setUserID(connectInfo.getString("userId"));
        req.setBrokerID(connectInfo.getString("brokerId"));
        return run(requestId -> api.ReqUserLogout(req, requestId), RequestUtils.nextId());
    }

    public CompletableFuture<Void> settlementInfoConfirm() {
        CThostFtdcSettlementInfoConfirmField req = new CThostFtdcSettlementInfoConfirmField();
        req.setBrokerID(connectInfo.getString("brokerId"));
        req.setInvestorID(connectInfo.getString("investorId"));
        return run(requestId -> api.ReqSettlementInfoConfirm(req, requestId), RequestUtils.nextId());
    }

    public CompletableFuture<String> orderInsert(String exchangeId, String instrumentID, boolean direction,
        double price, int volume, boolean open) {
        return submitOrderInternal(exchangeId, instrumentID, direction, price, volume, open).response();
    }

    public OrderHandle submitOrder(String exchangeId, String instrumentID, boolean direction, double price,
        int volume, boolean open) {
        return submitOrderInternal(exchangeId, instrumentID, direction, price, volume, open, null).handle();
    }

    public OrderHandle submitOrder(String exchangeId, String instrumentID, boolean direction, double price,
        int volume, boolean open, String reservedOrderRef) {
        return submitOrderInternal(exchangeId, instrumentID, direction, price, volume, open,
            reservedOrderRef).handle();
    }

    private SubmittedOrder submitOrderInternal(String exchangeId, String instrumentID, boolean direction,
        double price, int volume, boolean open) {
        return submitOrderInternal(exchangeId, instrumentID, direction, price, volume, open, null);
    }

    private SubmittedOrder submitOrderInternal(String exchangeId, String instrumentID, boolean direction,
        double price, int volume, boolean open, String reservedOrderRef) {


        CThostFtdcInputOrderField orderField = new CThostFtdcInputOrderField();

        orderField.setBrokerID(connectInfo.getString("brokerId"));
        orderField.setUserID(connectInfo.getString("userId"));
        orderField.setInvestorID(connectInfo.getString("investorId"));

        orderField.setExchangeID(exchangeId);
        orderField.setInstrumentID(instrumentID);

        orderField.setDirection(direction ? ctp4jConstants.THOST_FTDC_D_Buy : ctp4jConstants.THOST_FTDC_D_Sell);

        orderField.setLimitPrice(price);

        orderField.setVolumeTotalOriginal(volume);

        orderField.setCombOffsetFlag(open ? String.valueOf(ctp4jConstants.THOST_FTDC_OF_Open) : String.valueOf(ctp4jConstants.THOST_FTDC_OF_Close));

        orderField.setIsAutoSuspend(0);
        orderField.setUserForceClose(0);
        orderField.setIsSwapOrder(0);
        orderField.setStopPrice(0);

        orderField.setCombHedgeFlag(Character.toString(ctp4jConstants.THOST_FTDC_HF_Speculation));
        orderField.setOrderPriceType(ctp4jConstants.THOST_FTDC_OPT_LimitPrice);
        orderField.setTimeCondition(ctp4jConstants.THOST_FTDC_TC_GFD);
        orderField.setVolumeCondition(ctp4jConstants.THOST_FTDC_VC_AV);
        orderField.setContingentCondition(ctp4jConstants.THOST_FTDC_CC_Immediately);
        orderField.setForceCloseReason(ctp4jConstants.THOST_FTDC_FCC_NotForceClose);

        int reqId = reservedOrderRef == null ? RequestUtils.nextId() : parseReservedOrderRef(reservedOrderRef);
        String orderRef = String.valueOf(reqId);
        orderField.setOrderRef(orderRef);
        orderField.setRequestID(reqId);
        OrderContext orderContext = new OrderContext(orderRef, exchangeId, instrumentID,
            String.valueOf(orderField.getDirection()), orderField.getCombOffsetFlag());
        pendingOrders.put(reqId, orderContext);
        ownedOrderRefs.add(orderRef);
        CompletableFuture<String> res;
        try {
            res = call(requestId -> {
                if (open) {
                    return executeWithTradingGuard(true, instrumentID,
                        () -> api.ReqOrderInsert(orderField, requestId));
                }
                return executeWithTradingGuard(false, instrumentID,
                    () -> api.ReqOrderInsert(orderField, requestId));
            }, reqId);
        } catch (RuntimeException e) {
            pendingOrders.remove(reqId, orderContext);
            ownedOrderRefs.remove(orderRef);
            throw e;
        }
        res.whenComplete((result, throwable) -> scheduleOrderContextCleanup(reqId, orderContext));
        AuditLog.info(LogEvents.ORDER_SUBMIT_ACCEPTED,
            "ctpRequestId={} orderRef={} exchange={} symbol={} direction={} offset={} price={} volume={}", reqId,
            orderRef, exchangeId, instrumentID, direction ? "BUY" : "SELL", open ? "OPEN" : "CLOSE", price, volume);

        OrderHandle handle = new OrderHandle(orderRef, res.thenApply(ignored -> null));
        return new SubmittedOrder(handle, res);
    }

    private static int parseReservedOrderRef(String orderRef) {
        try {
            int value = Integer.parseInt(orderRef);
            if (value <= 0) {
                throw new IllegalArgumentException("reserved OrderRef must be positive");
            }
            return value;
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("reserved OrderRef must be numeric", e);
        }
    }

    private void scheduleOrderContextCleanup(int requestId, OrderContext orderContext) {
        CompletableFuture.delayedExecutor(ORDER_CONTEXT_RETENTION_SECONDS, TimeUnit.SECONDS)
                .execute(() -> pendingOrders.remove(requestId, orderContext));
    }

    public CompletableFuture<String> orderCancel(String orderSysId, String exchangeId, String instrumentId) {
        CThostFtdcInputOrderActionField req = new CThostFtdcInputOrderActionField();
        req.setBrokerID(connectInfo.getString("brokerId"));
        req.setInvestorID(connectInfo.getString("investorId"));
        req.setUserID(connectInfo.getString("userId"));
        req.setOrderSysID(orderSysId);
        req.setExchangeID(exchangeId);
        req.setInstrumentID(instrumentId);
        req.setActionFlag(ctp4jConstants.THOST_FTDC_AF_Delete);
        req.setOrderActionRef(RequestUtils.nextId());
        int requestId = RequestUtils.nextId();
        CompletableFuture<String> response = call(currentRequestId ->
            executeWithTradingGuard(false, instrumentId, () -> api.ReqOrderAction(req, currentRequestId)),
            requestId);
        AuditLog.info(LogEvents.ORDER_CANCEL_ACCEPTED,
            "ctpRequestId={} orderId={} exchange={} symbol={}", requestId, orderSysId, exchangeId, instrumentId);
        return response;
    }

    public CompletableFuture<String> qryExchange(String exchangeId) {
        CThostFtdcQryExchangeField req = new CThostFtdcQryExchangeField();
        req.setExchangeID(exchangeId);
        return call(requestId -> api.ReqQryExchange(req, requestId), RequestUtils.nextId());
    }

    public CompletableFuture<String> qryExchangeMarginRateAdjust(String instrumentId) {
        CThostFtdcQryExchangeMarginRateAdjustField req = new CThostFtdcQryExchangeMarginRateAdjustField();
        req.setBrokerID(connectInfo.getString("brokerId"));
        req.setInstrumentID(instrumentId);
        req.setHedgeFlag(ctp4jConstants.THOST_FTDC_HF_Speculation);
        return call(requestId -> api.ReqQryExchangeMarginRateAdjust(req, requestId), RequestUtils.nextId());
    }

    public CompletableFuture<String> qryExchangeMarginRate() {
        CThostFtdcQryExchangeMarginRateField req = new CThostFtdcQryExchangeMarginRateField();
        return call(requestId -> api.ReqQryExchangeMarginRate(req, requestId), RequestUtils.nextId());
    }

    public CompletableFuture<String> qryInstrument(String instrumentId) {
        CThostFtdcQryInstrumentField req = new CThostFtdcQryInstrumentField();
        req.setInstrumentID(instrumentId);
        return call(requestId -> api.ReqQryInstrument(req, requestId), RequestUtils.nextId());
    }

    public CompletableFuture<String> qryInstrument() {
        return call(requestId -> api.ReqQryInstrument(new CThostFtdcQryInstrumentField(), requestId), RequestUtils.nextId());
    }

    public CompletableFuture<String> qryInstrumentCommissionRate(String instrumentId) {
        CThostFtdcQryInstrumentCommissionRateField req = new CThostFtdcQryInstrumentCommissionRateField();
        req.setInstrumentID(instrumentId);
        return call(requestId -> api.ReqQryInstrumentCommissionRate(req, requestId), RequestUtils.nextId());
    }

    public CompletableFuture<String> qryInstrumentMarginRate(String instrumentId) {
        CThostFtdcQryInstrumentMarginRateField req = new CThostFtdcQryInstrumentMarginRateField();
        req.setInstrumentID(instrumentId);
        return call(requestId -> api.ReqQryInstrumentMarginRate(req, requestId), RequestUtils.nextId());
    }

    public CompletableFuture<String> qryInvestorPosition(String instrumentId) {
        CThostFtdcQryInvestorPositionField req = new CThostFtdcQryInvestorPositionField();
        req.setBrokerID(connectInfo.getString("brokerId"));
        req.setInvestorID(connectInfo.getString("investorId"));
        req.setInstrumentID(instrumentId);
        return call(requestId -> api.ReqQryInvestorPosition(req, requestId), RequestUtils.nextId());
    }

    public CompletableFuture<String> qryInvestorPositionDetail(String instrumentId) {
        CThostFtdcQryInvestorPositionDetailField req = new CThostFtdcQryInvestorPositionDetailField();
        req.setBrokerID(connectInfo.getString("brokerId"));
        req.setInvestorID(connectInfo.getString("investorId"));
        req.setInstrumentID(instrumentId);
        return call(requestId -> api.ReqQryInvestorPositionDetail(req, requestId), RequestUtils.nextId());
    }

    public CompletableFuture<String> qryOrder(String instrumentID, String insertTimeStart, String insertTimeEnd) {
        CThostFtdcQryOrderField req = new CThostFtdcQryOrderField();
        req.setInstrumentID(instrumentID);
        req.setInsertTimeStart(insertTimeStart);
        req.setInsertTimeEnd(insertTimeEnd);
        req.setBrokerID(connectInfo.getString("brokerId"));
        req.setInvestorID(connectInfo.getString("investorId"));
        return call(requestId -> api.ReqQryOrder(req, requestId), RequestUtils.nextId());
    }

    public CompletableFuture<String> qryOrder(String orderId) {
        CThostFtdcQryOrderField req = new CThostFtdcQryOrderField();
        req.setOrderSysID(orderId);
        req.setBrokerID(connectInfo.getString("brokerId"));
        req.setInvestorID(connectInfo.getString("investorId"));
        return call(requestId -> api.ReqQryOrder(req, requestId), RequestUtils.nextId());
    }

    /**
     * 血麻，这个接口返回一堆TEST，轻易不要用
     */
    public CompletableFuture<String> qryProduct() {
        return call(requestId -> api.ReqQryProduct(new CThostFtdcQryProductField(), requestId), RequestUtils.nextId());
    }

    public CompletableFuture<String> qrySettlementInfo(String tradingDay) {
        CThostFtdcQrySettlementInfoField req = new CThostFtdcQrySettlementInfoField();
        req.setTradingDay(tradingDay);
        req.setBrokerID(connectInfo.getString("brokerId"));
        req.setInvestorID(connectInfo.getString("investorId"));
        return call(requestId -> api.ReqQrySettlementInfo(req, requestId), RequestUtils.nextId());
    }

    public CompletableFuture<String> qryTrade(String instrumentID, String tradeTimeStart, String tradeTimeEnd) {
        CThostFtdcQryTradeField req = new CThostFtdcQryTradeField();
        req.setInstrumentID(instrumentID);
        req.setTradeTimeStart(tradeTimeStart);
        req.setTradeTimeEnd(tradeTimeEnd);
        req.setBrokerID(connectInfo.getString("brokerId"));
        req.setInvestorID(connectInfo.getString("investorId"));
        return call(requestId -> api.ReqQryTrade(req, requestId), RequestUtils.nextId());
    }

    public CompletableFuture<String> qryTradingAccount() {
        CThostFtdcQryTradingAccountField req = new CThostFtdcQryTradingAccountField();
        req.setBrokerID(connectInfo.getString("brokerId"));
        req.setInvestorID(connectInfo.getString("investorId"));
        req.setCurrencyID("CNY");
        return call(requestId -> api.ReqQryTradingAccount(req, requestId), RequestUtils.nextId());
    }

    private void scheduleRecovery() {
        pauseStrategyDispatch();
        if (!recoveryScheduled.compareAndSet(false, true)) {
            return;
        }
        try {
            recoveryExecutor.execute(() -> {
                try {
                    establishSession(false);
                    activateStrategyDispatch();
                    if (!isTradingReady()) {
                        throw new IllegalStateException("strategy dispatcher is unavailable after TD recovery");
                    }
                    log.info("trading session recovery success");
                } catch (Throwable throwable) {
                    if (tradingState != TradingState.DISCONNECTED && tradingState != TradingState.STOPPED) {
                        transitionTo(TradingState.ERROR, "trading session recovery failed: "
                            + throwable.getMessage());
                    }
                    log.error("trading session recovery failed; order submission remains blocked", throwable);
                } finally {
                    recoveryScheduled.set(false);
                }
            });
        } catch (RejectedExecutionException e) {
            recoveryScheduled.set(false);
            transitionTo(TradingState.ERROR, "trading recovery queue is full");
            log.error("trading recovery task rejected", e);
        }
    }

    private void publishStrategyEvent(StrategyEvent event) {
        synchronized (strategyEventLock) {
            if (!strategyDispatchReady) {
                if (pendingStrategyEvents.size() >= STRATEGY_EVENT_BUFFER_CAPACITY) {
                    transitionTo(TradingState.ERROR, "strategy trading-event buffer is full");
                    log.error("strategy trading-event buffer is full; order submission disabled");
                    return;
                }
                pendingStrategyEvents.addLast(event);
                return;
            }
            dispatchStrategyEvent(event);
        }
    }

    private void dispatchStrategyEvent(StrategyEvent event) {
        try {
            if (event.trade() != null) {
                AccountHolder holder = app.tool(AccountHolder.class);
                if (holder != null && event.applyToCache()) {
                    holder.applyTrade(event.trade());
                }
                app.action().mdApi().dispatch(event.trade());
            } else {
                app.action().mdApi().dispatch(event.order());
            }
        } catch (RuntimeException e) {
            strategyDispatchReady = false;
            transitionTo(TradingState.ERROR, "strategy trading-event dispatch failed: " + e.getMessage());
            log.error("strategy trading-event dispatch failed; order submission disabled", e);
        }
    }

    private boolean isOwnedOrderUpdate(CThostFtdcOrderField order) {
        String orderRef = normalizeIdentifier(order.getOrderRef());
        String orderSysId = normalizeIdentifier(order.getOrderSysID());
        boolean currentSessionOrder = orderRef != null && order.getFrontID() == frontId
            && order.getSessionID() == sessionId
            && ownedOrderRefs.contains(orderRef);
        if (currentSessionOrder && orderSysId != null) {
            ownedOrderSysIds.add(orderSysId);
        }
        return currentSessionOrder || orderSysId != null && ownedOrderSysIds.contains(orderSysId);
    }

    private boolean isOwnedTrade(CThostFtdcTradeField trade) {
        String orderSysId = normalizeIdentifier(trade.getOrderSysID());
        if (orderSysId != null && ownedOrderSysIds.contains(orderSysId)) {
            return true;
        }
        String orderRef = normalizeIdentifier(trade.getOrderRef());
        if (orderRef == null) {
            return false;
        }
        try {
            OrderContext context = pendingOrders.get(Integer.parseInt(orderRef));
            boolean owned = context != null && context.matches(trade);
            if (owned && orderSysId != null) {
                ownedOrderSysIds.add(orderSysId);
            }
            return owned;
        } catch (NumberFormatException ignored) {
            return false;
        }
    }

    private static String normalizeIdentifier(String value) {
        return StringUtils.isBlank(value) ? null : value.trim();
    }

    private static String tradeKey(Trade trade) {
        return String.valueOf(trade.getExchange()) + ':' + trade.getTradeId();
    }

    private class CtpTraderCallback extends CThostFtdcTraderSpi {

        @Override
        public void OnHeartBeatWarning(int nTimeLapse) {
            LoggingContext.activateBase();
            log.debug("event={} callback=OnHeartBeatWarning elapsedSeconds={}", LogEvents.CTP_CALLBACK, nTimeLapse);
        }


        @Override
        public void OnFrontConnected() {
            LoggingContext.activateBase();
            log.debug("event={} callback=OnFrontConnected", LogEvents.CTP_CALLBACK);
            if (!handleResponseIfPending("", null, REGISTER_FRONT_REQ_ID, true)) {
                transitionTo(TradingState.CONNECTING, "trading front reconnected");
                scheduleRecovery();
            }
        }

        @Override
        public void OnRspAuthenticate(CThostFtdcRspAuthenticateField pRspAuthenticateField, CThostFtdcRspInfoField pRspInfo, int nRequestID, boolean bIsLast) {
            logCallback("OnRspAuthenticate", nRequestID, bIsLast);
            handleResponse(pRspAuthenticateField, pRspInfo, nRequestID, bIsLast);
        }

        @Override
        public void OnRspUserLogin(CThostFtdcRspUserLoginField pRspUserLogin, CThostFtdcRspInfoField pRspInfo, int nRequestID, boolean bIsLast) {
            logCallback("OnRspUserLogin", nRequestID, bIsLast);
            if (pRspUserLogin != null && (pRspInfo == null || pRspInfo.getErrorID() == 0)) {
                frontId = pRspUserLogin.getFrontID();
                sessionId = pRspUserLogin.getSessionID();
                advanceOrderRef(pRspUserLogin.getMaxOrderRef());
                AuditLog.info(LogEvents.CTP_LOGIN_SUCCEEDED, "ctpRequestId={}", nRequestID);
            }
            handleResponse(pRspUserLogin, pRspInfo, nRequestID, bIsLast);
        }

        @Override
        public void OnRspUserLogout(CThostFtdcUserLogoutField pUserLogout, CThostFtdcRspInfoField pRspInfo, int nRequestID, boolean bIsLast) {
            logCallback("OnRspUserLogout", nRequestID, bIsLast);
            handleResponse(pUserLogout, pRspInfo, nRequestID, bIsLast);
        }

        @Override
        public void OnRspSettlementInfoConfirm(CThostFtdcSettlementInfoConfirmField pSettlementInfoConfirm, CThostFtdcRspInfoField pRspInfo, int nRequestID, boolean bIsLast) {
            logCallback("OnRspSettlementInfoConfirm", nRequestID, bIsLast);
            handleResponse(pSettlementInfoConfirm, pRspInfo, nRequestID, bIsLast);
        }

        /**
         * 假设某个投资者通过ctp api 开了两个session，其通过session1下单，如果报单被CTP拒了，
         * 那么session1会受到OnRspOrderInsert和onErrorRspOrderInsert,session2也会收到OnErrRtnOrderInsert
         * 必须注意！！！！原文档说：报单录入请求响应，当执行ReqOrderInsert后有字段填写不对之类的CTP报错则通过此接口返回
         * 所以并非发了报单请求，就会有这个响应
         */
        @Override
        public void OnRspOrderInsert(CThostFtdcInputOrderField pInputOrder, CThostFtdcRspInfoField pRspInfo, int nRequestID, boolean bIsLast) {
            logCallback("OnRspOrderInsert", nRequestID, bIsLast);
            if (pInputOrder != null) {
                completeOrderRequest(pInputOrder.getOrderRef(), nRequestID, pInputOrder, pRspInfo);
            }
        }

        @Override
        public void OnErrRtnOrderInsert(CThostFtdcInputOrderField pInputOrder, CThostFtdcRspInfoField pRspInfo) {
            logErrorCallback("OnErrRtnOrderInsert", pRspInfo);
            OrderContext orderContext = null;
            if (pInputOrder != null) {
                orderContext = completeOrderRequest(pInputOrder.getOrderRef(), pInputOrder.getRequestID(),
                        pInputOrder, pRspInfo);
            }
            if (orderContext != null && pRspInfo != null && pRspInfo.getErrorMsg() != null
                    && orderContext.markFailureNotified()) {
                String localSymbol = SymbolUtils.localSymbol(pInputOrder.getInstrumentID(), pInputOrder.getExchangeID());
                Direction direction = Objects.equals(String.valueOf(pInputOrder.getDirection()),
                    Ctp.THOST_FTDC_D_Buy) ? Direction.BUY : Direction.SELL;
                int volume = pInputOrder.getVolumeTotalOriginal();
                Offset offset = Objects.equals(pInputOrder.getCombOffsetFlag(), Ctp.THOST_FTDC_OF_Open)
                    ? Offset.OPEN : Offset.CLOSE;
                enqueueOrderFailureNotification(localSymbol, offset, direction, volume, pRspInfo.getErrorMsg());
            }
        }

        @Override
        public void OnRtnOrder(CThostFtdcOrderField pOrder) {
            LoggingContext.activateBase();
            if (pOrder == null) {
                transitionTo(TradingState.ERROR, "received null order update");
                return;
            }
            boolean owned = isOwnedOrderUpdate(pOrder);
            log.debug("event={} callback=OnRtnOrder orderRef={} status={}", LogEvents.CTP_CALLBACK,
                pOrder.getOrderRef(), pOrder.getStatusMsg());
            if (owned && pOrder.getFrontID() == frontId && pOrder.getSessionID() == sessionId) {
                completeOrderRequest(pOrder.getOrderRef(), pOrder, null);
            }
            //监控此订单,超时自动取消
            Order order = new Order((JSONObject) JSON.toJSON(pOrder));
            order.setLocal(owned);
            if (order.getSymbol() == null || order.getExchange() == null || order.getDirection() == null
                || order.getOffset() == null || order.getStatus() == null) {
                if (owned) {
                    transitionTo(TradingState.ERROR, "invalid owned order update received");
                    log.error("invalid owned order update; order submission disabled,orderRef={},symbol={},"
                            + "exchange={},status={}", pOrder.getOrderRef(), pOrder.getInstrumentID(),
                        pOrder.getExchangeID(), pOrder.getOrderStatus());
                } else {
                    log.warn("ignore invalid external order update,orderRef={},symbol={},exchange={},status={}",
                        pOrder.getOrderRef(), pOrder.getInstrumentID(), pOrder.getExchangeID(),
                        pOrder.getOrderStatus());
                }
                return;
            }
            if (owned) {
                TimeoutCanceller timeoutCanceller = App.instance().toolList().stream()
                    .filter(t -> t instanceof TimeoutCanceller).map(t -> (TimeoutCanceller) t)
                    .findFirst().orElse(null);
                if (timeoutCanceller != null) {
                    timeoutCanceller.watch(JSON.toJSONString(pOrder));
                }
            }
            publishStrategyEvent(StrategyEvent.order(order));
        }

        @Override
        public void OnRspOrderAction(CThostFtdcInputOrderActionField pInputOrderAction, CThostFtdcRspInfoField pRspInfo, int nRequestID, boolean bIsLast) {
            logCallback("OnRspOrderAction", nRequestID, bIsLast);
            handleResponse(pInputOrderAction, pRspInfo, nRequestID, bIsLast);
        }

        @Override
        public void OnRspQryExchange(CThostFtdcExchangeField pExchange, CThostFtdcRspInfoField pRspInfo, int nRequestID, boolean bIsLast) {
            logCallback("OnRspQryExchange", nRequestID, bIsLast);
            handleResponse(pExchange, pRspInfo, nRequestID, bIsLast);
        }

        @Override
        public void OnRspQryExchangeMarginRate(CThostFtdcExchangeMarginRateField pExchangeMarginRate, CThostFtdcRspInfoField pRspInfo, int nRequestID, boolean bIsLast) {
            logCallback("OnRspQryExchangeMarginRate", nRequestID, bIsLast);
            handleResponse(pExchangeMarginRate, pRspInfo, nRequestID, bIsLast);
        }

        @Override
        public void OnRspQryExchangeMarginRateAdjust(CThostFtdcExchangeMarginRateAdjustField pExchangeMarginRateAdjust, CThostFtdcRspInfoField pRspInfo, int nRequestID, boolean bIsLast) {
            logCallback("OnRspQryExchangeMarginRateAdjust", nRequestID, bIsLast);
            handleResponse(pExchangeMarginRateAdjust, pRspInfo, nRequestID, bIsLast);
        }

        @Override
        public void OnRspQryInstrument(CThostFtdcInstrumentField pInstrument, CThostFtdcRspInfoField pRspInfo, int nRequestID, boolean bIsLast) {
            logCallback("OnRspQryInstrument", nRequestID, bIsLast);
            handleResponse(pInstrument, pRspInfo, nRequestID, bIsLast);
        }

        @Override
        public void OnRspQryInstrumentMarginRate(CThostFtdcInstrumentMarginRateField pInstrumentMarginRate, CThostFtdcRspInfoField pRspInfo, int nRequestID, boolean bIsLast) {
            logCallback("OnRspQryInstrumentMarginRate", nRequestID, bIsLast);
            handleResponse(pInstrumentMarginRate, pRspInfo, nRequestID, bIsLast);
        }

        @Override
        public void OnRspQryInstrumentCommissionRate(CThostFtdcInstrumentCommissionRateField pInstrumentCommissionRate, CThostFtdcRspInfoField pRspInfo, int nRequestID, boolean bIsLast) {
            logCallback("OnRspQryInstrumentCommissionRate", nRequestID, bIsLast);
            handleResponse(pInstrumentCommissionRate, pRspInfo, nRequestID, bIsLast);
        }

        @Override
        public void OnRspQryInvestorPosition(CThostFtdcInvestorPositionField pInvestorPosition, CThostFtdcRspInfoField pRspInfo, int nRequestID, boolean bIsLast) {
            logCallback("OnRspQryInvestorPosition", nRequestID, bIsLast);
            if (bIsLast && reconciliationPositionRequestId.compareAndSet(nRequestID, 0)) {
                reconciliationTradeCut = tradeEventSequence.get();
            }
            handleResponse(pInvestorPosition, pRspInfo, nRequestID, bIsLast);
        }

        @Override
        public void OnRspQryInvestorPositionDetail(CThostFtdcInvestorPositionDetailField pInvestorPositionDetail, CThostFtdcRspInfoField pRspInfo, int nRequestID, boolean bIsLast) {
            logCallback("OnRspQryInvestorPositionDetail", nRequestID, bIsLast);
            handleResponse(pInvestorPositionDetail, pRspInfo, nRequestID, bIsLast);
        }

        @Override
        public void OnRspQryOrder(CThostFtdcOrderField pOrder, CThostFtdcRspInfoField pRspInfo, int nRequestID, boolean bIsLast) {
            logCallback("OnRspQryOrder", nRequestID, bIsLast);
            handleResponse(pOrder, pRspInfo, nRequestID, bIsLast);
        }

        @Override
        public void OnRspQryProduct(CThostFtdcProductField pProduct, CThostFtdcRspInfoField pRspInfo, int nRequestID, boolean bIsLast) {
            logCallback("OnRspQryProduct", nRequestID, bIsLast);
            handleResponse(pProduct, pRspInfo, nRequestID, bIsLast);
        }

        @Override
        public void OnRspQrySettlementInfo(CThostFtdcSettlementInfoField pSettlementInfo, CThostFtdcRspInfoField pRspInfo, int nRequestID, boolean bIsLast) {
            logCallback("OnRspQrySettlementInfo", nRequestID, bIsLast);
            handleResponse(pSettlementInfo, pRspInfo, nRequestID, bIsLast);
        }

        @Override
        public void OnRspQryTrade(CThostFtdcTradeField pTrade, CThostFtdcRspInfoField pRspInfo, int nRequestID, boolean bIsLast) {
            logCallback("OnRspQryTrade", nRequestID, bIsLast);
            handleResponse(pTrade, pRspInfo, nRequestID, bIsLast);
        }

        @Override
        public void OnFrontDisconnected(int nReason) {
            LoggingContext.activateBase();
            pauseStrategyDispatch();
            transitionTo(TradingState.DISCONNECTED, "trading front disconnected: " + nReason);
            log.warn("event={} callback=OnFrontDisconnected reason={}", LogEvents.CTP_CALLBACK, nReason);
            PostUtils.tradingDisconnected("CTP 回调原因码 " + nReason);
        }

        @Override
        public void OnRspQryTradingAccount(CThostFtdcTradingAccountField pTradingAccount, CThostFtdcRspInfoField pRspInfo, int nRequestID, boolean bIsLast) {
            logCallback("OnRspQryTradingAccount", nRequestID, bIsLast);
            handleResponse(pTradingAccount, pRspInfo, nRequestID, bIsLast);
        }

        @Override
        public void OnErrRtnBankToFutureByFuture(CThostFtdcReqTransferField pReqTransfer, CThostFtdcRspInfoField pRspInfo) {
            logErrorCallback("OnErrRtnBankToFutureByFuture", pRspInfo);
        }

        @Override
        public void OnErrRtnBatchOrderAction(CThostFtdcBatchOrderActionField pBatchOrderAction, CThostFtdcRspInfoField pRspInfo) {
            logErrorCallback("OnErrRtnBatchOrderAction", pRspInfo);
        }

        @Override
        public void OnErrRtnCancelOffsetSetting(CThostFtdcCancelOffsetSettingField pCancelOffsetSetting, CThostFtdcRspInfoField pRspInfo) {
            logErrorCallback("OnErrRtnCancelOffsetSetting", pRspInfo);
        }

        @Override
        public void OnErrRtnCombActionInsert(CThostFtdcInputCombActionField pInputCombAction, CThostFtdcRspInfoField pRspInfo) {
            logErrorCallback("OnErrRtnCombActionInsert", pRspInfo);
        }

        @Override
        public void OnErrRtnExecOrderAction(CThostFtdcExecOrderActionField pExecOrderAction, CThostFtdcRspInfoField pRspInfo) {
            logErrorCallback("OnErrRtnExecOrderAction", pRspInfo);
        }

        @Override
        public void OnErrRtnExecOrderInsert(CThostFtdcInputExecOrderField pInputExecOrder, CThostFtdcRspInfoField pRspInfo) {
            logErrorCallback("OnErrRtnExecOrderInsert", pRspInfo);
        }

        @Override
        public void OnErrRtnForQuoteInsert(CThostFtdcInputForQuoteField pInputForQuote, CThostFtdcRspInfoField pRspInfo) {
            logErrorCallback("OnErrRtnForQuoteInsert", pRspInfo);
        }

        @Override
        public void OnErrRtnFutureToBankByFuture(CThostFtdcReqTransferField pReqTransfer, CThostFtdcRspInfoField pRspInfo) {
            logErrorCallback("OnErrRtnFutureToBankByFuture", pRspInfo);
        }

        @Override
        public void OnErrRtnOffsetSetting(CThostFtdcInputOffsetSettingField pInputOffsetSetting, CThostFtdcRspInfoField pRspInfo) {
            logErrorCallback("OnErrRtnOffsetSetting", pRspInfo);
        }

        @Override
        public void OnErrRtnOptionSelfCloseAction(CThostFtdcOptionSelfCloseActionField pOptionSelfCloseAction, CThostFtdcRspInfoField pRspInfo) {
            logErrorCallback("OnErrRtnOptionSelfCloseAction", pRspInfo);
        }

        @Override
        public void OnErrRtnOptionSelfCloseInsert(CThostFtdcInputOptionSelfCloseField pInputOptionSelfClose, CThostFtdcRspInfoField pRspInfo) {
            logErrorCallback("OnErrRtnOptionSelfCloseInsert", pRspInfo);
        }

        @Override
        public void OnErrRtnQueryBankBalanceByFuture(CThostFtdcReqQueryAccountField pReqQueryAccount, CThostFtdcRspInfoField pRspInfo) {
            logErrorCallback("OnErrRtnQueryBankBalanceByFuture", pRspInfo);
        }

        @Override
        public void OnErrRtnOrderAction(CThostFtdcOrderActionField pOrderAction, CThostFtdcRspInfoField pRspInfo) {
            logErrorCallback("OnErrRtnOrderAction", pRspInfo);
            if (pOrderAction != null) {
                handleResponseIfPending(pOrderAction, pRspInfo, pOrderAction.getRequestID(), true);
            }
        }

        @Override
        public void OnErrRtnQuoteAction(CThostFtdcQuoteActionField pQuoteAction, CThostFtdcRspInfoField pRspInfo) {
            logErrorCallback("OnErrRtnQuoteAction", pRspInfo);
        }

        @Override
        public void OnErrRtnQuoteInsert(CThostFtdcInputQuoteField pInputQuote, CThostFtdcRspInfoField pRspInfo) {
            logErrorCallback("OnErrRtnQuoteInsert", pRspInfo);
        }

        @Override
        public void OnErrRtnRepealFutureToBankByFutureManual(CThostFtdcReqRepealField pReqRepeal, CThostFtdcRspInfoField pRspInfo) {
            logErrorCallback("OnErrRtnRepealFutureToBankByFutureManual", pRspInfo);
        }

        @Override
        public void OnErrRtnRepealBankToFutureByFutureManual(CThostFtdcReqRepealField pReqRepeal, CThostFtdcRspInfoField pRspInfo) {
            logErrorCallback("OnErrRtnRepealBankToFutureByFutureManual", pRspInfo);
        }

        @Override
        public void OnRspError(CThostFtdcRspInfoField pRspInfo, int nRequestID, boolean bIsLast) {
            logErrorCallback("OnRspError", pRspInfo);
            handleResponseIfPending(null, pRspInfo, nRequestID, bIsLast);
        }

        @Override
        public void OnRtnExecOrder(CThostFtdcExecOrderField pExecOrder) {
            LoggingContext.activateBase();
            log.debug("event={} callback=OnRtnExecOrder", LogEvents.CTP_CALLBACK);

        }

        @Override
        public void OnRtnTrade(CThostFtdcTradeField pTrade) {
            LoggingContext.activateBase();
            if (pTrade == null) {
                transitionTo(TradingState.ERROR, "received null trade update");
                return;
            }
            boolean owned = isOwnedTrade(pTrade);
            Trade trade = new Trade((JSONObject) JSON.toJSON(pTrade));
            trade.setLocal(owned);
            if (StringUtils.isBlank(trade.getTradeId()) || trade.getSymbol() == null || trade.getExchange() == null
                || trade.getDirection() == null || trade.getOffset() == null || trade.getVolume() <= 0) {
                if (owned) {
                    transitionTo(TradingState.ERROR, "invalid owned trade update received");
                    log.error("invalid owned trade update; order submission disabled,orderRef={},orderId={},"
                            + "symbol={}", pTrade.getOrderRef(), pTrade.getOrderSysID(), pTrade.getInstrumentID());
                } else {
                    log.warn("ignore invalid external trade update,orderRef={},orderId={},symbol={}",
                        pTrade.getOrderRef(), pTrade.getOrderSysID(), pTrade.getInstrumentID());
                }
                return;
            }
            String key = tradeKey(trade);
            if (deliveredTradeKeys.add(key)) {
                log.debug("event={} callback=OnRtnTrade tradeId={} orderRef={}", LogEvents.CTP_CALLBACK,
                    trade.getTradeId(), trade.getOrderRef());
                PostUtils.trade(trade);
                publishStrategyEvent(StrategyEvent.trade(trade, tradeEventSequence.incrementAndGet()));
            } else {
                log.debug("ignore duplicate trade callback,tradeKey={}", key);
            }
        }

        private void logCallback(String callback, int requestId, boolean isLast) {
            LoggingContext.activateBase();
            if (isLast) {
                log.debug("event={} callback={} ctpRequestId={} last=true", LogEvents.CTP_CALLBACK, callback,
                    requestId);
            }
        }

        private void logErrorCallback(String callback, CThostFtdcRspInfoField responseInfo) {
            LoggingContext.activateBase();
            int errorId = responseInfo == null ? -1 : responseInfo.getErrorID();
            String errorMsg = responseInfo == null ? null : responseInfo.getErrorMsg();
            log.error("event={} callback={} errorId={} errorMsg={}", LogEvents.CTP_CALLBACK_ERROR, callback,
                errorId, errorMsg);
        }

        private OrderContext completeOrderRequest(String orderRef, Object data, CThostFtdcRspInfoField responseInfo) {
            if (StringUtils.isBlank(orderRef)) {
                return null;
            }
            try {
                int requestId = Integer.parseInt(orderRef.trim());
                OrderContext orderContext = pendingOrders.get(requestId);
                if (orderContext == null || !Objects.equals(orderContext.orderRef(), orderRef)) {
                    log.debug("ignore order callback not owned by current session,orderRef:{}", orderRef);
                    return null;
                }
                handleResponseIfPending(data, responseInfo, requestId, true);
                return orderContext;
            } catch (NumberFormatException e) {
                log.debug("ignore non-numeric orderRef:{}", orderRef);
                return null;
            }
        }

        private OrderContext completeOrderRequest(String orderRef, int requestId, Object data,
            CThostFtdcRspInfoField responseInfo) {
            if (!Objects.equals(orderRef, String.valueOf(requestId))) {
                log.warn("ignore order callback with mismatched orderRef:{} and requestId:{}", orderRef, requestId);
                return null;
            }
            return completeOrderRequest(orderRef, data, responseInfo);
        }

        private void advanceOrderRef(String maxOrderRef) {
            if (StringUtils.isBlank(maxOrderRef)) {
                return;
            }
            try {
                RequestUtils.advanceRequestId(Integer.parseInt(maxOrderRef.trim()));
            } catch (NumberFormatException e) {
                log.warn("ignore non-numeric maxOrderRef:{}", maxOrderRef);
            }
        }
    }

    private static final class OrderContext {

        private final String orderRef;

        private final String exchangeId;

        private final String instrumentId;

        private final String direction;

        private final String offset;

        private final AtomicBoolean failureNotified = new AtomicBoolean();

        private OrderContext(String orderRef) {
            this(orderRef, null, null, null, null);
        }

        private OrderContext(String orderRef, String exchangeId, String instrumentId, String direction,
            String offset) {
            this.orderRef = orderRef;
            this.exchangeId = exchangeId;
            this.instrumentId = instrumentId;
            this.direction = direction;
            this.offset = offset;
        }

        private String orderRef() {
            return orderRef;
        }

        private boolean markFailureNotified() {
            return failureNotified.compareAndSet(false, true);
        }

        private boolean matches(CThostFtdcTradeField trade) {
            return Objects.equals(exchangeId, trade.getExchangeID())
                && Objects.equals(instrumentId, trade.getInstrumentID())
                && Objects.equals(direction, String.valueOf(trade.getDirection()))
                && Objects.equals(offset, String.valueOf(trade.getOffsetFlag()));
        }
    }

    public enum TradingState {
        CREATED,
        CONNECTING,
        AUTHENTICATING,
        LOGGING_IN,
        RECONCILING,
        READY,
        DISCONNECTED,
        ERROR,
        STOPPED
    }

    public record TradingHealthSnapshot(TradingState state, boolean ready, boolean strategyDispatchReady,
                                        String reason) {
    }

    private record SubmittedOrder(OrderHandle handle, CompletableFuture<String> response) {
    }

    private record StrategyEvent(Order order, Trade trade, boolean applyToCache, long sequence) {

        private static StrategyEvent order(Order order) {
            return new StrategyEvent(Order.copyOf(order), null, false, 0L);
        }

        private static StrategyEvent trade(Trade trade, long sequence) {
            return new StrategyEvent(null, Trade.copyOf(trade), true, sequence);
        }

        private StrategyEvent withoutCacheUpdate() {
            return new StrategyEvent(order, trade, false, sequence);
        }
    }

    private record ReconciliationSnapshot(Account account, List<Position> positions,
                                          List<PositionDetail> positionDetails, List<Order> orders,
                                          List<Trade> trades) {

        private ReconciliationSnapshot {
            positions = positions == null ? List.of() : List.copyOf(positions);
            positionDetails = positionDetails == null ? List.of() : List.copyOf(positionDetails);
            orders = orders == null ? List.of() : List.copyOf(orders);
            trades = trades == null ? List.of() : List.copyOf(trades);
        }

        private static ReconciliationSnapshot empty() {
            return new ReconciliationSnapshot(null, List.of(), List.of(), List.of(), List.of());
        }
    }
}
