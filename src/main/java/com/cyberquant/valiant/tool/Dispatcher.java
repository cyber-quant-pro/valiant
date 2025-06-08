package com.cyberquant.valiant.tool;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import com.cyberquant.gallant.CThostFtdcDepthMarketDataField;
import com.cyberquant.valiant.App;
import com.cyberquant.valiant.LifeCycle;
import com.cyberquant.valiant.Strategy;
import com.cyberquant.valiant.type.Bar;
import com.cyberquant.valiant.type.Interval;
import com.cyberquant.valiant.type.Ticket;
import com.cyberquant.valiant.utils.FileUtils;
import com.cyberquant.valiant.utils.ThreadUtils;
import com.cyberquant.valiant.utils.TimeUtils;
import com.google.common.collect.Lists;
import com.google.common.util.concurrent.ThreadFactoryBuilder;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.collections4.MapUtils;

import java.io.File;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.*;
import java.util.concurrent.*;
import java.util.stream.Collectors;

import static com.cyberquant.valiant.utils.SymbolUtils.localSymbol;

/**
 * 功能：分发ticket/合成Bar并分发
 */
@Slf4j
public class Dispatcher implements LifeCycle {

    private boolean init = false;

    private final List<Strategy> strategyList;

    private final Map<String/*symbol*/, List<Ticket>> ticketMap = new ConcurrentHashMap<>();

    //每次接收到行情时写入
    private final Map<String/*symbol*/,Ticket> lastTicketMap = new ConcurrentHashMap<>();

    //服务初始化时写入
    private final Map<String/*symbol*/,Integer> lastVolumeMap = new ConcurrentHashMap<>();

    private final Map<String, Object> lockMap = new ConcurrentHashMap<>();

    private Timer timer;

    private ExecutorService ioExecutor;

    private ExecutorService dispatchExecutor;

    private final String mBarPath = System.getProperty("user.home") + File.separator + ".valiant" + File.separator + App.instance().name() + File.separator + "data" + File.separator + "mBar";


    public Dispatcher(List<Strategy> strategyList) {
        this.strategyList = strategyList;
    }

    public void onTicket(Ticket ticket) {

        LocalTime now = LocalTime.now();
        LocalTime ticketTime = ticket.getTime().toLocalTime();
        /*
         * 数据更新时间戳是非交易时间，而且毫秒时间戳也不正常。
         * 一般在开盘前提前登陆都会收到这样的垃圾数据，
         * 是因为CTP初始化时会先导入一条行情数据。
         * 有时日盘连上会重新再收到一次夜盘的行情数据，是因为CTP日盘初始化时会将夜盘的数据重新跑一遍，所以还会再推一遍夜盘行情数据。
         * 这些都是垃圾数据，需要清洗掉
         */
        if(Math.abs(ticketTime.toSecondOfDay() - now.toSecondOfDay()) > 60) {
            //无效数据，忽略之
            return;
        }

        /*
         * 开盘集合竞价阶段，也会传过来ticket，但是这些ticket实际上没有成交量，
         * 也需要将其过滤掉
         */
        if(ticket.getVolume()<=0){
            //无效数据，忽略之
            return;
        }


        Object lock = lockMap.computeIfAbsent(ticket.getSymbol(), s -> new Object());
        synchronized (lock) {
            Ticket lastTicket = lastTicketMap.get(ticket.getSymbol());
            //bug fix:相差一秒内就算，以兼容服务器重启的情况。在低成交的情况下，也是可以兼容的。
            if (lastTicket != null && Duration.between(ticket.getTime(), lastTicket.getTime()).toSeconds() < 1) {
                ticket.setPriVolume(lastTicket.getVolume());
            }
            lastTicketMap.put(ticket.getSymbol(), ticket);

            strategyList.forEach(strategy -> strategy.onTicket(ticket));

            if (ticketMap.containsKey(ticket.getSymbol())) {
                ticketMap.get(ticket.getSymbol()).add(ticket);
            } else {
                List<Ticket> tickets = Lists.newLinkedList();
                tickets.add(ticket);
                ticketMap.put(ticket.getSymbol(), tickets);
            }
        }
    }

