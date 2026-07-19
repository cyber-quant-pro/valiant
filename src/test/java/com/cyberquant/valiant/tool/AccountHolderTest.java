package com.cyberquant.valiant.tool;

import com.cyberquant.valiant.type.Direction;
import com.cyberquant.valiant.type.Exchange;
import com.cyberquant.valiant.type.Offset;
import com.cyberquant.valiant.type.Position;
import com.cyberquant.valiant.type.PositionType;
import com.cyberquant.valiant.type.Trade;
import org.junit.Test;

import java.util.List;

import static org.junit.Assert.assertEquals;

public class AccountHolderTest {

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
