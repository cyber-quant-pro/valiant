package com.cyberquant.valiant.tool;

import com.alibaba.fastjson2.JSONObject;
import com.cyberquant.valiant.Action;
import com.cyberquant.valiant.App;
import com.cyberquant.valiant.adapter.MdApi;
import com.cyberquant.valiant.adapter.TdApi;
import com.cyberquant.valiant.type.Account;
import com.cyberquant.valiant.type.Direction;
import com.cyberquant.valiant.type.Exchange;
import com.cyberquant.valiant.type.Offset;
import com.cyberquant.valiant.type.Position;
import com.cyberquant.valiant.type.PositionType;
import com.cyberquant.valiant.type.Trade;
import org.junit.Test;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.time.LocalTime;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class AccountHolderTest {

    @Test
    public void oldRefreshCannotOverwriteTheNextSession() throws Exception {
        AccountHolder holder = new AccountHolder(3600);
        App owner = App.useConfig("refresh-owner", new JSONObject());
        holder.init();
        ScheduledExecutorService oldWorker = worker(holder);
        oldWorker.submit(() -> {}).get(2, TimeUnit.SECONDS);
        App replacement = App.useConfig("replacement", new JSONObject());
        CountDownLatch lastQuery = new CountDownLatch(1);
        CompletableFuture<Void> release = new CompletableFuture<>();
        TdApi td = new TdApi(owner) {
            @Override public boolean isSessionReady() { return true; }
            @Override public CompletableFuture<String> qryTradingAccount() {
                return CompletableFuture.completedFuture("""
                    {"accountID":"owner","balance":100,"currMargin":20,"available":80}
                    """);
            }
            @Override public CompletableFuture<String> qryInvestorPosition(String symbol) {
                return CompletableFuture.completedFuture(null);
            }
            @Override public CompletableFuture<String> qryInvestorPositionDetail(String symbol) {
                lastQuery.countDown();
                release.join();
                return CompletableFuture.completedFuture(null);
            }
        };
        Constructor<Action> constructor = Action.class.getDeclaredConstructor(App.class, MdApi.class, TdApi.class);
        constructor.setAccessible(true);
        Action action = constructor.newInstance(owner, null, td);
        Field ownerAction = App.class.getDeclaredField("action");
        ownerAction.setAccessible(true);
        LocalTime tradingTime = LocalTime.of(9, 30);
        try {
            ownerAction.set(owner, action);
            Future<?> lateRefresh = oldWorker.submit(() -> holder.refreshFromBroker(oldWorker, tradingTime));
            assertTrue(lastQuery.await(4, TimeUnit.SECONDS));
            holder.destroy();
            ownerAction.set(owner, null);
            holder.init();
            ScheduledExecutorService newWorker = worker(holder);
            newWorker.submit(() -> {}).get(2, TimeUnit.SECONDS);
            holder.reconcile(new Account("new snapshot", 300, 0, 300), List.of(
                Position.builder().symbol("IF2607").volume(3).build()), List.of());
            release.complete(null);
            lateRefresh.get(2, TimeUnit.SECONDS);
            assertEquals("new snapshot", holder.getAccount().getAccountId());
            assertEquals(3, holder.getPositions("IF2607").getFirst().getVolume());

            ownerAction.set(owner, action);
            holder.refreshFromBroker(newWorker, tradingTime);
            assertEquals("owner", holder.getAccount().getAccountId());
        } finally {
            release.complete(null);
            holder.destroy();
            td.destroy();
            owner.stop();
            replacement.stop();
        }
    }

    private static ScheduledExecutorService worker(AccountHolder holder) throws Exception {
        Field field = AccountHolder.class.getDeclaredField("scheduler");
        field.setAccessible(true);
        return (ScheduledExecutorService) field.get(holder);
    }

    @Test
    public void cacheChangesOnlyWhenConfirmedTradeIsApplied() {
        AccountHolder holder = new AccountHolder(300);
        Position brokerPosition = Position.builder().symbol("IF2607").exchange(Exchange.CFFEX)
            .positionType(PositionType.LONG).volume(2).tdVolume(1).ydVolume(1).build();
        holder.reconcile(null, List.of(brokerPosition), List.of());

        holder.applyTrade(trade(Direction.SELL, Offset.CLOSE, 1, "close-1"));
        assertEquals(1, holder.getPositions("IF2607").getFirst().getVolume());

        holder.applyTrade(trade(Direction.BUY, Offset.OPEN, 2, "open-1"));
        assertEquals(3, holder.getPositions("IF2607").getFirst().getVolume());
        assertEquals("reconciliation must defensively copy broker objects", 2, brokerPosition.getVolume());
    }

    @Test
    public void closeVolumeIsDistributedWithoutDoubleDecrement() {
        AccountHolder holder = new AccountHolder(300);
        holder.reconcile(null, List.of(
            Position.builder().symbol("IF2607").exchange(Exchange.CFFEX).positionType(PositionType.LONG)
                .volume(1).build(),
            Position.builder().symbol("IF2607").exchange(Exchange.CFFEX).positionType(PositionType.LONG)
                .volume(2).build()), List.of());

        holder.applyTrade(trade(Direction.SELL, Offset.CLOSE, 2, "close-2"));

        int remaining = holder.getPositions("IF2607").stream().mapToInt(Position::getVolume).sum();
        assertEquals(1, remaining);
    }

    private static Trade trade(Direction direction, Offset offset, int volume, String tradeId) {
        return Trade.builder().tradeId(tradeId).symbol("IF2607").exchange(Exchange.CFFEX)
            .direction(direction).offset(offset).price(4_000).volume(volume).build();
    }
}
