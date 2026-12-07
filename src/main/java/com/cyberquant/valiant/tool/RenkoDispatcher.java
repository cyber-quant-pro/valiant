package com.cyberquant.valiant.tool;

import com.cyberquant.valiant.App;
import com.cyberquant.valiant.LifeCycle;
import com.cyberquant.valiant.Strategy;
import com.cyberquant.valiant.logging.LogEvents;
import com.cyberquant.valiant.logging.LoggingContext;
import com.cyberquant.valiant.type.Bar;
import com.cyberquant.valiant.type.BarType;
import com.cyberquant.valiant.type.Tick;
import com.cyberquant.valiant.utils.FileUtils;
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

import static com.cyberquant.valiant.utils.SymbolUtils.localSymbol;

/**
 * 可选的价格变动 Bar 组件。调用方负责 {@link #init()}、提供行情和 {@link #destroy()}。
 * {@link #dispatch(Tick)} 向组件自己的线程池提交行情，{@link #onTick(Tick)} 在调用线程处理。
 */
@Slf4j
public class RenkoDispatcher implements LifeCycle {


    private volatile boolean init = false;

    //每波动0.5%,生成一个bar
    private final double range = 0.005;

    private final List<Strategy> strategyList;

    private final Map<String/*symbol*/, List<Tick>> tickMap = new ConcurrentHashMap<>();

    //每次接收到行情时写入
    private final Map<String/*symbol*/, Tick> lastTickMap = new ConcurrentHashMap<>();

    //服务初始化时写入
    private final Map<String/*symbol*/,Bar> lastBarMap = new ConcurrentHashMap<>();

    private final Map<String, Object> lockMap = new ConcurrentHashMap<>();

    private ExecutorService dispatchExecutor;

    private ExecutorService ioExecutor;

    private final String pc05BarPath = System.getProperty("user.home") + File.separator + ".valiant" + File.separator + App.instance().name() + File.separator + "data" + File.separator + "pc05Bar";


    public RenkoDispatcher(List<Strategy> strategyList) {
        this.strategyList = strategyList;
    }

    public void onTick(Tick tick) {

        LocalTime now = LocalTime.now();
        LocalTime tickTime = tick.getTime().toLocalTime();
        /*
         * 数据更新时间戳是非交易时间，而且毫秒时间戳也不正常。
         * 一般在开盘前提前登陆都会收到这样的垃圾数据，
         * 是因为CTP初始化时会先导入一条行情数据。
         * 有时日盘连上会重新再收到一次夜盘的行情数据，是因为CTP日盘初始化时会将夜盘的数据重新跑一遍，所以还会再推一遍夜盘行情数据。
         * 这些都是垃圾数据，需要清洗掉
         */
        if(Math.abs(tickTime.toSecondOfDay() - now.toSecondOfDay()) > 60) {
            //无效数据，忽略之
            return;
        }

        /*
         * 开盘集合竞价阶段，也会传过来tick，但是这些tick实际上没有成交量，
         * 也需要将其过滤掉
         */
        if(tick.getVolume()<=0){
            //无效数据，忽略之
            return;
        }

        /*
         * 经过线上观察发现，没有成交的时候，也会发一些tick过来，此时他的lastPrice会非常小，但是数值
         * 也没有办法确定，但是肯定小于1，这样的数据也是垃圾数据，需要过滤掉
         */
        if (tick.getLastPrice() < 1) {
            //无效数据，忽略之
            return;
        }


        Object lock = lockMap.computeIfAbsent(tick.getSymbol(), s -> new Object());
        synchronized (lock) {
            Tick lastTick = lastTickMap.get(tick.getSymbol());
            //bug fix:相差一秒内就算，以兼容服务器重启的情况。在低成交的情况下，也是可以兼容的。
            if (lastTick != null && Duration.between(tick.getTime(), lastTick.getTime()).toSeconds() < 1) {
                tick.setPrevVolume(lastTick.getVolume());
                tick.setPrevOpenInterest(lastTick.getOpenInterest());
            }
            lastTickMap.put(tick.getSymbol(), tick);

            if (tickMap.containsKey(tick.getSymbol())) {
                tickMap.get(tick.getSymbol()).add(tick);
            } else {
                List<Tick> ticks = Lists.newLinkedList();
                ticks.add(tick);
                tickMap.put(tick.getSymbol(), ticks);
            }

            double lastPrice = tick.getLastPrice();
            if (lastBarMap.containsKey(tick.getSymbol())) {
                double prevPrice = lastTickMap.containsKey(tick.getSymbol()) ? lastTickMap.get(tick.getSymbol()).getLastPrice() : lastBarMap.containsKey(tick.getSymbol()) ? lastBarMap.get(tick.getSymbol()).getClose() : 0;

                if (Math.abs(prevPrice - lastPrice) > prevPrice * range) {
                    //1.构建bar
                    Bar bar = buildBar(tickMap.get(tick.getSymbol()));
                    tickMap.get(tick.getSymbol()).clear();
                    lastBarMap.put(bar.getSymbol(), bar);

                    //2.分发bar
                    strategyList.forEach(strategy -> strategy.onBar(bar));

                    //3.将bar写回至文件
                    String symbol = bar.getSymbol();
                    String exchangeCode = bar.getExchange().name();
                    ioExecutor.submit(() -> {
                        Path path = Paths.get(pc05BarPath, localSymbol(symbol, exchangeCode) + ".csv");
                        FileUtils.append(path.toString(), bar);
                    });
                }
            }
        }
    }

