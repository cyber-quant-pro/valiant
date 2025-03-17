package com.cyberquant.valiant.adapter;

import com.alibaba.fastjson2.JSONObject;
import com.cyberquant.valiant.App;
import com.cyberquant.valiant.LifeCycle;
import com.cyberquant.valiant.tool.Dispatcher;
import com.cyberquant.valiant.type.Exchange;
import com.cyberquant.valiant.type.Ticket;
import com.cyberquant.valiant.utils.RequestUtils;
import com.google.common.collect.Lists;
import com.google.common.collect.Sets;
import com.google.common.eventbus.AsyncEventBus;
import com.google.common.eventbus.EventBus;
import lombok.SneakyThrows;
import lombok.extern.slf4j.Slf4j;
import org.rationalityfrontline.jctp.*;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.*;

import static com.cyberquant.valiant.utils.RequestUtils.*;


@Slf4j
public class MdApi implements LifeCycle {

    private static final int REGISTER_FRONT_REQ_ID = -2;

    private static final int SUBSCRIBE_REQ_ID = -3;

    private static final int UNSUBSCRIBE_REQ_ID = -4;

    private App app;

    private final ConcurrentHashMap<Integer, CompletableFuture<String>> futures = new ConcurrentHashMap<>();

    private CThostFtdcMdApi api;
    private CtpTicketCallback spi;

    private JSONObject connectInfo;

    private EventBus mdEventBus;

    private final Set<String> subscribed = Sets.newHashSet();

    //需要释放的资源
    private ExecutorService executor;

    private Dispatcher dispatcher;



    public MdApi(App app) {
        this.app = app;
        this.connectInfo = app.config().getJSONObject("connectInfo");
    }

    public String getTradingDay() {
        return api.GetTradingDay();
    }

    @SneakyThrows
    @Override
    public void init() {

        //目前使用的jctp已经默认加载了动态链接库，但是必须要有种方法，能够强制替换这个库，使用对应的库
//        Optional<String> mdLibPath = Optional.ofNullable(app.config().getJSONObject("connectInfo"))
//                .map(c->c.getString("mdLibPath"));
//        mdLibPath.ifPresent(System::load);

        executor = Executors.newFixedThreadPool(10);
        mdEventBus = new AsyncEventBus("md",executor);
        dispatcher = new Dispatcher(app.strategyList());
        mdEventBus.register(dispatcher);

        api = CThostFtdcMdApi.CreateFtdcMdApi();
        spi = new CtpTicketCallback(api);
        api.RegisterSpi(spi);

        log.info("md address:{}", connectInfo.getString("mdAddress"));
        log.info("md api version:{}", CThostFtdcMdApi.GetApiVersion());
        log.info("trading day:{}", api.GetTradingDay());

        CompletableFuture<Void> f = registerFront();
        api.Init();

        //等到前置机响应完成，则自动登录
        f.join();
        log.info("md address connect success");

        //素质三连：自动登录
        justDo(userLogin());
        log.info("user login success");

        log.info("md api init success");

    }

    @Override
    public void destroy() {
        if(executor != null) {
            executor.shutdown();
        }
        if(dispatcher != null) {
            dispatcher.destroy();
        }
    }

    public CompletableFuture<Void> registerFront() {
        CTPRequest req = reqId -> {
            api.RegisterFront(connectInfo.getString("mdAddress"));
            return 0;
        };
        return run(req, REGISTER_FRONT_REQ_ID);
    }

    public CompletableFuture<Void> userLogin() {
        CThostFtdcReqUserLoginField req = new CThostFtdcReqUserLoginField();
        req.setUserID(connectInfo.getString("userid"));
        req.setBrokerID(connectInfo.getString("brokerId"));
        req.setPassword(connectInfo.getString("password"));
        return run(requestId -> api.ReqUserLogin(req, requestId), RequestUtils.nextId());
    }

    public CompletableFuture<Void> subscribe(List<String> symbols) {
        //行情订阅类的不需要requestId，为了保持编程模型统一，所以固定是一个特定值
        return run(reqId-> this.api.SubscribeMarketData(symbols.toArray(new String[0])),SUBSCRIBE_REQ_ID);
    }

    public CompletableFuture<Void> subscribe(String symbol) {
        return this.subscribe(Lists.newArrayList(symbol));
    }

    public CompletableFuture<Void> unsubscribe(List<String> symbols) {
        return run(reqId->this.api.UnSubscribeMarketData(symbols.toArray(new String[0])),UNSUBSCRIBE_REQ_ID);
    }

    public CompletableFuture<Void> unsubscribe(String symbol) {
        return this.unsubscribe(Lists.newArrayList(symbol));
    }


    private class CtpTicketCallback extends CThostFtdcMdSpi {

        private final CThostFtdcMdApi api;

        CtpTicketCallback(CThostFtdcMdApi api) {
            this.api = api;
        }


        @SneakyThrows
        public void OnFrontConnected() {
            handleResponse("",null,REGISTER_FRONT_REQ_ID,true);

        }

        @SneakyThrows
        public void OnRspUserLogin(CThostFtdcRspUserLoginField pRspUserLogin, CThostFtdcRspInfoField pRspInfo, int nRequestID, boolean bIsLast) {
            handleResponse(pRspUserLogin, pRspInfo, nRequestID, bIsLast);
        }