    public void dispatch(CThostFtdcDepthMarketDataField rawData) {
        if (!init) {
            return;
        }
        dispatchExecutor.submit(() -> {
            Ticket ticket = new Ticket(JSONObject.from(rawData));
            onTicket(ticket);
        });
    }

    public TimerTask mBarTask() {
        return new TimerTask() {
            @Override
            public void run() {

                if (!init) {
                    return;
                }

                try {
                    //由于延迟3秒，故而当前一定是下一分钟的了。
                    LocalDateTime endTime = LocalDateTime.now().withSecond(0).withNano(0);

                    List<Bar> batch = Lists.newArrayList();

                    //1.构建bar
                    for (String symbol : ticketMap.keySet()) {
                        List<Ticket> tickets = ticketMap.get(symbol);
                        if (CollectionUtils.isEmpty(tickets)) {
                            continue;
                        }
                        Object lock = lockMap.computeIfAbsent(symbol, s -> new Object());
                        synchronized (lock) {

                            //分离出前一分钟的
                            List<Ticket> preMinuteTickets = Lists.newLinkedList();
                            List<Ticket> rest = Lists.newLinkedList();
                            for (Ticket ticket : tickets) {
                                if (ticket.getTime().isBefore(endTime)) {
                                    preMinuteTickets.add(ticket);
                                } else {
                                    rest.add(ticket);
                                }
                            }

                            //构造分钟bar
                            Bar mBar = buildBar(preMinuteTickets);
                            if (mBar == null) {
                                continue;
                            }

                            batch.add(mBar);

                            ticketMap.put(symbol, rest);
                        }
                    }

                    if(CollectionUtils.isEmpty(batch)) {
                        return;
                    }

                    //2.分发bar
                    for (Strategy strategy : strategyList) {

                        for (Bar mBar : batch) {
                            dispatchExecutor.submit(() -> {
                                try {
                                    strategy.onBar(mBar);
                                } catch (Throwable t) {
                                    String errMsg = "strategy onBar error,mBar:%s,cause:%s".formatted(JSON.toJSONString(mBar), t.getMessage());
                                    log.error(errMsg, t);
                                }
                            });
                        }

                        dispatchExecutor.submit(() -> {
                            try {
                                strategy.onBatch(batch);
                            } catch (Throwable t) {
                                String errMsg = "strategy onBatch error,interval:%s,cause:%s".formatted(Interval.MINUTE.name(), t.getMessage());
                                log.error(errMsg, t);
                            }
                        });
                    }

                    //3.将mBar写回至文件
                    for (Bar mBar : batch) {
                        String symbol = mBar.getSymbol();
                        String exchangeCode = mBar.getExchange().name();
                        ioExecutor.submit(() -> {
                            Path path = Paths.get(mBarPath,mBar.getTradingDay(), localSymbol(symbol, exchangeCode) + ".csv");
                            FileUtils.append(path.toString(), mBar);
                        });
                    }



                } catch (Throwable t) {
                    log.error("mBarTask error", t);
                }
            }
        };
    }