    public void dispatch(Tick tick) {
        if (!init) {
            return;
        }
        dispatchExecutor.submit(() -> {
            onTick(tick);
        });
    }

    @Override
    public void init() {
        if (init) {
            return;
        }

        //创建mBar的文件夹
        File mBarDir = new File(pc05BarPath);
        if(!mBarDir.exists()) {
            mBarDir.mkdirs();
        }
        dispatchExecutor = initDispatchExecutor();
        ioExecutor = initIoExecutor();

        //加载当前交易日下最后一分钟的bar
        initLastBars();

        this.init = true;

    }

    private ExecutorService initDispatchExecutor() {
        ThreadFactory delegate = new ThreadFactoryBuilder()
                .setNameFormat("renko-dispatch-pool-%d")
                .setUncaughtExceptionHandler((t, e) -> log.error("dispatch exception", e)).build();
        ThreadFactory threadFactory = runnable -> delegate.newThread(LoggingContext.wrap(runnable));

        int corePoolSize = Runtime.getRuntime().availableProcessors();
        int maximumPoolSize = corePoolSize * 2 + 1;
        return new ThreadPoolExecutor(corePoolSize, maximumPoolSize, 300, TimeUnit.SECONDS, new LinkedBlockingDeque<>(), threadFactory);
    }

    private ExecutorService initIoExecutor() {
        ThreadFactory delegate = new ThreadFactoryBuilder()
                .setNameFormat("renko-io-pool-%d")
                .setUncaughtExceptionHandler((t, e) -> log.error("io exception", e)).build();
        ThreadFactory threadFactory = runnable -> delegate.newThread(LoggingContext.wrap(runnable));

        int corePoolSize = Runtime.getRuntime().availableProcessors();
        int maximumPoolSize = corePoolSize * 2 + 1;
        return new ThreadPoolExecutor(corePoolSize,maximumPoolSize,300,TimeUnit.SECONDS,new LinkedBlockingDeque<>(),threadFactory);
    }

    @Override
    public void destroy() {
        init = false;
        if(dispatchExecutor != null) {
            shutdownExecutor(dispatchExecutor, "renko dispatch executor");
            dispatchExecutor = null;
        }
        if(ioExecutor != null) {
            shutdownExecutor(ioExecutor, "renko io executor");
            ioExecutor = null;
        }

        tickMap.clear();
        lockMap.clear();

        log.info("Dispatcher destroy success");
    }

    private static void shutdownExecutor(ExecutorService executor, String name) {
        executor.shutdownNow();
        try {
            if (!executor.awaitTermination(5, TimeUnit.SECONDS)) {
                log.warn("{} did not terminate within timeout", name);
            }
        } catch (InterruptedException e) {
            executor.shutdownNow();
            Thread.currentThread().interrupt();
            log.warn("interrupted while shutting down {}", name, e);
        }
    }

    private Bar buildBar(List<Tick> ticks) {
        if (CollectionUtils.isEmpty(ticks)) {
            return null;
        }
        Bar bar = new Bar();
        bar.setTime(LocalDateTime.now());
        bar.setType(BarType.PRICE_CHANGE_05);
        Tick first = ticks.getFirst();
        Tick last = ticks.getLast();
        bar.setTradingDay(first.getTradingDay());
        bar.setSymbol(first.getSymbol());
        bar.setExchange(first.getExchange());
        bar.setOpen(first.getLastPrice());
        bar.setClose(last.getLastPrice());

        //注意，因为这里计算的原因，尽量不要盘中启动。
        Bar lastBar = lastBarMap.get(first.getSymbol());

        int prevVolume = first.getPrevVolume() != 0 ? first.getPrevVolume() : lastBar != null ? lastBar.getVolume() : 0;
        int volume = last.getVolume() - prevVolume;
        bar.setVolume(volume);
        bar.setCumulativeVolume(last.getVolume());

        int prevOpenInterest = first.getPrevOpenInterest() != 0 ? first.getPrevOpenInterest() : lastBar != null ? lastBar.getOpenInterest() : 0;
        if (prevOpenInterest == 0) {
            prevOpenInterest = first.getOpenInterest();
        }
        bar.setOpenInterest(last.getOpenInterest());
        int newOpenInterest = last.getOpenInterest() - prevOpenInterest;
        bar.setNewOpenInterest(newOpenInterest);

        double high = first.getLastPrice();
        double low = first.getLastPrice();
        for (Tick tick : ticks) {
            if (tick.getLastPrice() > high) {
                high = tick.getLastPrice();
            }
            if (tick.getLastPrice() < low) {
                low = tick.getLastPrice();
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
            log.error("event={} symbol={} tickCount={}", LogEvents.MARKET_DATA_OUTLIER, bar.getSymbol(), ticks.size());
        }
        return bar;
    }

    private void initLastBars(){
        Map<String/*localSymbol*/,List<Bar>> pc05BarMap =  FileUtils.loadAll(pc05BarPath,BarType.PRICE_CHANGE_05);
        if(MapUtils.isEmpty( pc05BarMap)){
            return;
        }

        pc05BarMap.forEach((localSymbol,pc05Bars)->{
            if(CollectionUtils.isEmpty(pc05Bars)){return;}
            Bar last = pc05Bars.getLast();
            lastBarMap.put(last.getSymbol(),last);
        });
    }

}
