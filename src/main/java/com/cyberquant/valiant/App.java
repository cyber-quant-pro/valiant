package com.cyberquant.valiant;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import com.cyberquant.valiant.adapter.MdApi;
import com.cyberquant.valiant.adapter.TdApi;
import com.cyberquant.valiant.tool.AccountHolder;
import com.cyberquant.valiant.tool.AutoScheduler;
import com.cyberquant.valiant.tool.TimeoutCanceller;
import com.cyberquant.valiant.type.Bar;
import com.cyberquant.valiant.type.BarType;
import com.cyberquant.valiant.type.Contract;
import com.cyberquant.valiant.type.Position;
import com.cyberquant.valiant.utils.*;
import com.cyberquant.valiant.web.WebServer;
import com.google.common.collect.Lists;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.collections4.MapUtils;
import org.apache.commons.lang3.StringUtils;
import org.fusesource.jansi.Ansi;

import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

import static com.cyberquant.valiant.utils.SymbolUtils.localSymbol;

/**
 * Hello world!
 */
@Slf4j
public class App implements LifeCycle{

    private List<Strategy> strategyList = Lists.newArrayList();

    private List<LifeCycle> toolList =  Lists.newArrayList();

    private boolean init = false;

    private final JSONObject config;

    private MdApi mdApi;

    private TdApi tdApi;

    private Action action;

    private WebServer webServer;

    private String name;

    private LocalDateTime tradingDay;

    private static App app;

