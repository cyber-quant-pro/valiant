package com.cyberquant.valiant.tool;

import com.cyberquant.valiant.type.Bar;
import com.cyberquant.valiant.type.BarType;
import com.cyberquant.valiant.type.Exchange;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.zip.CRC32;

/**
 * 分钟 Bar 权威批次日志。
 *
 * <p>同一交易日的一次窗口提交写入一个校验和批次文件，只执行一次 fsync。临时文件在同目录完成 fsync 后
 * 使用强制原子 rename，并对父目录 fsync；文件系统不支持这些语义时严格失败，不静默降级。</p>
 */
public final class MinuteBarStore {

    private static final int MAGIC = 0x56424D32;

    private static final int FORMAT_VERSION = 3;

    private static final int LEGACY_FORMAT_VERSION = 2;

    private static final int CHECKPOINT_MAGIC = 0x56424331;

    private static final int MAX_BATCH_BYTES = 64 * 1024 * 1024;

    private static final int MAX_BATCH_BARS = 1_000_000;

    private static final String BATCH_DIRECTORY = "batches";

    private static final String BATCH_FILE_SUFFIX = ".mbatch";

    private static final String CHECKPOINT_DIRECTORY = "checkpoints";

    private static final String CHECKPOINT_FILE_SUFFIX = ".checkpoint";

    private static final String TEMP_FILE_SUFFIX = ".tmp";

    private static final DateTimeFormatter WINDOW_FORMATTER = DateTimeFormatter.ofPattern("yyyyMMddHHmm");

    private static final Comparator<Bar> BAR_ORDER = Comparator.comparing(Bar::getTradingDay)
        .thenComparing(Bar::getSymbol).thenComparing(Bar::getTime);

    private final Path root;

    private final Map<BarId, Bar> committedBars = new HashMap<>();

    /**
     * 创建分钟 Bar 日志。
     *
     * @param root 日志根目录
     */
    public MinuteBarStore(Path root) {
        this.root = root;
    }

    /**
     * 原子、幂等持久化一批分钟 Bar。
     *
     * @param bars 待提交 Bar
     */
    public synchronized void persistAll(List<Bar> bars) {
        if (bars == null || bars.isEmpty()) {
            return;
        }
        Map<String, List<Bar>> byTradingDay = bars.stream().map(Bar::copyOf).peek(MinuteBarStore::validateBar)
            .sorted(BAR_ORDER).collect(Collectors.groupingBy(Bar::getTradingDay, TreeMap::new, Collectors.toList()));
        for (List<Bar> tradingDayBars : byTradingDay.values()) {
            persistTradingDayBatch(tradingDayBars);
        }
    }