    public TimerTask hBarTask() {
        return new TimerTask() {

            @Override
            public void run() {

                if (!init) {
                    return;
                }

                try{

                    //1.构造bar
                    List<String> filePath = FileUtils.getAllFilePaths(mBarPath);
                    if(CollectionUtils.isEmpty(filePath)) {
                        return;
                    }

                    //这里通过-1小时，兼容隔夜的情况
                    LocalDateTime startTime = LocalDateTime.now().minusHours(1).withMinute(0).withSecond(0).withNano(0);
                    String tradingDay = TimeUtils.formatDate(App.instance().tradingDay());

                    //获取当前交易日的分钟bar的所有路径
                    List<String> tradingDayPath = filePath.stream().filter(f -> f.contains(tradingDay)).toList();
                    if(CollectionUtils.isEmpty(tradingDayPath)) {
                        return;
                    }

                    //加载数据构造hBar
                    List<Future<Bar>> futures = Lists.newLinkedList();
                    for (String p : tradingDayPath) {
                        futures.add(ioExecutor.submit(() -> {
                            List<Bar> mBars = FileUtils.load(p);
                            List<Bar> bars = mBars.stream().filter(b -> b.getTime().getHour() == startTime.getHour()).toList();
                            return buildBar(bars, Interval.HOUR);
                        }));
                    }
                    List<Bar> batch = ThreadUtils.waitResult(futures).stream().filter(Objects::nonNull).toList();

                    if(CollectionUtils.isEmpty(batch)) {
                        return;
                    }

                    //2.分发bar
                    for (Strategy strategy : strategyList) {

                        for (Bar hBar : batch) {
                            dispatchExecutor.submit(() -> {
                                try {
                                    strategy.onBar(hBar);
                                } catch (Throwable t) {
                                    String errMsg = "strategy onBar error,hBar:%s,cause:%s".formatted(JSON.toJSONString(hBar), t.getMessage());
                                    log.error(errMsg, t);
                                }
                            });
                        }

                        dispatchExecutor.submit(() -> {
                            try {
                                strategy.onBatch(batch);
                            } catch (Throwable t) {
                                String errMsg = "strategy onBatch error,interval:%s,cause:%s".formatted(Interval.HOUR.name(), t.getMessage());
                                log.error(errMsg, t);
                            }
                        });
                    }

                } catch (Throwable t) {
                    log.error("hBarTask error", t);
                }

            }
        };
    }

    public TimerTask dBarTask() {
        return new TimerTask() {

            @Override
            public void run() {

                if (!init) {
                    return;
                }

                try{
                    //1.构造bar
                    List<String> filePath = FileUtils.getAllFilePaths(mBarPath);
                    if(CollectionUtils.isEmpty(filePath)) {
                        return;
                    }

                    String tradingDay = TimeUtils.formatDate(App.instance().tradingDay());

                    //获取当前交易日的分钟bar的所有路径
                    List<String> tradingDayPath = filePath.stream().filter(f -> f.contains(tradingDay)).toList();
                    if(CollectionUtils.isEmpty(tradingDayPath)) {
                        return;
                    }

                    //加载数据构造hBar
                    List<Future<Bar>> futures = Lists.newLinkedList();
                    for (String p : tradingDayPath) {
                        futures.add(ioExecutor.submit(() -> {
                            List<Bar> mBars = FileUtils.load(p);
                            return buildBar(mBars, Interval.DAY);
                        }));
                    }
                    List<Bar> batch = ThreadUtils.waitResult(futures).stream().filter(Objects::nonNull).toList();

                    if(CollectionUtils.isEmpty(batch)) {
                        return;
                    }


                    //2.分发bar
                    for (Strategy strategy : strategyList) {

                        for (Bar dBar : batch) {
                            dispatchExecutor.submit(() -> {
                                try {
                                    strategy.onBar(dBar);
                                } catch (Throwable t) {
                                    String errMsg = "strategy onBar error,dBar:%s,cause:%s".formatted(JSON.toJSONString(dBar), t.getMessage());
                                    log.error(errMsg, t);
                                }
                            });
                        }

                        dispatchExecutor.submit(() -> {
                            try {
                                strategy.onBatch(batch);
                            } catch (Throwable t) {
                                String errMsg = "strategy onBatch error,interval:%s,cause:%s".formatted(Interval.DAY.name(), t.getMessage());
                                log.error(errMsg, t);
                            }
                        });
                    }
                } catch (Throwable t) {
                    log.error("dBarTask error", t);
                }

            }
        };

    }

