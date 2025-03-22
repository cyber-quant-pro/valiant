package com.cyberquant.valiant;

import com.alibaba.fastjson2.JSONObject;
import com.cyberquant.valiant.adapter.MdApi;
import com.cyberquant.valiant.adapter.TdApi;
import com.cyberquant.valiant.tool.AutoScheduler;
import com.cyberquant.valiant.web.WebServer;
import com.google.common.collect.Lists;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.StringUtils;
import org.fusesource.jansi.Ansi;

import java.util.List;
import java.util.Optional;

/**
 * Hello world!
 */
@Slf4j
public class App implements LifeCycle{

    private List<Strategy> strategyList = Lists.newArrayList();

    private boolean init = false;

    private final JSONObject config;

    private MdApi mdApi;

    private TdApi tdApi;

    private WebServer webServer;

    private static App app;

    public static App useConfig(JSONObject config) {
        app = new App(config);
        return app;
    }

    public static App instance(){
        return app;
    }


    public Action action(){
        return Action.with(mdApi, tdApi);
    }


    public Data data(){
        return null;
    }

    private App(JSONObject config) {
        this.config = config;
    }

    public void addStrategy(Strategy strategy) {
        strategyList.add(strategy);
    }

    public List<Strategy> strategyList() {
        return strategyList;
    }

    public JSONObject config() {
        return config;
    }


    public void start(){
        new AutoScheduler(this).schedule();
    }


    public void init() {
        if(init) {
            return;
        }
        printBanner();
        String pattern = Optional.ofNullable(config.getString("pattern")).orElse("real");
        if (StringUtils.equals(pattern, "real")) {
            initCtp();
            log.info("ctp init success");
            initStrategy();
            log.info("strategy init success");
            initWebServer();
            log.info("web server init success");
        } else if (StringUtils.equals(pattern, "looper")) {
            // todo
        }
        this.init = true;
    }

    private void printBanner() {
        String banner =
                        "██╗░░░██╗░█████╗░██╗░░░░░██╗░█████╗░███╗░░██╗████████╗\n" +
                        "██║░░░██║██╔══██╗██║░░░░░██║██╔══██╗████╗░██║╚══██╔══╝\n" +
                        "╚██╗░██╔╝███████║██║░░░░░██║███████║██╔██╗██║░░░██║░░░\n" +
                        "░╚████╔╝░██╔══██║██║░░░░░██║██╔══██║██║╚████║░░░██║░░░\n" +
                        "░░╚██╔╝░░██║░░██║███████╗██║██║░░██║██║░╚███║░░░██║░░░\n" +
                        "░░░╚═╝░░░╚═╝░░╚═╝╚══════╝╚═╝╚═╝░░╚═╝╚═╝░░╚══╝░░░╚═╝░░░  作者:清汤无盐\n" +
                        "                  小而强的期货交易框架                    \n" ;
        System.out.println(Ansi.ansi().fg(Ansi.Color.GREEN).a(banner).reset());
    }

    private void initCtp() {
        try {
            JSONObject connectInfo = config.getJSONObject("connectInfo");
            if (connectInfo == null) {
                throw new RuntimeException("connectInfo is null");
            }

            boolean useMd = Optional.ofNullable(config.getBoolean("useMd")).orElse(true);
            if (useMd) {
                MdApi mdApi = new MdApi(this);
                this.mdApi = mdApi;
                mdApi.init();
            }

            boolean useTd = Optional.ofNullable(config.getBoolean("useTd")).orElse(false);
            if (useTd) {
                TdApi tdApi = new TdApi(this);
                this.tdApi = tdApi;
                tdApi.init();
            }
            init = true;
        } catch (Exception e) {
            //组件销毁
            destroy();
            throw new RuntimeException(e);
        }
    }

    private void initStrategy(){
        if(CollectionUtils.isNotEmpty(strategyList)) {
            this.strategyList.forEach(Strategy::init);
        }
    }

    private void initWebServer() {
        this.webServer = new WebServer(this);
        webServer.init();
    }

    @Override
    public void destroy() {
        if(mdApi != null) {
            mdApi.destroy();
        }
        if(tdApi != null) {
            tdApi.destroy();
        }
        if(webServer != null) {
            webServer.destroy();
        }
        if(CollectionUtils.isNotEmpty(strategyList)) {
            strategyList.forEach(Strategy::destroy);
        }

    }

    private void loop(){

    }


}
