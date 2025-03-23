package com.cyberquant.valiant.adapter;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import com.cyberquant.valiant.App;
import com.cyberquant.valiant.LifeCycle;
import com.cyberquant.valiant.type.Contract;
import com.cyberquant.valiant.utils.RequestUtils;
import com.cyberquant.valiant.utils.SymbolUtils;
import com.google.common.eventbus.EventBus;
import lombok.SneakyThrows;
import lombok.extern.slf4j.Slf4j;
import org.rationalityfrontline.jctp.*;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;

import static com.cyberquant.valiant.utils.RequestUtils.*;


@Slf4j
public class TdApi implements LifeCycle {

    private static final int REGISTER_FRONT_REQ_ID = -1000;

    private final App app;

    private CThostFtdcTraderApi api;
    private CtpTraderCallback spi;

    private final JSONObject connectInfo;

    private EventBus tdEventBus;

    public TdApi(App app) {
        this.app = app;
        this.connectInfo = app.config().getJSONObject("connectInfo");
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

        //目前使用的jctp已经默认加载了动态链接库，但是必须要有种方法，能够强制替换这个库，使用对应的库
        Optional<String> tdLibPath = Optional.ofNullable(app.config().getJSONObject("connectInfo")).map(c -> c.getString("tdLibPath"));
        tdLibPath.ifPresent(System::load);

        Optional<String> dcLibPath = Optional.ofNullable(app.config().getJSONObject("connectInfo")).map(c -> c.getString("dcLibPath"));
        dcLibPath.ifPresent(System::load);

        api = CThostFtdcTraderApi.CreateFtdcTraderApi();

        log.info("td address:{}", connectInfo.getString("tdAddress"));
        log.info("td api version:{}", CThostFtdcTraderApi.GetApiVersion());
        log.info("trading day:{}", api.GetTradingDay());

        CompletableFuture<Void> f = registerFront();
        spi = new CtpTraderCallback(api);
        api.RegisterSpi(spi);
        api.SubscribePrivateTopic(THOST_TE_RESUME_TYPE.THOST_TERT_QUICK);
        api.SubscribePublicTopic(THOST_TE_RESUME_TYPE.THOST_TERT_QUICK);

        api.Init();
        f.join();

        //素质三连
        justDo(authenticate());
        log.info("authenticate success");

        justDo(userLogin());
        log.info("user login success");

        justDo(settlementInfoConfirm());
        log.info("settlementInfo confirm success");

        JSONArray instruments = JSON.parseArray(qryInstrument().get());
        log.info("contracts query success,total:{}", instruments.size());


        List<Contract> contracts = instruments.stream().map(i -> {
            JSONObject data = (JSONObject) JSON.toJSON(i);
            return new Contract(data);
        }).toList();

        contracts.forEach(c-> SymbolUtils.updateSymbolExchangeMapping(c.getSymbol(),c.getExchange().name()));
        contracts.forEach(c -> this.app.strategyList().forEach(s -> s.onContract(c)));
        log.info("dispatch contracts success");

        log.info("tdApi init success");

    }

    @Override
    public void destroy() {
        api.Release();
        log.info("tdApi destroy success");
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
        System.out.println(connectInfo.getString("appId"));
        req.setUserProductInfo(connectInfo.getString("productInfo"));
        log.debug("authenticate req:{}", JSON.toJSONString(req));
        return run(requestId -> api.ReqAuthenticate(req, requestId), RequestUtils.nextId());
    }