    public TimerTask tBarTask() {
        return new TimerTask() {

            @Override
            public void run() {

                if (!init) {
                    return;
                }

                try{

                    //1.构造bar
                    List<String> filePath = FileUtils.getAllFilePaths(mBarPath);
                    if(CollectionUtils.isEmpty(filePath)) {
                        return;
                    }

                    String tradingDay = TimeUtils.formatDate(App.instance().tradingDay());

                    //获取当前交易日的分钟bar的所有路径
                    List<String> tradingDayPath = filePath.stream().filter(f -> f.contains(tradingDay)).toList();
                    if(CollectionUtils.isEmpty(tradingDayPath)) {
                        return;
                    }

                    //加载数据构造hBar
                    List<Future<Bar>> futures = Lists.newLinkedList();
                    for (String p : tradingDayPath) {
                        futures.add(ioExecutor.submit(() -> {
                            List<Bar> mBars = FileUtils.load(p);
                            return buildBar(mBars, Interval.TAIL);
                        }));
                    }
                    List<Bar> batch = ThreadUtils.waitResult(futures).stream().filter(Objects::nonNull).toList();

                    if(CollectionUtils.isEmpty(batch)) {
                        return;
                    }

                    for (Strategy strategy : strategyList) {

                        for (Bar tBar : batch) {
                            dispatchExecutor.submit(() -> {
                                try {
                                    strategy.onBar(tBar);
                                } catch (Throwable t) {
                                    String errMsg = "strategy onBar error,tBar:%s,cause:%s".formatted(JSON.toJSONString(tBar), t.getMessage());
                                    log.error(errMsg, t);
                                }
                            });
                        }

                        dispatchExecutor.submit(() -> {
                            try {
                                strategy.onBatch(batch);
                            } catch (Throwable t) {
                                String errMsg = "strategy onBatch error,interval:%s,cause:%s".formatted(Interval.TAIL.name(), t.getMessage());
                                log.error(errMsg, t);
                            }
                        });
                    }
                } catch (Throwable t) {
                    log.error("tBarTask error", t);
                }

            }
        };

    }

    @Override
    public void init() {
        if (init) {
            return;
        }

        //创建mBar的文件夹
        File mBarDir = new File(mBarPath);
        if(!mBarDir.exists()) {
            mBarDir.mkdirs();
        }

        ioExecutor = initIoExecutor();
        dispatchExecutor = initDispatchExecutor();
        timer = new Timer();

        LocalDateTime nextMinute = LocalDateTime.now().plusMinutes(1).withSecond(2).withNano(0);
        timer.scheduleAtFixedRate(mBarTask(), TimeUtils.of(nextMinute), 1000 * 60);

        LocalDateTime nextHour = LocalDateTime.now().plusHours(1).withMinute(0).withSecond(5).withNano(0);
        timer.scheduleAtFixedRate(hBarTask(), TimeUtils.of(nextHour), 1000 * 60 * 60);

        LocalDateTime todayAtTail = LocalDateTime.now().withHour(14).withMinute(57).withSecond(10).withNano(0);
        timer.scheduleAtFixedRate(tBarTask(), TimeUtils.of(todayAtTail), 1000 * 60 * 60 * 24);

        //当日下午3点+10秒缓冲(等待分钟线全部生成完成)，
        LocalDateTime todayAt3PM = LocalDateTime.now().withHour(15).withMinute(0).withSecond(10).withNano(0);
        timer.scheduleAtFixedRate(dBarTask(), TimeUtils.of(todayAt3PM), 1000 * 60 * 60 * 24);


        //加载当前交易日下最后一次的成交量
        initLastVolumes();

        this.init = true;
        log.info("Dispatcher init success");



    }

    private ExecutorService initIoExecutor() {
        ThreadFactory threadFactory = new ThreadFactoryBuilder()
                .setNameFormat("io-pool-%d")
                .setUncaughtExceptionHandler((t, e) -> log.error("io exception", e)).build();

        int corePoolSize = Runtime.getRuntime().availableProcessors();
        int maximumPoolSize = corePoolSize * 2 + 1;
        return new ThreadPoolExecutor(corePoolSize,maximumPoolSize,300,TimeUnit.SECONDS,new LinkedBlockingDeque<>(),threadFactory);
    }

    private ExecutorService initDispatchExecutor() {
        ThreadFactory threadFactory = new ThreadFactoryBuilder()
                .setNameFormat("dispatch-pool-%d")
                .setUncaughtExceptionHandler((t, e) -> log.error("dispatch exception", e)).build();

        int corePoolSize = Runtime.getRuntime().availableProcessors();
        int maximumPoolSize = corePoolSize * 2 + 1;
        return new ThreadPoolExecutor(corePoolSize, maximumPoolSize, 300, TimeUnit.SECONDS, new LinkedBlockingDeque<>(), threadFactory);
    }

