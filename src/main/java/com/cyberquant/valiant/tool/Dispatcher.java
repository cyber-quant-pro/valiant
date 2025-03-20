package com.cyberquant.valiant.tool;

import com.cyberquant.valiant.LifeCycle;
import com.cyberquant.valiant.Strategy;
import com.cyberquant.valiant.type.Bar;
import com.cyberquant.valiant.type.Interval;
import com.cyberquant.valiant.type.Ticket;
import com.cyberquant.valiant.utils.TimeUtils;
import com.google.common.collect.Lists;
import com.google.common.eventbus.Subscribe;
import org.apache.commons.collections4.CollectionUtils;

import java.time.LocalDateTime;
import java.util.*;

/**
 * 功能：分发ticket/合成Bar并分发
 */
public class Dispatcher implements LifeCycle {

    private final List<Strategy> strategyList;

    private final Map<String/*symbol*/, List<Ticket>> ticketMap = new HashMap<>();

    private final Map<String/*symbol*/, List<Bar>> mBarMap = new HashMap<>();

    private final Map<String/*symbol*/, List<Bar>> hBarMap = new HashMap<>();

    private final Map<String/*symbol*/, List<Bar>> dBarMap = new HashMap<>();

    private final Timer timer = new Timer();


    public Dispatcher(List<Strategy> strategyList) {
        this.strategyList = strategyList;

        LocalDateTime nextMinute = LocalDateTime.now().plusMinutes(1).withSecond(1).withNano(0);
        timer.scheduleAtFixedRate(mBarTask(), TimeUtils.of(nextMinute), 1000 * 60);

        LocalDateTime nextHour = LocalDateTime.now().plusHours(1).withMinute(0).withSecond(5).withNano(0);
        timer.scheduleAtFixedRate(hBarTask(), TimeUtils.of(nextHour), 1000 * 60 * 60);

        //当日下午3点+10秒缓冲(等待分钟线全部生成完成)，
        LocalDateTime todayAt3PM = LocalDateTime.now().withHour(15).withMinute(0).withSecond(10).withNano(0);
        timer.scheduleAtFixedRate(dBarTask(), TimeUtils.of(todayAt3PM), 1000 * 60 * 60 * 24);

    }

    @Subscribe
    public void onTicket(Ticket ticket) {

        strategyList.forEach(strategy -> strategy.onTicket(ticket));

        synchronized (ticketMap) {
            if (ticketMap.containsKey(ticket.getSymbol())) {
                ticketMap.get(ticket.getSymbol()).add(ticket);
            } else {
                List<Ticket> tickets = Lists.newArrayList(ticket);
                ticketMap.put(ticket.getSymbol(), tickets);
            }
        }
    }

    public TimerTask mBarTask() {
        return new TimerTask() {
            @Override
            public void run() {
                synchronized (ticketMap){
                    ticketMap.forEach((k, v) -> {
                        if (CollectionUtils.isEmpty(v)) {
                            return;
                        }

                        List<Ticket> tickets = Lists.newArrayList(v);
                        v.clear();

                        Bar bar = new Bar();
                        bar.setTime(LocalDateTime.now());
                        bar.setInterval(Interval.MINUTE);
                        Ticket first = tickets.get(0);
                        Ticket last = tickets.get(tickets.size() - 1);
                        bar.setSymbol(first.getSymbol());
                        bar.setExchange(first.getExchange());
                        bar.setOpen(first.getLastPrice());
                        bar.setClose(last.getLastPrice());

                        long openInterest = tickets.get(tickets.size() - 1).getOpenInterest();
                        bar.setOpenInterest(openInterest);
                        long volume = last.getVolume() - first.getVolume();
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

                        if (mBarMap.containsKey(k)) {
                            mBarMap.get(k).add(bar);
                        } else {
                            mBarMap.put(k, Lists.newArrayList(bar));
                        }

                        strategyList.forEach(strategy -> strategy.onBar(bar));

                    });
                }

            }
        };
    }

    public TimerTask hBarTask() {
        return new TimerTask() {
            @Override
            public void run() {
                mBarMap.forEach((k, v) -> {
                    if (CollectionUtils.isEmpty(v)) {
                        return;
                    }

                    List<Bar> bars = Lists.newArrayList(v);
                    v.clear();

                    Bar bar = new Bar();
                    bar.setTime(LocalDateTime.now());
                    bar.setInterval(Interval.HOUR);

                    Bar first = bars.get(0);
                    Bar last = bars.get(bars.size() - 1);
                    bar.setSymbol(first.getSymbol());
                    bar.setExchange(first.getExchange());
                    bar.setOpen(first.getOpen());
                    bar.setClose(last.getClose());

                    long openInterest = last.getOpenInterest();
                    bar.setOpenInterest(openInterest);
                    long volume = 0;
                    double high = first.getHigh();
                    double low = first.getLow();
                    for (Bar b : bars) {
                        volume += b.getVolume();
                        if (b.getHigh() > high) {
                            high = b.getHigh();
                        }
                        if (b.getLow() < low) {
                            low = b.getLow();
                        }
                    }
                    bar.setVolume(volume);
                    bar.setHigh(high);
                    bar.setLow(low);


                    if (hBarMap.containsKey(k)) {
                        hBarMap.get(k).add(bar);
                    } else {
                        hBarMap.put(k, Lists.newArrayList(bar));
                    }

                    strategyList.forEach(strategy -> strategy.onBar(bar));
                });
            }
        };
    }

    public TimerTask dBarTask() {
        return new TimerTask() {
            @Override
            public void run() {
                hBarMap.forEach((k, v) -> {

                    if (CollectionUtils.isEmpty(v)) {
                        return;
                    }

                    List<Bar> bars = Lists.newArrayList(v);
                    v.clear();

                    Bar bar = new Bar();
                    bar.setTime(LocalDateTime.now());
                    bar.setInterval(Interval.DAY);

                    Bar first = bars.get(0);
                    Bar last = bars.get(bars.size() - 1);
                    bar.setSymbol(first.getSymbol());
                    bar.setExchange(first.getExchange());
                    bar.setOpen(first.getOpen());
                    bar.setClose(last.getClose());

                    long openInterest = last.getOpenInterest();
                    bar.setOpenInterest(openInterest);
                    long volume = 0;
                    double high = first.getHigh();
                    double low = first.getLow();
                    for (Bar b : bars) {
                        volume += b.getVolume();
                        if (b.getHigh() > high) {
                            high = b.getHigh();
                        }
                        if (b.getLow() < low) {
                            low = b.getLow();
                        }
                    }
                    bar.setVolume(volume);
                    bar.setHigh(high);
                    bar.setLow(low);


                    if (dBarMap.containsKey(k)) {
                        dBarMap.get(k).add(bar);
                    } else {
                        dBarMap.put(k, Lists.newArrayList(bar));
                    }

                    strategyList.forEach(strategy -> strategy.onBar(bar));
                });
            }
        };
    }

    @Override
    public void init() {

    }

    @Override
    public void destroy() {
        this.timer.cancel();
    }
}
