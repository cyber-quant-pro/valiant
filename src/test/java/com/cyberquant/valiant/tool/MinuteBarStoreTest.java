package com.cyberquant.valiant.tool;

import com.cyberquant.valiant.type.Bar;
import com.cyberquant.valiant.type.BarType;
import com.cyberquant.valiant.type.Exchange;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;

public class MinuteBarStoreTest {

    @Rule
    public final TemporaryFolder temporaryFolder = new TemporaryFolder();

    @Test
    public void persistsBatchAndLoadsSortedDefensiveCopies() throws Exception {
        MinuteBarStore store = store();
        Bar later = bar("FG609", LocalDateTime.of(2026, 7, 16, 10, 1), 101D, 20);
        Bar earlier = bar("FG609", LocalDateTime.of(2026, 7, 16, 10, 0), 100D, 10);

        store.persistAll(List.of(later, earlier));
        Map<String, List<Bar>> restored = store.loadTradingDay("20260716");

        assertEquals(List.of(earlier.getTime(), later.getTime()),
            restored.get("FG609").stream().map(Bar::getTime).toList());
        restored.get("FG609").getFirst().setClose(-1D);
        assertEquals(100D, store.loadTradingDay("20260716").get("FG609").getFirst().getClose(), 0D);
    }

    @Test
    public void duplicateWriteIsIdempotentButConflictingBarIsRejected() throws Exception {
        MinuteBarStore store = store();
        Bar original = bar("FG609", LocalDateTime.of(2026, 7, 16, 10, 0), 100D, 10);
        store.persistAll(List.of(original));
        store.persistAll(List.of(Bar.copyOf(original)));

        Bar conflict = Bar.copyOf(original);
        conflict.setClose(101D);
        conflict.setHigh(101D);

        assertThrows(IllegalStateException.class, () -> store.persistAll(List.of(conflict)));
    }

    @Test
    public void corruptedCommittedBatchFailsWholeTradingDayLoad() throws Exception {
        Path root = temporaryFolder.newFolder("corrupt-store").toPath();
        MinuteBarStore store = new MinuteBarStore(root);
        store.persistAll(List.of(bar("FG609", LocalDateTime.of(2026, 7, 16, 10, 0), 100D, 10)));
        Path batch;
        try (Stream<Path> paths = Files.list(root.resolve("20260716").resolve("batches"))) {
            batch = paths.findFirst().orElseThrow();
        }
        byte[] bytes = Files.readAllBytes(batch);
        bytes[bytes.length / 2] ^= 0x01;
        Files.write(batch, bytes);

        assertThrows(IllegalStateException.class,
            () -> new MinuteBarStore(root).loadTradingDay("20260716"));
    }

    @Test
    public void checkpointOnlyMovesForwardAndDetectsCorruption() throws Exception {
        Path root = temporaryFolder.newFolder("checkpoint-store").toPath();
        MinuteBarStore store = new MinuteBarStore(root);
        LocalDateTime first = LocalDateTime.of(2026, 7, 16, 10, 0);
        LocalDateTime later = first.plusMinutes(1);
        store.saveCheckpoint("delivery-MINUTE-20260716", later);
        store.saveCheckpoint("delivery-MINUTE-20260716", first);

        assertEquals(later, store.loadCheckpoint("delivery-MINUTE-20260716").orElseThrow());

        Path checkpoint = root.resolve("checkpoints").resolve("delivery-MINUTE-20260716.checkpoint");
        byte[] bytes = Files.readAllBytes(checkpoint);
        bytes[bytes.length - 1] ^= 0x01;
        Files.write(checkpoint, bytes);
        assertThrows(IllegalStateException.class,
            () -> new MinuteBarStore(root).loadCheckpoint("delivery-MINUTE-20260716"));
    }

    @Test
    public void invalidMinuteBarIsRejectedBeforeWriting() throws Exception {
        MinuteBarStore store = store();
        Bar invalid = bar("FG609", LocalDateTime.of(2026, 7, 16, 10, 0, 1), 100D, 10);

        assertThrows(IllegalArgumentException.class, () -> store.persistAll(List.of(invalid)));
    }

    @Test
    public void listsPersistedTradingDaysInOrder() throws Exception {
        MinuteBarStore store = store();
        Bar later = bar("FG609", LocalDateTime.of(2026, 7, 16, 10, 0), 100D, 10);
        Bar earlier = bar("FG609", LocalDateTime.of(2026, 7, 15, 10, 0), 99D, 5);
        earlier.setTradingDay("20260715");
        store.persistAll(List.of(later, earlier));

        assertEquals(List.of("20260715", "20260716"), store.listTradingDays());
    }

    private MinuteBarStore store() throws Exception {
        return new MinuteBarStore(temporaryFolder.newFolder().toPath());
    }

    static Bar bar(String symbol, LocalDateTime time, double price, int cumulativeVolume) {
        Bar bar = new Bar();
        bar.setTradingDay("20260716");
        bar.setSymbol(symbol);
        bar.setExchange(Exchange.CZCE);
        bar.setTime(time);
        bar.setType(BarType.MINUTE);
        bar.setOpen(price);
        bar.setHigh(price);
        bar.setLow(price);
        bar.setClose(price);
        bar.setVolume(10);
        bar.setCumulativeVolume(cumulativeVolume);
        bar.setOpenInterest(100);
        bar.setNewOpenInterest(1);
        return bar;
    }
}
