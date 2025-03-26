package com.cyberquant.valiant;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import com.cyberquant.valiant.adapter.MdApi;
import com.cyberquant.valiant.adapter.TdApi;
import com.cyberquant.valiant.tool.AutoScheduler;
import com.cyberquant.valiant.type.Bar;
import com.cyberquant.valiant.utils.FileUtils;
import com.cyberquant.valiant.utils.TimeUtils;
import com.cyberquant.valiant.web.WebServer;
import com.google.common.collect.Lists;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.collections4.MapUtils;
import org.apache.commons.lang3.StringUtils;
import org.fusesource.jansi.Ansi;

import java.time.LocalDateTime;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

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

    private String name;

    private static App app;

    public static App useConfig(String name,JSONObject config) {
        if(StringUtils.isBlank(name)){
            throw new IllegalArgumentException("app name is null");
        }
        if(config == null){
            throw new IllegalArgumentException("config is null");
        }
        app = new App(name,config);
        return app;
    }

    public static App instance(){
        return app;
    }


    public String name(){
        return name;
    }

    public Action action(){
        String pattern = Optional.ofNullable(config.getString("pattern")).orElse("real");
        if (StringUtils.equals(pattern, "test")) {
            return new TestAction();
        } else {
            return Action.with(mdApi, tdApi);
        }
    }

    private App(String name,JSONObject config) {
        this.name = name;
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
            initStrategy();
            initWebServer();
        } else if (StringUtils.equals(pattern, "test")) {
            //1.加载数据
            String dataPath = config.getString("dBarPath");
            if(StringUtils.isBlank(dataPath)) {
                throw new RuntimeException("dataPath is empty");
            }
            Map<String/*localSymbol*/,List<Bar>> barMap = FileUtils.loadAll(dataPath);
            if(MapUtils.isEmpty(barMap)) {
                throw new RuntimeException("data is empty");
            }

            //2.策略初始化
            initStrategy();

            //3.开始回放,最终依赖trade.log进行数据分析
            replay(barMap);

        }
        this.init = true;

        log.info("app {} init success", name);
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

            log.info("ctp init success");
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

    private void replay(Map<String/*localSymbol*/,List<Bar>> barMap) {
        //整合成按天的
        Map<LocalDateTime,List<Bar>> barMapByDate = barMap.values().stream()
                .flatMap(List::stream)
                .collect(Collectors.groupingBy(Bar::getTime));

        //按天从古至今进行回测
        List<LocalDateTime> dates = Lists.newArrayList(barMapByDate.keySet())
                .stream()
                .sorted()
                .toList();

        for (LocalDateTime date : dates) {
            TimeUtils.setTradingDay(date);
            List<Bar> bars = barMapByDate.get(date);
            //打乱顺序，模拟线上真实环境
            Collections.shuffle(bars);
            for (Bar bar : bars) {
                for (Strategy strategy : strategyList) {
                    try {
                        strategy.onBar(bar);
                    } catch (Throwable t) {
                        String errMsg = "strategy onBar error,bar:%s,cause:%s".formatted(JSON.toJSONString(bar), t.getMessage());
                        log.error(errMsg, t);
                    }

                }
            }
        }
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
        this.init = false;

        log.info("app destroy success");
    }

    private void loop(){

    }


}
