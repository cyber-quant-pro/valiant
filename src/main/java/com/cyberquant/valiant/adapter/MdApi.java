package com.cyberquant.valiant.adapter;

import com.alibaba.fastjson2.JSONObject;
import com.cyberquant.gallant.*;
import com.cyberquant.valiant.App;
import com.cyberquant.valiant.LifeCycle;
import com.cyberquant.valiant.tool.Dispatcher;
import com.cyberquant.valiant.tool.RenkoDispatcher;
import com.cyberquant.valiant.type.Tick;
import com.google.common.collect.Lists;
import com.google.common.collect.Sets;
import lombok.SneakyThrows;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.collections4.CollectionUtils;

import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.*;

import static com.cyberquant.valiant.utils.RequestUtils.*;


@Slf4j
public class MdApi implements LifeCycle {

    private static final int REGISTER_FRONT_REQ_ID = -2000;

    private static final int SUBSCRIBE_REQ_ID = -2001;

    private static final int UNSUBSCRIBE_REQ_ID = -2002;

    private static final int USER_LOGIN_REQ_ID = -2003;

    private static final int USER_LOGOUT_REQ_ID = -2004;

    private App app;

    private final ConcurrentHashMap<Integer, CompletableFuture<String>> futures = new ConcurrentHashMap<>();

    private CThostFtdcMdApi api;
    private CtpTickCallback spi;

    private JSONObject connectInfo;

    private final Set<String> subscribed = Sets.newHashSet();

    private Dispatcher dispatcher;

    private RenkoDispatcher renkoDispatcher;


    public MdApi(App app) {
        this.app = app;
        this.connectInfo = app.config().getJSONObject("connectInfo");
    }

    @SneakyThrows
    @Override
    public void init() {

        //目前使用的ctp4j已经默认加载了动态链接库，但是必须要有种方法，能够强制替换这个库，使用对应的库
        Optional<String> mdLibPath = Optional.ofNullable(app.config().getJSONObject("connectInfo"))
                .map(c->c.getString("mdLibPath"));
        mdLibPath.ifPresent(System::load);

        api = CThostFtdcMdApi.CreateFtdcMdApi();
        spi = new CtpTickCallback(api);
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

        log.info("maApi init success");

    }

    /**
     * 开始分发行情
     */
    public void startDispatch(){
        dispatcher = new Dispatcher(app.strategyList());
        dispatcher.init();

        renkoDispatcher = new RenkoDispatcher(app.strategyList());
        renkoDispatcher.init();
    }



    @Override
    public void destroy() {
        if(dispatcher != null) {
            dispatcher.destroy();
        }
        if(api != null) {
            api.Release();
        }
        log.info("mdApi destroy success");
    }

    public CompletableFuture<Void> registerFront() {
        CTPRequest req = reqId -> {
            String mdAddress = connectInfo.getString("mdAddress");
            String[] address = mdAddress.split(",");
            for (String addr : address) {
                api.RegisterFront(addr);
            }
            return 0;
        };
        return run(req, REGISTER_FRONT_REQ_ID);
    }

    public CompletableFuture<Void> userLogin() {
        CThostFtdcReqUserLoginField req = new CThostFtdcReqUserLoginField();
        req.setUserID(connectInfo.getString("userId"));
        req.setBrokerID(connectInfo.getString("brokerId"));
        req.setPassword(connectInfo.getString("password"));
        return run(requestId -> api.ReqUserLogin(req, requestId), USER_LOGIN_REQ_ID);
    }

    @SneakyThrows
    public CompletableFuture<Void> subscribe(List<String> symbols) {

        if (CollectionUtils.isEmpty(symbols)) {
            return CompletableFuture.completedFuture(null);
        }
        CompletableFuture<Void> f = CompletableFuture.completedFuture(null);

        List<List<String>> splits = Lists.partition(symbols, 20);
        for (List<String> split : splits) {
            f = f.thenRun(() -> subscribeNow(split));
        }
        return f;
    }

    @SneakyThrows
    private void subscribeNow(List<String> symbols) {
        run(reqId -> {
            int result = this.api.SubscribeMarketData(symbols.toArray(new String[0]), symbols.size());
            if (result != 0) {
                log.error("subscribe failed, result={}", result);
                throw new RuntimeException("subscribe failed");
            }
            try {
                Thread.sleep(300);
            } catch (InterruptedException e) {
                throw new RuntimeException(e);
            }
            return 0;
        }, SUBSCRIBE_REQ_ID).get();
    }

    public CompletableFuture<Void> subscribe(String symbol) {
        return this.subscribe(Lists.newArrayList(symbol));
    }

    public CompletableFuture<Void> unsubscribe(List<String> symbols) {
        return run(reqId->this.api.UnSubscribeMarketData(symbols.toArray(new String[0]),symbols.size()),UNSUBSCRIBE_REQ_ID);
    }

    public CompletableFuture<Void> unsubscribe(String symbol) {
        return this.unsubscribe(Lists.newArrayList(symbol));
    }


    private class CtpTickCallback extends CThostFtdcMdSpi {

        private final CThostFtdcMdApi api;

        CtpTickCallback(CThostFtdcMdApi api) {
            this.api = api;
        }


        @SneakyThrows
        public void OnFrontConnected() {
            handleResponse("",null,REGISTER_FRONT_REQ_ID,true);

        }

        @SneakyThrows
        public void OnRspUserLogin(CThostFtdcRspUserLoginField pRspUserLogin, CThostFtdcRspInfoField pRspInfo, int nRequestID, boolean bIsLast) {
            handleResponse(pRspUserLogin, pRspInfo, USER_LOGIN_REQ_ID, bIsLast);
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

            try {
                if (pDepthMarketData != null) {

                    Tick tick = new Tick(JSONObject.from(pDepthMarketData));
                    if (dispatcher != null) {
                        dispatcher.dispatch(tick);
                    }

                    if(renkoDispatcher != null) {
                        //todo 暂时禁掉renko,等待以后真有需求了再开启吧
//                        renkoDispatcher.dispatch(tick);
                    }
                } else {
                    log.error("NULL obj");
                }
            } catch (Throwable t) {
                log.error("onRtnDepthMarketData", t);
            }
        }

        @Override
        public void OnRspError(CThostFtdcRspInfoField pRspInfo, int nRequestID, boolean bIsLast) {
            log.error("user api error, ErrorId {},ErrorMsg {} ", pRspInfo.getErrorID(), pRspInfo.getErrorMsg());
        }


    }
}