    /**
     * 严格加载交易日全部分钟 Bar。任一批次损坏或同一幂等键冲突时整体失败。
     *
     * @param tradingDay 交易日，格式 yyyyMMdd
     * @return 按合约分组且按事件时间排序的 Bar
     */
    public synchronized Map<String, List<Bar>> loadTradingDay(String tradingDay) {
        String safeTradingDay = validatePathPart(tradingDay, "tradingDay");
        Path batchRoot = root.resolve(safeTradingDay).resolve(BATCH_DIRECTORY);
        if (!Files.exists(batchRoot)) {
            return Map.of();
        }

        Map<BarId, Bar> loaded = new HashMap<>();
        try (Stream<Path> paths = Files.list(batchRoot)) {
            List<Path> batchPaths = paths.filter(Files::isRegularFile)
                .filter(path -> path.getFileName().toString().endsWith(BATCH_FILE_SUFFIX)).sorted().toList();
            for (Path path : batchPaths) {
                for (Bar bar : readBatch(path)) {
                    if (!safeTradingDay.equals(bar.getTradingDay())) {
                        throw new IllegalStateException("batch path and trading day mismatch: " + path);
                    }
                    putWithoutConflict(loaded, bar, path.toString());
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException("failed to scan minute bar store: " + batchRoot, e);
        }

        committedBars.putAll(loaded);
        Map<String, List<Bar>> result = new HashMap<>();
        loaded.values().stream().sorted(BAR_ORDER).forEach(bar ->
            result.computeIfAbsent(bar.getSymbol(), ignored -> new ArrayList<>()).add(Bar.copyOf(bar)));
        return result;
    }

    /**
     * 列出权威日志中已有的交易日，用于跨交易日崩溃恢复。
     *
     * @return 按日期升序排列的交易日
     */
    public synchronized List<String> listTradingDays() {
        if (!Files.exists(root)) {
            return List.of();
        }
        try (Stream<Path> paths = Files.list(root)) {
            return paths.filter(Files::isDirectory).map(path -> path.getFileName().toString())
                .filter(name -> name.matches("\\d{8}"))
                .filter(name -> Files.isDirectory(root.resolve(name).resolve(BATCH_DIRECTORY)))
                .sorted().toList();
        } catch (IOException e) {
            throw new UncheckedIOException("failed to list minute bar trading days: " + root, e);
        }
    }

    /**
     * 从批次内容读取交易日最后一个已提交分钟，避免批次文件名与实际时间范围不一致导致恢复跳过。
     *
     * @param tradingDay 交易日
     * @return 最后分钟，不存在时为空
     */
    public synchronized Optional<LocalDateTime> latestStoredMinute(String tradingDay) {
        String safeTradingDay = validatePathPart(tradingDay, "tradingDay");
        Path batchRoot = root.resolve(safeTradingDay).resolve(BATCH_DIRECTORY);
        if (!Files.exists(batchRoot)) {
            return Optional.empty();
        }
        try (Stream<Path> paths = Files.list(batchRoot)) {
            return paths.filter(Files::isRegularFile)
                .filter(path -> path.getFileName().toString().endsWith(BATCH_FILE_SUFFIX)).flatMap(path ->
                    readBatch(path).stream()).map(Bar::getTime).max(LocalDateTime::compareTo);
        } catch (IOException e) {
            throw new UncheckedIOException("failed to inspect latest minute bar: " + batchRoot, e);
        }
    }

    /**
     * 原子保存 Strategy 已全部完成的 Bar 窗口位点。
     *
     * @param key 位点名称
     * @param time 已完成窗口时间
     */
    public synchronized void saveCheckpoint(String key, LocalDateTime time) {
        String safeKey = validatePathPart(key, "checkpoint key");
        Optional<LocalDateTime> current = loadCheckpoint(safeKey);
        if (current.isPresent() && !current.get().isBefore(time)) {
            return;
        }
        byte[] body = time.toString().getBytes(StandardCharsets.UTF_8);
        long checksum = checksum(body);
        Path directory = root.resolve(CHECKPOINT_DIRECTORY);
        Path target = directory.resolve(safeKey + CHECKPOINT_FILE_SUFFIX);
        createDirectories(directory);
        Path temporary = target.resolveSibling(target.getFileName() + "." + UUID.randomUUID() + TEMP_FILE_SUFFIX);
        try {
            writeCheckpointAndForce(temporary, body, checksum);
            Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            forceDirectoryHierarchy(directory);
        } catch (IOException e) {
            throw new UncheckedIOException("failed to save bar delivery checkpoint: " + target, e);
        } finally {
            try {
                Files.deleteIfExists(temporary);
            } catch (IOException ignored) {
                // 临时文件不参与读取；保留原始位点异常。
            }
        }
    }

    /**
     * 严格加载 Bar 投递位点。
     *
     * @param key 位点名称
     * @return 位点，不存在时为空
     */
    public synchronized Optional<LocalDateTime> loadCheckpoint(String key) {
        String safeKey = validatePathPart(key, "checkpoint key");
        Path target = root.resolve(CHECKPOINT_DIRECTORY).resolve(safeKey + CHECKPOINT_FILE_SUFFIX);
        if (!Files.exists(target)) {
            return Optional.empty();
        }
        try (DataInputStream input = new DataInputStream(new BufferedInputStream(Files.newInputStream(target)))) {
            if (input.readInt() != CHECKPOINT_MAGIC) {
                throw new IllegalStateException("invalid checkpoint magic: " + target);
            }
            int bodyLength = input.readInt();
            if (bodyLength <= 0 || bodyLength > 1_024) {
                throw new IllegalStateException("invalid checkpoint length: " + target);
            }
            byte[] body = input.readNBytes(bodyLength);
            long storedChecksum = input.readLong();
            if (body.length != bodyLength || storedChecksum != checksum(body) || input.read() != -1) {
                throw new IllegalStateException("invalid checkpoint checksum: " + target);
            }
            return Optional.of(LocalDateTime.parse(new String(body, StandardCharsets.UTF_8)));
        } catch (IOException e) {
            throw new UncheckedIOException("failed to load bar delivery checkpoint: " + target, e);
        }
    }

    private void persistTradingDayBatch(List<Bar> bars) {
        for (Bar bar : bars) {
            Bar existing = committedBars.get(BarId.of(bar));
            if (existing != null && !existing.equals(bar)) {
                throw new IllegalStateException("minute bar idempotency conflict: " + BarId.of(bar));
            }
        }
        List<Bar> newBars = bars.stream().filter(bar -> !committedBars.containsKey(BarId.of(bar))).toList();
        if (newBars.isEmpty()) {
            return;
        }

        byte[] body = serializeBatch(newBars);
        long checksum = checksum(body);
        Path target = batchPath(newBars, checksum);
        if (Files.exists(target)) {
            List<Bar> stored = readBatch(target);
            if (!stored.equals(newBars)) {
                throw new IllegalStateException("minute bar batch conflict: " + target);
            }
            forceDirectoryHierarchy(target.getParent());
            newBars.forEach(bar -> committedBars.put(BarId.of(bar), Bar.copyOf(bar)));
            return;
        }

        createDirectories(target.getParent());
        Path temporary = target.resolveSibling(target.getFileName() + "." + UUID.randomUUID() + TEMP_FILE_SUFFIX);
        try {
            writeAndForce(temporary, body, checksum);
            Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE);
            forceDirectoryHierarchy(target.getParent());
            List<Bar> stored = readBatch(target);
            if (!stored.equals(newBars)) {
                throw new IllegalStateException("minute bar verification failed after commit: " + target);
            }
            newBars.forEach(bar -> committedBars.put(BarId.of(bar), Bar.copyOf(bar)));
        } catch (IOException e) {
            throw new UncheckedIOException("failed to persist minute bar batch: " + target, e);
        } finally {
            try {
                Files.deleteIfExists(temporary);
            } catch (IOException ignored) {
                // 临时文件后缀不会被加载；保留原始持久化异常。
            }
        }
    }

    private Path batchPath(List<Bar> bars, long checksum) {
        Bar first = bars.getFirst();
        LocalDateTime firstMinute = bars.stream().map(Bar::getTime).min(LocalDateTime::compareTo).orElseThrow();
        LocalDateTime lastMinute = bars.stream().map(Bar::getTime).max(LocalDateTime::compareTo).orElseThrow();
        String tradingDay = validatePathPart(first.getTradingDay(), "tradingDay");
        String filename = WINDOW_FORMATTER.format(firstMinute) + "-" + WINDOW_FORMATTER.format(lastMinute)
            + "-" + Long.toUnsignedString(checksum, 16) + BATCH_FILE_SUFFIX;
        return root.resolve(tradingDay).resolve(BATCH_DIRECTORY).resolve(filename);
    }

    private static byte[] serializeBatch(List<Bar> bars) {
        try (ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            DataOutputStream output = new DataOutputStream(new BufferedOutputStream(bytes))) {
            output.writeInt(bars.size());
            for (Bar bar : bars) {
                output.writeUTF(bar.getTradingDay());
                output.writeUTF(bar.getSymbol());
                output.writeUTF(bar.getExchange().name());
                output.writeUTF(bar.getTime().toString());
                output.writeUTF(bar.getType().name());
                output.writeDouble(bar.getOpen());
                output.writeDouble(bar.getHigh());
                output.writeDouble(bar.getLow());
                output.writeDouble(bar.getClose());
                output.writeInt(bar.getVolume());
                output.writeInt(bar.getCumulativeVolume());
                output.writeBoolean(bar.isTurnoverAvailable());
                output.writeDouble(bar.getTurnover());
                output.writeDouble(bar.getCumulativeTurnover());
                output.writeInt(bar.getOpenInterest());
                output.writeInt(bar.getNewOpenInterest());
            }
            output.flush();
            return bytes.toByteArray();
        } catch (IOException e) {
            throw new UncheckedIOException("failed to serialize minute bar batch", e);
        }
    }

    private static void writeAndForce(Path path, byte[] body, long checksum) throws IOException {
        try (FileChannel channel = FileChannel.open(path, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
            DataOutputStream output = new DataOutputStream(new BufferedOutputStream(Channels.newOutputStream(channel)))) {
            output.writeInt(MAGIC);
            output.writeInt(FORMAT_VERSION);
            output.writeInt(body.length);
            output.write(body);
            output.writeLong(checksum);
            output.flush();
            channel.force(true);
        }
    }

    private static void writeCheckpointAndForce(Path path, byte[] body, long checksum) throws IOException {
        try (FileChannel channel = FileChannel.open(path, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
            DataOutputStream output = new DataOutputStream(new BufferedOutputStream(Channels.newOutputStream(channel)))) {
            output.writeInt(CHECKPOINT_MAGIC);
            output.writeInt(body.length);
            output.write(body);
            output.writeLong(checksum);
            output.flush();
            channel.force(true);
        }
    }

    private static List<Bar> readBatch(Path path) {
        try (DataInputStream input = new DataInputStream(new BufferedInputStream(Files.newInputStream(path)))) {
            if (input.readInt() != MAGIC) {
                throw new IllegalStateException("invalid minute bar magic: " + path);
            }
            int version = input.readInt();
            if (version != FORMAT_VERSION && version != LEGACY_FORMAT_VERSION) {
                throw new IllegalStateException("unsupported minute bar version " + version + ": " + path);
            }
            int bodyLength = input.readInt();
            if (bodyLength <= 0 || bodyLength > MAX_BATCH_BYTES) {
                throw new IllegalStateException("invalid minute bar batch length: " + path);
            }
            byte[] body = input.readNBytes(bodyLength);
            if (body.length != bodyLength) {
                throw new EOFException("truncated minute bar batch body");
            }
            long storedChecksum = input.readLong();
            if (storedChecksum != checksum(body) || input.read() != -1) {
                throw new IllegalStateException("minute bar checksum or trailing bytes invalid: " + path);
            }
            String checksumToken = "-" + Long.toUnsignedString(storedChecksum, 16) + BATCH_FILE_SUFFIX;
            if (!path.getFileName().toString().endsWith(checksumToken)) {
                throw new IllegalStateException("minute bar filename checksum mismatch: " + path);
            }
            return deserializeBatch(body, path, version);
        } catch (EOFException e) {
            throw new IllegalStateException("truncated minute bar batch: " + path, e);
        } catch (IOException e) {
            throw new UncheckedIOException("failed to read minute bar batch: " + path, e);
        } catch (RuntimeException e) {
            throw new IllegalStateException("invalid minute bar batch: " + path, e);
        }
    }

    private static List<Bar> deserializeBatch(byte[] body, Path path, int version) throws IOException {
        try (DataInputStream input = new DataInputStream(new ByteArrayInputStream(body))) {
            int count = input.readInt();
            if (count <= 0 || count > MAX_BATCH_BARS) {
                throw new IllegalStateException("invalid minute bar count: " + path);
            }
            List<Bar> bars = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                Bar bar = new Bar();
                bar.setTradingDay(input.readUTF());
                bar.setSymbol(input.readUTF());
                bar.setExchange(Exchange.valueOf(input.readUTF()));
                bar.setTime(LocalDateTime.parse(input.readUTF()));
                bar.setType(BarType.valueOf(input.readUTF()));
                bar.setOpen(input.readDouble());
                bar.setHigh(input.readDouble());
                bar.setLow(input.readDouble());
                bar.setClose(input.readDouble());
                bar.setVolume(input.readInt());
                bar.setCumulativeVolume(input.readInt());
                if (version >= FORMAT_VERSION) {
                    bar.setTurnoverAvailable(input.readBoolean());
                    bar.setTurnover(input.readDouble());
                    bar.setCumulativeTurnover(input.readDouble());
                }
                bar.setOpenInterest(input.readInt());
                bar.setNewOpenInterest(input.readInt());
                validateBar(bar);
                bars.add(bar);
            }
            if (input.read() != -1) {
                throw new IllegalStateException("trailing bytes in minute bar body: " + path);
            }
            List<Bar> sorted = bars.stream().sorted(BAR_ORDER).toList();
            if (!bars.equals(sorted)) {
                throw new IllegalStateException("minute bar batch is not sorted: " + path);
            }
            return bars;
        }
    }

    private static long checksum(byte[] body) {
        CRC32 crc32 = new CRC32();
        crc32.update(body);
        return crc32.getValue();
    }

    private static void putWithoutConflict(Map<BarId, Bar> target, Bar bar, String source) {
        Bar previous = target.putIfAbsent(BarId.of(bar), Bar.copyOf(bar));
        if (previous != null && !previous.equals(bar)) {
            throw new IllegalStateException("minute bar conflict in " + source + ": " + BarId.of(bar));
        }
    }

    private static void createDirectories(Path directory) {
        try {
            Files.createDirectories(directory);
        } catch (IOException e) {
            throw new UncheckedIOException("failed to create minute bar directory: " + directory, e);
        }
    }

    private static void forceDirectory(Path directory) {
        try (FileChannel channel = FileChannel.open(directory, StandardOpenOption.READ)) {
            channel.force(true);
        } catch (IOException e) {
            // Windows does not allow opening directories through FileChannel. The batch files themselves
            // are still fsynced before the atomic move; only the POSIX directory fsync is unavailable.
            if (isWindows() && Files.isDirectory(directory)) {
                return;
            }
            throw new UncheckedIOException("file system cannot durably commit minute bar directory: " + directory, e);
        }
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).startsWith("windows");
    }

    private void forceDirectoryHierarchy(Path directory) {
        Path current = directory;
        while (current != null && current.startsWith(root)) {
            forceDirectory(current);
            current = current.getParent();
        }
        Path rootParent = root.getParent();
        if (rootParent != null) {
            forceDirectory(rootParent);
        }
    }

    private static void validateBar(Bar bar) {
        if (bar == null || bar.getType() != BarType.MINUTE || bar.getTime() == null || bar.getExchange() == null) {
            throw new IllegalArgumentException("minute bar identity is incomplete");
        }
        validatePathPart(bar.getTradingDay(), "tradingDay");
        validatePathPart(bar.getSymbol(), "symbol");
        if (bar.getTime().getSecond() != 0 || bar.getTime().getNano() != 0) {
            throw new IllegalArgumentException("minute bar time is not aligned: " + bar.getTime());
        }
        if (!Double.isFinite(bar.getOpen()) || !Double.isFinite(bar.getHigh()) || !Double.isFinite(bar.getLow())
            || !Double.isFinite(bar.getClose())) {
            throw new IllegalArgumentException("minute bar contains non-finite price");
        }
        if (bar.getHigh() < Math.max(bar.getOpen(), bar.getClose())
            || bar.getLow() > Math.min(bar.getOpen(), bar.getClose()) || bar.getVolume() < 0
            || bar.getCumulativeVolume() < 0 || !Double.isFinite(bar.getTurnover())
            || !Double.isFinite(bar.getCumulativeTurnover()) || bar.getTurnover() < 0
            || bar.getCumulativeTurnover() < 0) {
            throw new IllegalArgumentException("minute bar invariant violated");
        }
    }

    private static String validatePathPart(String value, String name) {
        if (value == null || !value.matches("[A-Za-z0-9._-]+")) {
            throw new IllegalArgumentException(name + " contains unsafe characters: " + value);
        }
        return value;
    }

    private record BarId(String tradingDay, String symbol, LocalDateTime time) {

        private static BarId of(Bar bar) {
            return new BarId(bar.getTradingDay(), bar.getSymbol(), bar.getTime());
        }
    }
}