    @Override
    public void destroy() {
        if(timer != null) {
            this.timer.cancel();
        }
        if(ioExecutor != null) {
            ioExecutor.shutdown();
        }
        if(dispatchExecutor != null) {
            dispatchExecutor.shutdown();
        }

        ticketMap.clear();
        lastTicketMap.clear();
        lastVolumeMap.clear();
        lockMap.clear();

        log.info("Dispatcher destroy success");
    }

    private Bar buildBar(List<Ticket> tickets) {
        if (CollectionUtils.isEmpty(tickets)) {
            return null;
        }
        Bar bar = new Bar();
        bar.setTime(LocalDateTime.now());
        bar.setInterval(Interval.MINUTE);
        Ticket first = tickets.getFirst();
        Ticket last = tickets.getLast();
        bar.setTradingDay(first.getTradingDay());
        bar.setSymbol(first.getSymbol());
        bar.setExchange(first.getExchange());
        bar.setOpen(first.getLastPrice());
        bar.setClose(last.getLastPrice());

        int openInterest = last.getOpenInterest();
        bar.setOpenInterest(openInterest);
        //注意，因为这里计算的原因，尽量不要盘中启动。
        int priVolume = first.getPriVolume();
        if(priVolume == 0) {
            //尝试获取当前交易日的最后一分钟的交易量
            String localSymbol = localSymbol(first.getSymbol(),first.getExchange().name());
            priVolume = lastVolumeMap.getOrDefault(localSymbol,0);
        }

        int volume = last.getVolume() - priVolume;
        bar.setVolume(volume);
        double high = first.getLastPrice();
        double low = first.getLastPrice();
        for (Ticket ticket : tickets) {
            if (ticket.getLastPrice() > high) {
                high = ticket.getLastPrice();
            }
            if (ticket.getLastPrice() < low) {
                low = ticket.getLastPrice();
            }
        }
        bar.setHigh(high);
        bar.setLow(low);


        double avg = (bar.getOpen() + bar.getHigh() + bar.getLow() + bar.getClose()) / 4;
        double dev = avg * 0.1;
        boolean outlier = Math.abs(bar.getOpen() - avg) > dev
                || Math.abs(bar.getHigh() - avg) > dev
                || Math.abs(bar.getLow() - avg) > dev
                || Math.abs(bar.getClose() - avg) > dev;
        if (outlier) {
            log.error("outlier price bar:{},tickets:{}", JSON.toJSONString(bar), JSON.toJSONString(tickets));
        }
        return bar;
    }

    private Bar buildBar(List<Bar> bars,Interval interval) {
        if (CollectionUtils.isEmpty(bars)) {
            return null;
        }
        Bar bar = new Bar();
        bar.setTime(LocalDateTime.now());
        bar.setInterval(interval);
        Bar first = bars.getFirst();
        Bar last = bars.getLast();
        bar.setTradingDay(first.getTradingDay());
        bar.setSymbol(first.getSymbol());
        bar.setExchange(first.getExchange());
        bar.setOpen(first.getOpen());
        bar.setClose(last.getClose());

        int openInterest = last.getOpenInterest();
        bar.setOpenInterest(openInterest);

        int volume = 0;
        double high = first.getHigh();
        double low = first.getHigh();
        for (Bar b : bars) {
            if (b.getHigh() > high) {
                high = b.getHigh();
            }
            if (b.getLow() < low) {
                low = b.getLow();
            }
            volume += b.getVolume();
        }
        bar.setHigh(high);
        bar.setLow(low);
        bar.setVolume(volume);
        return bar;
    }

    private void initLastVolumes(){
        String tradingDay = TimeUtils.formatDate(App.instance().tradingDay());
        String filePath = mBarPath + File.separator + tradingDay;
        Map<String/*localSymbol*/,List<Bar>> mBarMap =  FileUtils.loadAll(filePath);
        if(MapUtils.isEmpty( mBarMap)){
            return;
        }

        mBarMap.forEach((localSymbol,mBars)->{
            if(CollectionUtils.isEmpty(mBars)){return;}
            Bar last = mBars.getLast();
            lastVolumeMap.put(last.getSymbol(),last.getVolume());
        });

    }




}
