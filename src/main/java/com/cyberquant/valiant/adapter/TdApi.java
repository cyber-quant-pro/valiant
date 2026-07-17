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
import com.cyberquant.valiant.utils.ContractUtils;
import com.cyberquant.valiant.utils.PostUtils;
import com.cyberquant.valiant.utils.RequestUtils;
import com.cyberquant.valiant.utils.SymbolUtils;
import com.google.common.util.concurrent.ThreadFactoryBuilder;
import lombok.SneakyThrows;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;

import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static com.cyberquant.valiant.utils.RequestUtils.*;


@Slf4j
public class TdApi implements LifeCycle {

    private static final int REGISTER_FRONT_REQ_ID = -1000;

    private static final long ORDER_CONTEXT_RETENTION_SECONDS = 60;

    private static final int ORDER_NOTIFICATION_QUEUE_CAPACITY = 100;

    private static final long ORDER_NOTIFICATION_SHUTDOWN_TIMEOUT_SECONDS = 5;

    private static final long ORDER_NOTIFICATION_FORCE_SHUTDOWN_TIMEOUT_SECONDS = 6;

    private final App app;

    private final ThreadPoolExecutor orderNotificationExecutor;

    private CThostFtdcTraderApi api;
    private CtpTraderCallback spi;

    private volatile int frontId;

    private volatile int sessionId;

    private final ConcurrentMap<Integer, OrderContext> pendingOrders = new ConcurrentHashMap<>();

    private final JSONObject connectInfo;

    public TdApi(App app) {
        this.app = app;
        this.connectInfo = app.config().getJSONObject("connectInfo");
        this.orderNotificationExecutor = createOrderNotificationExecutor();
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
        justDo(authenticate());
        log.info("authenticate success");

        justDo(userLogin());
        LoggingContext.updateTradingDay(api.GetTradingDay());
        log.info("user login success");

        justDo(settlementInfoConfirm());
        log.info("settlementInfo confirm success");

        JSONArray instruments = JSON.parseArray(qryInstrument().get());
        log.info("contracts query success,total:{}", instruments.size());


        List<Contract> contracts = instruments.stream().map(i -> {
            JSONObject data = (JSONObject) JSON.toJSON(i);
            return new Contract(data);
        }).toList();

        contracts.forEach(c-> {
            SymbolUtils.updateSymbolExchangeMapping(c.getSymbol(),c.getExchange().name());
            ContractUtils.put(c);
        });
        contracts.forEach(c -> this.app.strategyList().forEach(s -> s.onContract(c)));
        log.info("dispatch contracts success");

        log.info("tdApi init success");

    }

    @Override
    public void destroy() {
        CThostFtdcTraderApi currentApi = api;
        api = null;
        spi = null;
        try {
            if (currentApi != null) {
                currentApi.Release();
            }
        } finally {
            pendingOrders.clear();
            shutdownOrderNotificationExecutor();
        }
        log.info("tdApi destroy success");
    }

    private void shutdownOrderNotificationExecutor() {
        orderNotificationExecutor.shutdown();
        try {
            if (!orderNotificationExecutor.awaitTermination(ORDER_NOTIFICATION_SHUTDOWN_TIMEOUT_SECONDS,
                TimeUnit.SECONDS)) {
                int droppedNotifications = orderNotificationExecutor.shutdownNow().size();
                log.warn("order notification executor forced to stop, droppedNotifications={}", droppedNotifications);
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

    boolean enqueueOrderFailureNotification(String localSymbol, Offset offset, Direction direction, int volume,
        String reason) {
        try {
            orderNotificationExecutor.execute(() -> PostUtils.orderFail(localSymbol, offset, direction, volume,
                reason));
            return true;
        } catch (RejectedExecutionException e) {
            int queueDepth = orderNotificationExecutor.getQueue().size();
            log.error("order failure notification rejected, symbol={}, offset={}, direction={}, volume={}, "
                + "queueDepth={}", localSymbol, offset, direction, volume, queueDepth, e);
            return false;
        }
    }

    public String getTradingDay() {
        return api.GetTradingDay();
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

    public CompletableFuture<String> orderInsert(String exchangeId, String instrumentID, boolean direction, double price, int volume,boolean open) {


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

        int reqId = RequestUtils.nextId();
        String orderRef = String.valueOf(reqId);
        orderField.setOrderRef(orderRef);
        orderField.setRequestID(reqId);
        OrderContext orderContext = new OrderContext(orderRef);
        pendingOrders.put(reqId, orderContext);
        CompletableFuture<String> res;
        try {
            res = call(requestId -> {
                if (open) {
                    return app.executeWithMarketDataGuard(instrumentID,
                        () -> api.ReqOrderInsert(orderField, requestId));
                }
                return api.ReqOrderInsert(orderField, requestId);
            }, reqId);
        } catch (RuntimeException e) {
            pendingOrders.remove(reqId, orderContext);
            throw e;
        }
        res.whenComplete((result, throwable) -> scheduleOrderContextCleanup(reqId, orderContext));
        AuditLog.info(LogEvents.ORDER_SUBMIT_ACCEPTED,
            "ctpRequestId={} orderRef={} exchange={} symbol={} direction={} offset={} price={} volume={}", reqId,
            orderRef, exchangeId, instrumentID, direction ? "BUY" : "SELL", open ? "OPEN" : "CLOSE", price, volume);

        AccountHolder accountHolder = App.instance().tool(AccountHolder.class);
        if (accountHolder != null) {
            accountHolder.watch(exchangeId, instrumentID, direction, price, volume, open);
        }
        return res;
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
        CompletableFuture<String> response = call(currentRequestId -> api.ReqOrderAction(req, currentRequestId),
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
            handleResponse("", null, REGISTER_FRONT_REQ_ID, true);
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
            log.debug("event={} callback=OnRtnOrder orderRef={} status={}", LogEvents.CTP_CALLBACK,
                pOrder.getOrderRef(), pOrder.getStatusMsg());
            if (pOrder.getFrontID() == frontId && pOrder.getSessionID() == sessionId) {
                completeOrderRequest(pOrder.getOrderRef(), pOrder, null);
            }
            //监控此订单,超时自动取消
            TimeoutCanceller timeoutCanceller = App.instance().toolList().stream().filter(t -> t instanceof TimeoutCanceller).map(t -> (TimeoutCanceller) t).findFirst().orElse(null);
            if (timeoutCanceller != null) {
                timeoutCanceller.watch(JSON.toJSONString(pOrder));
            }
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
            log.warn("event={} callback=OnFrontDisconnected reason={}", LogEvents.CTP_CALLBACK, nReason);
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
            log.debug("event={} callback=OnRtnTrade", LogEvents.CTP_CALLBACK);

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
            log.warn("event={} callback={} errorId={}", LogEvents.CTP_CALLBACK_ERROR, callback, errorId);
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

        private final AtomicBoolean failureNotified = new AtomicBoolean();

        private OrderContext(String orderRef) {
            this.orderRef = orderRef;
        }

        private String orderRef() {
            return orderRef;
        }

        private boolean markFailureNotified() {
            return failureNotified.compareAndSet(false, true);
        }
    }
}
