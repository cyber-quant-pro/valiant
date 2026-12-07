package com.cyberquant.valiant.tool;

import com.cyberquant.valiant.Strategy;
import com.cyberquant.valiant.type.Bar;
import com.cyberquant.valiant.type.BarType;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;

public class DispatcherFileCompatibilityTest {

    // Written by MinuteBarStore at f77b184 for FG609 bars starting at 10:00 and 10:01.
    private static final String BATCH_FILE = "20260716/batches/202607161000-202607161001-eeeee0e8.mbatch";
    private static final String BATCH_V3 = "VkJNMgAAAAMAAADoAAAAAgAIMjAyNjA3MTYABUZHNjA5AARDWkNFABAyMDI2LTA3"
        + "LTE2VDEwOjAwAAZNSU5VVEVAWQAAAAAAAEBZAAAAAAAAQFkAAAAAAABAWQAAAAAAAAAAAAoAAAAKAUDDiAAAAAAAQPhq"
        + "AAAAAAAAAABkAAAAAQAIMjAyNjA3MTYABUZHNjA5AARDWkNFABAyMDI2LTA3LTE2VDEwOjAxAAZNSU5VVEVAWUAAAA"
        + "AAAEBZQAAAAAAAQFlAAAAAAABAWUAAAAAAAAAAAAoAAAAUAUDDiAAAAAAAQQhqAAAAAAAAAABkAAAAAQAAAADu7uDo";
    private static final byte[] FIRST_CHECKPOINT = Base64.getDecoder().decode(
        "VkJDMQAAABAyMDI2LTA3LTE2VDEwOjAwAAAAAEUn07Q=");
    private static final byte[] SECOND_CHECKPOINT = Base64.getDecoder().decode(
        "VkJDMQAAABAyMDI2LTA3LTE2VDEwOjAxAAAAADIg4yI=");
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-07-16T02:02:00Z"), ZoneId.of("Asia/Shanghai"));

    @Rule
    public final TemporaryFolder temporaryFolder = new TemporaryFolder();

    @Test(timeout = 10_000)
    public void startupReadsOldBatchAndResumesAfterOldDeliveryCheckpoint() throws IOException {
        Path root = temporaryFolder.newFolder().toPath();
        Path journal = root.resolve("journal");
        Path batch = journal.resolve(BATCH_FILE);
        Path checkpoint = journal.resolve("checkpoints/delivery-MINUTE-20260716.checkpoint");
        Files.createDirectories(batch.getParent());
        Files.createDirectories(checkpoint.getParent());
        Files.write(batch, Base64.getDecoder().decode(BATCH_V3));
        Files.write(checkpoint, FIRST_CHECKPOINT);

        List<LocalDateTime> first = new ArrayList<>();
        List<LocalDateTime> second = new ArrayList<>();
        List<Strategy> strategies = List.of(observer(first, checkpoint), observer(second, checkpoint));
        restart(root, strategies);

        List<LocalDateTime> pendingMinute = List.of(LocalDateTime.of(2026, 7, 16, 10, 1));
        assertEquals(pendingMinute, first);
        assertEquals(pendingMinute, second);
        assertArrayEquals(SECOND_CHECKPOINT, Files.readAllBytes(checkpoint));

        first.clear();
        second.clear();
        restart(root, strategies);
        assertEquals(List.of(), first);
        assertEquals(List.of(), second);
        assertArrayEquals(SECOND_CHECKPOINT, Files.readAllBytes(checkpoint));
    }

    private static void restart(Path root, List<Strategy> strategies) {
        Dispatcher dispatcher = new Dispatcher(strategies, root, CLOCK);
        try {
            dispatcher.init();
        } finally {
            dispatcher.destroy();
        }
    }

    private static Strategy observer(List<LocalDateTime> times, Path checkpoint) {
        return new Strategy() {
            @Override
            public void onBar(Bar bar) {
                bar.setClose(-1D);
            }

            @Override
            public void onBatch(List<Bar> bars) {
                for (Bar bar : bars) {
                    if (bar.getType() == BarType.MINUTE) {
                        times.add(bar.getTime());
                        assertEquals("FG609", bar.getSymbol());
                        assertEquals(101D, bar.getClose(), 0D);
                        bar.setClose(-2D);
                        assertEquals(20, bar.getCumulativeVolume());
                        try {
                            assertArrayEquals(FIRST_CHECKPOINT, Files.readAllBytes(checkpoint));
                        } catch (IOException e) {
                            throw new UncheckedIOException(e);
                        }
                    }
                }
            }
        };
    }
}