    private App(String name,JSONObject config) {
        this.name = name;
        this.config = config;
    }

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
        return action;

    }

    public LocalDateTime tradingDay() {
        String pattern = Optional.ofNullable(config.getString("pattern")).orElse("real");
        if (StringUtils.equals(pattern, "test")) {
            return tradingDay;
        } else {
            return TimeUtils.parseDate(tdApi.getTradingDay());
        }
    }

    public void addStrategy(Strategy strategy) {
        strategyList.add(strategy);
    }

    public List<Strategy> strategyList() {
        return strategyList;
    }

    public List<LifeCycle> toolList(){
        return toolList;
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

        defaultExceptionHandler();

        String pattern = Optional.ofNullable(config.getString("pattern")).orElse("real");
        if (StringUtils.equals(pattern, "real")) {
            initCtp();
            initStrategy();
            initTools();
            mdApi.startDispatch();
            initWebServer();
        } else if (StringUtils.equals(pattern, "test")) {

            //0.初始化action帮助类
            this.action = TestAction.instance();

            //1.数据初始化
            Map<String,List<Bar>> barMap = initTestData();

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

    private void defaultExceptionHandler() {
        // 注册全局未捕获异常处理器
        Thread.setDefaultUncaughtExceptionHandler((thread, throwable) -> {
            log.error("Uncaught exception in thread {}", thread.getName(), throwable);

            //如果是error级别的，重新抛出，以能够正常结束进程
            if (throwable instanceof Error) {
                throw (Error) throwable;
            }
        });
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

            //初始化action帮助类
            this.action = Action.with(mdApi, tdApi);

            //初始化其他属性,如当前交易日最新的累计成交量

            log.info("ctp init success");
        } catch (Exception e) {
            //组件销毁
            log.error("ctp init error", e);
            destroy();
            throw new RuntimeException(e);
        }
    }

    private void initStrategy(){
        try {
            if (CollectionUtils.isNotEmpty(strategyList)) {
                this.strategyList.forEach(Strategy::init);
            }
        } catch (Exception e) {
            log.error("strategy init error", e);
            destroy();
            throw new RuntimeException(e);
        }

    }

    private void initTools() {

        //预定义的tools
        for (LifeCycle tool : toolList) {
            try {
                tool.init();
            } catch (Exception e) {
                log.error("init tool error", e);
                tool.destroy();
            }
        }

        //系统建议的tools
        if (config.containsKey("orderTimeOut")) {
            TimeoutCanceller timeoutCanceller = null;
            try {
                timeoutCanceller = new TimeoutCanceller(config.getInteger("orderTimeOut"));
                timeoutCanceller.init();
                this.toolList.add(timeoutCanceller);
            } catch (Exception e) {
                log.error("init timeoutCanceller error", e);
                if (timeoutCanceller != null) {
                    timeoutCanceller.destroy();
                }
            }
        }

        if(config.containsKey("refreshPeriod")) {
            AccountHolder accountHolder = null;
            try{
                accountHolder = new AccountHolder(config.getInteger("refreshPeriod"));
                accountHolder.init();
                this.toolList.add(accountHolder);
            }catch (Exception e){
                log.error("init accountHolder error", e);
                if (accountHolder != null) {
                    accountHolder.destroy();
                }
            }
        }



    }

    private void initWebServer() {
        try {
            this.webServer = new WebServer(this);
            webServer.init();
        } catch (Exception e) {
            log.error("webServer init error", e);
            destroy();
            throw new RuntimeException(e);
        }

    }


    private Map<String/*localSymbol*/,List<Bar>> initTestData(){
        try{
            //1.加载数据
            String dataPath = config.getString("dataPath");
            if(StringUtils.isBlank(dataPath)) {
                throw new RuntimeException("dataPath is empty");
            }
            Map<String/*localSymbol*/,List<Bar>> barMap = FileUtils.loadAll(dataPath, BarType.valueOf(config.getString("barType")));
            if(MapUtils.isEmpty(barMap)) {
                throw new RuntimeException("data is empty");
            }

            //2.加载并分发contracts
            TestUtils.fetchAndCacheContracts();
            List<String> symbols = barMap.keySet().stream().map(SymbolUtils::symbol).toList();
            for (String symbol : symbols) {
                Contract testContract = TestUtils.getContract(symbol);
                ContractUtils.put(testContract);
                for (Strategy strategy : strategyList) {
                    strategy.onContract(testContract);
                }
            }

            return barMap;
        } catch (Exception e) {
            log.error("test data init error", e);
            destroy();
            throw new RuntimeException(e);
        }

    }

    private void replay(Map<String/*localSymbol*/,List<Bar>> barMap) {
        //整合成按天的
        Map<LocalDateTime,List<Bar>> barMapByTime = barMap.values().stream()
                .flatMap(List::stream)
                .collect(Collectors.groupingBy(Bar::getTime));

        //按天从古至今进行回测
        List<LocalDateTime> times = Lists.newArrayList(barMapByTime.keySet())
                .stream()
                .sorted()
                .toList();

        for (LocalDateTime time : times) {
            //设置当前的tradingDay
            this.tradingDay = time.with(LocalTime.MIN);
            //设置当前的时间
            TestUtils.updateTime(time);
            List<Bar> bars = barMapByTime.get(time);
            //打乱顺序，模拟线上真实环境
            Collections.shuffle(bars);

            //单个执行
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
            //批量执行
            for(Strategy strategy : strategyList) {
                try {
                    strategy.onBatch(bars);
                } catch (Throwable t) {
                    String errMsg = "strategy onBar error,bar:%s,cause:%s".formatted(JSON.toJSONString(bars), t.getMessage());
                    log.error(errMsg, t);
                }
            }
        }

        //最后一天,强制以最后一天的收盘价平仓
        List<Position> positions = App.instance().action().queryPosition(null);
        List<Bar> bars = barMapByTime.get(times.getLast());
        for (Position p : positions) {
            Bar lastBar = bars.stream().filter(b->b.getSymbol().equals(p.getSymbol())).findFirst().orElse(null);

            if(lastBar == null) {
                log.error("{} lastBar is null, cannot close position {}", p.getSymbol(), p);
                return;
            }

            String localSymbol = localSymbol(p.getSymbol(),p.getExchange().name());
            App.instance().action().close(localSymbol,lastBar.getClose());
        }


    }

    @Override
    public void destroy() {

        if(CollectionUtils.isNotEmpty(strategyList)) {
            strategyList.forEach(Strategy::destroy);
        }

        if(webServer != null) {
            webServer.destroy();
        }

        if(mdApi != null) {
            mdApi.destroy();
        }
        if(tdApi != null) {
            tdApi.destroy();
        }

        if (toolList != null) {
            toolList.forEach(LifeCycle::destroy);
        }

        this.init = false;

        log.info("app destroy success");
    }

    @SuppressWarnings("unchecked")
    public <T> T tool(Class<T> clazz){
        return (T) toolList.stream().filter(t->t.getClass().isAssignableFrom(clazz)).findFirst().orElse(null);
    }


}