    public CompletableFuture<Void> userLogin() {
        CThostFtdcReqUserLoginField req = new CThostFtdcReqUserLoginField();
        req.setUserID(connectInfo.getString("userId"));
        req.setBrokerID(connectInfo.getString("brokerId"));
        req.setPassword(connectInfo.getString("password"));
        log.debug("userLogin req:{}", JSON.toJSONString(req));
        return run(requestId -> api.ReqUserLogin(req, requestId), RequestUtils.nextId());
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

    public CompletableFuture<String> orderInsert(String exchangeId, String instrumentID, boolean direction, int volume,boolean open) {


        CThostFtdcInputOrderField orderField = new CThostFtdcInputOrderField();

        orderField.setBrokerID(connectInfo.getString("brokerId"));
        orderField.setUserID(connectInfo.getString("userId"));
        orderField.setInvestorID(connectInfo.getString("investorId"));

        orderField.setInstrumentID(instrumentID);
        orderField.setExchangeID(exchangeId);

        orderField.setDirection(direction ? jctpConstants.THOST_FTDC_D_Buy : jctpConstants.THOST_FTDC_D_Sell);

        orderField.setVolumeTotalOriginal(volume);

        orderField.setCombOffsetFlag(open?String.valueOf(jctpConstants.THOST_FTDC_OF_Open):String.valueOf(jctpConstants.THOST_FTDC_OF_Close));

        orderField.setIsAutoSuspend(0);
        orderField.setUserForceClose(0);
        orderField.setIsSwapOrder(0);
        orderField.setStopPrice(0);

        orderField.setCombHedgeFlag(Character.toString(jctpConstants.THOST_FTDC_HF_Speculation));
        orderField.setOrderPriceType(jctpConstants.THOST_FTDC_OPT_AnyPrice);
        orderField.setTimeCondition(jctpConstants.THOST_FTDC_TC_GFD);
        orderField.setVolumeCondition(jctpConstants.THOST_FTDC_VC_AV);
        orderField.setContingentCondition(jctpConstants.THOST_FTDC_CC_Immediately);
        orderField.setForceCloseReason(jctpConstants.THOST_FTDC_FCC_NotForceClose);

        int reqId = RequestUtils.nextId();
        orderField.setOrderRef(String.valueOf(reqId));
        return call(requestId -> api.ReqOrderInsert(orderField, requestId), reqId);
    }

    public CompletableFuture<String> orderInsert(String exchangeId, String instrumentID, boolean direction, double price, int volume,boolean open) {


        CThostFtdcInputOrderField orderField = new CThostFtdcInputOrderField();

        orderField.setBrokerID(connectInfo.getString("brokerId"));
        orderField.setUserID(connectInfo.getString("userId"));
        orderField.setInvestorID(connectInfo.getString("investorId"));

        orderField.setExchangeID(exchangeId);
        orderField.setInstrumentID(instrumentID);

        orderField.setDirection(direction ? jctpConstants.THOST_FTDC_D_Buy : jctpConstants.THOST_FTDC_D_Sell);

        orderField.setLimitPrice(price);

        orderField.setVolumeTotalOriginal(volume);

        orderField.setCombOffsetFlag(open ? String.valueOf(jctpConstants.THOST_FTDC_OF_Open) : String.valueOf(jctpConstants.THOST_FTDC_OF_Close));

        orderField.setIsAutoSuspend(0);
        orderField.setUserForceClose(0);
        orderField.setIsSwapOrder(0);
        orderField.setStopPrice(0);

        orderField.setCombHedgeFlag(Character.toString(jctpConstants.THOST_FTDC_HF_Speculation));
        orderField.setOrderPriceType(jctpConstants.THOST_FTDC_OPT_LimitPrice);
        orderField.setTimeCondition(jctpConstants.THOST_FTDC_TC_GFD);
        orderField.setVolumeCondition(jctpConstants.THOST_FTDC_VC_AV);
        orderField.setContingentCondition(jctpConstants.THOST_FTDC_CC_Immediately);
        orderField.setForceCloseReason(jctpConstants.THOST_FTDC_FCC_NotForceClose);

        int reqId = RequestUtils.nextId();
        orderField.setOrderRef(String.valueOf(reqId));
        return call(requestId -> api.ReqOrderInsert(orderField, requestId), reqId);
    }

    public CompletableFuture<String> orderCancel(String orderSysId, String exchangeId, String instrumentId) {
        CThostFtdcInputOrderActionField req = new CThostFtdcInputOrderActionField();
        req.setBrokerID(connectInfo.getString("brokerId"));
        req.setInvestorID(connectInfo.getString("investorId"));
        req.setUserID(connectInfo.getString("userId"));
        req.setOrderSysID(orderSysId);
        req.setExchangeID(exchangeId);
        req.setInstrumentID(instrumentId);
        req.setActionFlag(jctpConstants.THOST_FTDC_AF_Delete);
        req.setOrderActionRef(RequestUtils.nextId());
        return call(requestId -> api.ReqOrderAction(req, requestId), RequestUtils.nextId());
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
        req.setHedgeFlag(jctpConstants.THOST_FTDC_HF_Speculation);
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

    public CompletableFuture<String> qryInvestorPositionDetail() {
        CThostFtdcQryInvestorPositionDetailField req = new CThostFtdcQryInvestorPositionDetailField();
        req.setBrokerID(connectInfo.getString("brokerId"));
        req.setInvestorID(connectInfo.getString("investorId"));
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

    private static class CtpTraderCallback extends CThostFtdcTraderSpi {

        private CThostFtdcTraderApi api;

        public CtpTraderCallback(CThostFtdcTraderApi api) {
            this.api = api;
        }

        @Override
        public void OnHeartBeatWarning(int nTimeLapse) {
            log.debug("OnHeartBeatWarning");
        }

        @Override
        public void OnFrontConnected() {
            log.debug("OnFrontConnected");
            handleResponse("", null, REGISTER_FRONT_REQ_ID, true);
        }

        @Override
        public void OnRspAuthenticate(CThostFtdcRspAuthenticateField pRspAuthenticateField, CThostFtdcRspInfoField pRspInfo, int nRequestID, boolean bIsLast) {
            log.debug("OnRspAuthenticate pRspAuthenticateField:{},pRspInfo:{},nRequestID:{}", JSON.toJSONString(pRspAuthenticateField), JSON.toJSONString(pRspInfo), nRequestID);
            handleResponse(pRspAuthenticateField, pRspInfo, nRequestID, bIsLast);
        }

        @Override
        public void OnRspUserLogin(CThostFtdcRspUserLoginField pRspUserLogin, CThostFtdcRspInfoField pRspInfo, int nRequestID, boolean bIsLast) {
            log.debug("OnRspUserLogin pRspUserLogin:{},pRspInfo:{},nRequestID:{}", JSON.toJSONString(pRspUserLogin), JSON.toJSONString(pRspInfo), nRequestID);
            handleResponse(pRspUserLogin, pRspInfo, nRequestID, bIsLast);
        }

        @Override
        public void OnRspUserLogout(CThostFtdcUserLogoutField pUserLogout, CThostFtdcRspInfoField pRspInfo, int nRequestID, boolean bIsLast) {
            handleResponse(pUserLogout, pRspInfo, nRequestID, bIsLast);
        }

        @Override
        public void OnRspSettlementInfoConfirm(CThostFtdcSettlementInfoConfirmField pSettlementInfoConfirm, CThostFtdcRspInfoField pRspInfo, int nRequestID, boolean bIsLast) {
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
            log.error("OnRspOrderInsert pInputOrder:{}, pRspInfo:{}, nRequestID:{},bIsLast:{}", JSON.toJSONString(pInputOrder), JSON.toJSONString(pRspInfo), nRequestID, bIsLast);
        }

        @Override
        public void OnErrRtnOrderInsert(CThostFtdcInputOrderField pInputOrder, CThostFtdcRspInfoField pRspInfo) {
            log.error("OnErrRtnOrderInsert pInputOrder:{}, pRspInfo:{}", JSON.toJSONString(pInputOrder), JSON.toJSONString(pRspInfo));
        }

        @Override
        public void OnRtnOrder(CThostFtdcOrderField pOrder) {
            log.info("OnRtnOrder orderStatus:{},pOrder:{}", pOrder.getStatusMsg(), JSON.toJSONString(pOrder));
        }

        @Override
        public void OnRspOrderAction(CThostFtdcInputOrderActionField pInputOrderAction, CThostFtdcRspInfoField pRspInfo, int nRequestID, boolean bIsLast) {
            handleResponse(pInputOrderAction, pRspInfo, nRequestID, bIsLast);
        }

        @Override
        public void OnRspQryExchange(CThostFtdcExchangeField pExchange, CThostFtdcRspInfoField pRspInfo, int nRequestID, boolean bIsLast) {
            handleResponse(pExchange, pRspInfo, nRequestID, bIsLast);
        }

        @Override
        public void OnRspQryExchangeMarginRate(CThostFtdcExchangeMarginRateField pExchangeMarginRate, CThostFtdcRspInfoField pRspInfo, int nRequestID, boolean bIsLast) {
            handleResponse(pExchangeMarginRate, pRspInfo, nRequestID, bIsLast);
        }

        @Override
        public void OnRspQryExchangeMarginRateAdjust(CThostFtdcExchangeMarginRateAdjustField pExchangeMarginRateAdjust, CThostFtdcRspInfoField pRspInfo, int nRequestID, boolean bIsLast) {
            handleResponse(pExchangeMarginRateAdjust, pRspInfo, nRequestID, bIsLast);
        }

        @Override
        public void OnRspQryInstrument(CThostFtdcInstrumentField pInstrument, CThostFtdcRspInfoField pRspInfo, int nRequestID, boolean bIsLast) {
            handleResponse(pInstrument, pRspInfo, nRequestID, bIsLast);
        }

        @Override
        public void OnRspQryInstrumentMarginRate(CThostFtdcInstrumentMarginRateField pInstrumentMarginRate, CThostFtdcRspInfoField pRspInfo, int nRequestID, boolean bIsLast) {
            handleResponse(pInstrumentMarginRate, pRspInfo, nRequestID, bIsLast);
        }

        @Override
        public void OnRspQryInstrumentCommissionRate(CThostFtdcInstrumentCommissionRateField pInstrumentCommissionRate, CThostFtdcRspInfoField pRspInfo, int nRequestID, boolean bIsLast) {
            handleResponse(pInstrumentCommissionRate, pRspInfo, nRequestID, bIsLast);
        }

        @Override
        public void OnRspQryInvestorPosition(CThostFtdcInvestorPositionField pInvestorPosition, CThostFtdcRspInfoField pRspInfo, int nRequestID, boolean bIsLast) {
            handleResponse(pInvestorPosition, pRspInfo, nRequestID, bIsLast);
        }

        @Override
        public void OnRspQryInvestorPositionDetail(CThostFtdcInvestorPositionDetailField pInvestorPositionDetail, CThostFtdcRspInfoField pRspInfo, int nRequestID, boolean bIsLast) {
            handleResponse(pInvestorPositionDetail, pRspInfo, nRequestID, bIsLast);
        }

        @Override
        public void OnRspQryOrder(CThostFtdcOrderField pOrder, CThostFtdcRspInfoField pRspInfo, int nRequestID, boolean bIsLast) {
            handleResponse(pOrder, pRspInfo, nRequestID, bIsLast);
        }

        @Override
        public void OnRspQryProduct(CThostFtdcProductField pProduct, CThostFtdcRspInfoField pRspInfo, int nRequestID, boolean bIsLast) {
            handleResponse(pProduct, pRspInfo, nRequestID, bIsLast);
        }

        @Override
        public void OnRspQrySettlementInfo(CThostFtdcSettlementInfoField pSettlementInfo, CThostFtdcRspInfoField pRspInfo, int nRequestID, boolean bIsLast) {
            handleResponse(pSettlementInfo, pRspInfo, nRequestID, bIsLast);
        }

        @Override
        public void OnRspQryTrade(CThostFtdcTradeField pTrade, CThostFtdcRspInfoField pRspInfo, int nRequestID, boolean bIsLast) {
            handleResponse(pTrade, pRspInfo, nRequestID, bIsLast);
        }

        @Override
        public void OnFrontDisconnected(int nReason) {
            log.debug("OnFrontDisconnected: " + nReason);
        }

        @Override
        public void OnRspQryTradingAccount(CThostFtdcTradingAccountField pTradingAccount, CThostFtdcRspInfoField pRspInfo, int nRequestID, boolean bIsLast) {
            handleResponse(pTradingAccount, pRspInfo, nRequestID, bIsLast);
        }


    }
}