        @Override
        public void OnRspSubMarketData(CThostFtdcSpecificInstrumentField pSpecificInstrument, CThostFtdcRspInfoField pRspInfo, int nRequestID, boolean bIsLast) {
            //因为行情订阅不需要传入requestId，所以nRequestID一直返回的是0，所以需要特殊处理一下
            handleResponse(pSpecificInstrument, pRspInfo, SUBSCRIBE_REQ_ID, bIsLast);
        }

        @Override
        public void OnRspUserLogout(CThostFtdcUserLogoutField pUserLogout, CThostFtdcRspInfoField pRspInfo, int nRequestID, boolean bIsLast) {
            handleResponse(pUserLogout, pRspInfo, nRequestID, bIsLast);
        }

        @Override
        public void OnRspUnSubMarketData(CThostFtdcSpecificInstrumentField pSpecificInstrument, CThostFtdcRspInfoField pRspInfo, int nRequestID, boolean bIsLast) {
            handleResponse(pSpecificInstrument, pRspInfo, UNSUBSCRIBE_REQ_ID, bIsLast);
        }

        public void OnRtnDepthMarketData(CThostFtdcDepthMarketDataField pDepthMarketData) {

            if (pDepthMarketData != null) {
                Ticket ticket = convert(pDepthMarketData);
                mdEventBus.post(ticket);
            } else {
                log.error("NULL obj");
            }
        }

        @Override
        public void OnRspError(CThostFtdcRspInfoField pRspInfo, int nRequestID, boolean bIsLast) {
            log.error("user api error, ErrorId {},ErrorMsg {} ", pRspInfo.getErrorID(), pRspInfo.getErrorMsg());
        }

        private Ticket convert(CThostFtdcDepthMarketDataField field) {
            Ticket ticket = new Ticket();

            ticket.setTradingDay(field.getTradingDay());
            ticket.setSymbol(field.getInstrumentID());

            Exchange exchange = Exchange.valueOf(field.getExchangeID());

            LocalDateTime time = null;

            // 针对大商所 (DCE) 进行特殊处理
            if (exchange == Exchange.DCE) {
                String timestamp = LocalDate.now() + " " + field.getUpdateTime() + "." + field.getUpdateMillisec() / 100;
                DateTimeFormatter formatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.S");
                time = LocalDateTime.parse(timestamp, formatter);
            } else {
                // 正常情况下的 Tick 处理
                String timestamp = field.getActionDay() + " " + field.getUpdateTime() + "." + field.getUpdateMillisec() / 100;
                DateTimeFormatter formatter = DateTimeFormatter.ofPattern("yyyyMMdd HH:mm:ss.S");
                try {
                    time = LocalDateTime.parse(timestamp, formatter);
                } catch (DateTimeParseException e) {
                    // 异常处理：使用当天日期拼接时间戳
                    timestamp = LocalDate.now() + " " + timestamp;
                    DateTimeFormatter fallbackFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd yyyyMMdd HH:mm:ss.S");
                    time = LocalDateTime.parse(timestamp, fallbackFormatter);
                }
            }

            ticket.setTime(time);
            ticket.setExchange(exchange);
            ticket.setLastPrice(field.getLastPrice());
            ticket.setVolume(field.getVolume());
            ticket.setTurnover(field.getTurnover());
            ticket.setOpenInterest((int)field.getOpenInterest());
            ticket.setOpenPrice(field.getOpenPrice());
            ticket.setHighPrice(field.getHighestPrice());
            ticket.setLowPrice(field.getLowestPrice());
//            ticket.setClosePrice(field.getClosePrice());
            ticket.setSettlementPrice(field.getSettlementPrice());
//            ticket.setCurrDelta(field.getCurrDelta());
            ticket.setAveragePrice(field.getAveragePrice());
            ticket.setBidPrice1(field.getBidPrice1());
            ticket.setBidPrice2(field.getBidPrice2());
            ticket.setBidPrice3(field.getBidPrice3());
            ticket.setBidPrice4(field.getBidPrice4());
            ticket.setBidPrice5(field.getBidPrice5());
            ticket.setBidVolume1(field.getBidVolume1());
            ticket.setBidVolume2(field.getBidVolume2());
            ticket.setBidVolume3(field.getBidVolume3());
            ticket.setBidVolume4(field.getBidVolume4());
            ticket.setBidVolume5(field.getBidVolume5());
            ticket.setAskPrice1(field.getAskPrice1());
            ticket.setAskPrice2(field.getAskPrice2());
            ticket.setAskPrice3(field.getAskPrice3());
            ticket.setAskPrice4(field.getAskPrice4());
            ticket.setAskPrice5(field.getAskPrice5());
            ticket.setAskVolume1(field.getAskVolume1());
            ticket.setAskVolume2(field.getAskVolume2());
            ticket.setAskVolume3(field.getAskVolume3());
            ticket.setAskVolume4(field.getAskVolume4());
            ticket.setAskVolume5(field.getAskVolume5());
            ticket.setPreSettlementPrice(field.getPreSettlementPrice());
            ticket.setPreClose(field.getPreClosePrice());
            ticket.setPreOpenInterest((int)field.getPreOpenInterest());
//            ticket.setPreDelta(field.getPreDelta());
//            ticket.setUpperLimitPrice(field.getUpperLimitPrice());
//            ticket.setLowerLimitPrice(field.getLowerLimitPrice());
//            ticket.setBandingUpperPrice(field.getBandingUpperPrice());
//            ticket.setBandingLowerPrice(field.getBandingLowerPrice());
//            ticket.setReserve1(field.getReserve1());
//            ticket.setReserve2(field.getReserve2());
            return ticket;
        }
    }
}
