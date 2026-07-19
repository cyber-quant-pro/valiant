package com.cyberquant.valiant.management;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SecureDirectoryStream;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributeView;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * 安全读取单个 Valiant 实例日志目录。
 */
public final class LogFileService {

    public static final int DEFAULT_TAIL_LINES = 200;
    public static final int MAX_TAIL_LINES = 5_000;
    public static final int MAX_TAIL_BYTES = 4 * 1024 * 1024;

    private static final Pattern FILE_NAME_PATTERN = Pattern.compile("[A-Za-z0-9._-]{1,255}");

    private final Path logDirectory;

    public LogFileService(Path logDirectory) {
        this.logDirectory = Objects.requireNonNull(logDirectory, "logDirectory").toAbsolutePath().normalize();
    }

    /**
     * 列出当前实例下可读取的日志文件。
     *
     * @return 按修改时间倒序排列的文件元数据
     */
    public List<LogFileInfo> files() {
        rejectSymbolicLink(logDirectory, "log directory");
        if (!Files.isDirectory(logDirectory, LinkOption.NOFOLLOW_LINKS)) {
            return List.of();
        }
        try (Stream<Path> paths = Files.list(logDirectory)) {
            return paths.filter(this::isReadableLogFile).map(this::toInfo)
                .sorted(Comparator.comparing(LogFileInfo::modifiedAt).reversed()).toList();
        } catch (IOException e) {
            throw new LogFileException("failed to list log files", e);
        }
    }

    /**
     * 从文件尾部读取有界数量的文本行。
     *
     * @param fileName 当前日志目录中的文件名
     * @param lineCount 行数
     * @return 日志行
     */
    public List<String> tail(String fileName, int lineCount) {
        if (lineCount < 1 || lineCount > MAX_TAIL_LINES) {
            throw new IllegalArgumentException("lines must be between 1 and " + MAX_TAIL_LINES);
        }
        if (fileName.endsWith(".gz")) {
            throw new IllegalArgumentException("compressed logs cannot be tailed");
        }
        try (OpenedLogFile file = open(fileName)) {
            long size = file.size();
            int bytesToRead = Math.toIntExact(Math.min(size, MAX_TAIL_BYTES));
            long start = size - bytesToRead;
            ByteBuffer buffer = ByteBuffer.allocate(bytesToRead);
            while (buffer.hasRemaining() && file.read(buffer, start + buffer.position()) != -1) {
                // FileChannel may return a partial read.
            }
            buffer.flip();
            String content = StandardCharsets.UTF_8.decode(buffer).toString();
            return lastLines(content, lineCount, start > 0);
        } catch (IOException e) {
            throw new LogFileException("failed to tail log file", e);
        }
    }

    /**
     * 通过目录句柄原子打开日志，避免校验后文件被替换为符号链接。
     *
     * @param fileName 当前日志目录中的文件名
     * @return 已固定到当前 inode 的日志句柄
     */
    public OpenedLogFile open(String fileName) {
        validateFileName(fileName);
        rejectSymbolicLink(logDirectory, "log directory");
        DirectoryStream<Path> directory = null;
        SeekableByteChannel channel = null;
        try {
            directory = Files.newDirectoryStream(logDirectory);
            if (!(directory instanceof SecureDirectoryStream<Path> secureDirectory)) {
                directory.close();
                directory = null;
                return openWithVerifiedHandle(fileName);
            }
            Path relativeName = Path.of(fileName);
            BasicFileAttributeView attributeView = secureDirectory.getFileAttributeView(relativeName,
                BasicFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
            BasicFileAttributes attributes = attributeView == null ? null : attributeView.readAttributes();
            if (attributes == null || !attributes.isRegularFile()) {
                throw new LogFileNotFoundException(fileName);
            }
            channel = secureDirectory.newByteChannel(relativeName,
                java.util.Set.of(StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS));
            return new OpenedLogFile(fileName, secureDirectory, channel, identity(attributes));
        } catch (java.nio.file.NoSuchFileException e) {
            closeQuietly(channel, directory);
            throw new LogFileNotFoundException(fileName);
        } catch (IOException | RuntimeException e) {
            closeQuietly(channel, directory);
            if (e instanceof LogFileException logFileException) {
                throw logFileException;
            }
            throw new LogFileException("failed to open log file", e);
        }
    }

    /**
     * Windows does not expose {@link SecureDirectoryStream}. Verify the candidate before and after opening and keep
     * the opened handle, so a later rename or rollover cannot redirect an existing download/tail operation.
     */
    private OpenedLogFile openWithVerifiedHandle(String fileName) throws IOException {
        Path candidate = logDirectory.resolve(fileName).normalize();
        if (!Objects.equals(candidate.getParent(), logDirectory)) {
            throw new IllegalArgumentException("invalid log file name");
        }
        BasicFileAttributes before = Files.readAttributes(candidate, BasicFileAttributes.class,
            LinkOption.NOFOLLOW_LINKS);
        if (!before.isRegularFile() || Files.isSymbolicLink(candidate)) {
            throw new LogFileNotFoundException(fileName);
        }
        SeekableByteChannel channel = null;
        try {
            channel = Files.newByteChannel(candidate, java.util.Set.of(StandardOpenOption.READ,
                LinkOption.NOFOLLOW_LINKS));
            BasicFileAttributes after = Files.readAttributes(candidate, BasicFileAttributes.class,
                LinkOption.NOFOLLOW_LINKS);
            if (!after.isRegularFile() || Files.isSymbolicLink(candidate)
                || !Objects.equals(identity(before), identity(after))) {
                throw new LogFileException("log file changed while it was being opened", null);
            }
            return new OpenedLogFile(fileName, null, channel, identity(after));
        } catch (IOException | RuntimeException e) {
            closeQuietly(channel, null);
            throw e;
        }
    }

    private static Object identity(BasicFileAttributes attributes) {
        return attributes.fileKey() == null ? attributes.creationTime() : attributes.fileKey();
    }

    /**
     * 判断已打开文件是否仍是当前文件名指向的文件，用于识别日志轮转。
     *
     * @param file 已打开文件
     * @return 文件名是否仍指向同一文件
     */
    public boolean isCurrent(OpenedLogFile file) {
        Objects.requireNonNull(file, "file");
        try (OpenedLogFile current = open(file.fileName())) {
            return Objects.equals(file.fileKey(), current.fileKey()) && file.size() == current.size();
        } catch (LogFileNotFoundException e) {
            return false;
        } catch (IOException e) {
            throw new LogFileException("failed to compare current log file", e);
        }
    }

    private boolean isReadableLogFile(Path path) {
        String fileName = path.getFileName().toString();
        return FILE_NAME_PATTERN.matcher(fileName).matches() && isLogSuffix(fileName)
            && Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) && !Files.isSymbolicLink(path);
    }

    private LogFileInfo toInfo(Path path) {
        try {
            Instant modifiedAt = Files.getLastModifiedTime(path).toInstant();
            return new LogFileInfo(path.getFileName().toString(), Files.size(path), modifiedAt);
        } catch (IOException e) {
            throw new LogFileException("failed to inspect log file", e);
        }
    }

    private static List<String> lastLines(String content, int lineCount, boolean beginsMidFile) {
        String normalized = content.replace("\r\n", "\n").replace('\r', '\n');
        if (beginsMidFile) {
            int firstNewline = normalized.indexOf('\n');
            normalized = firstNewline < 0 ? "" : normalized.substring(firstNewline + 1);
        }
        String[] split = normalized.split("\n", -1);
        int end = split.length;
        if (end > 0 && split[end - 1].isEmpty()) {
            end--;
        }
        int start = Math.max(0, end - lineCount);
        List<String> lines = new ArrayList<>(end - start);
        for (int index = start; index < end; index++) {
            lines.add(split[index]);
        }
        return List.copyOf(lines);
    }

    private static void validateFileName(String fileName) {
        if (fileName == null || !FILE_NAME_PATTERN.matcher(fileName).matches() || !isLogSuffix(fileName)
            || ".".equals(fileName) || "..".equals(fileName)) {
            throw new IllegalArgumentException("invalid log file name");
        }
    }

    private static boolean isLogSuffix(String fileName) {
        return fileName.endsWith(".log") || fileName.endsWith(".log.gz");
    }

    private static void rejectSymbolicLink(Path path, String description) {
        if (Files.isSymbolicLink(path)) {
            throw new IllegalArgumentException(description + " must not be a symbolic link");
        }
    }

    private static void closeQuietly(SeekableByteChannel channel, DirectoryStream<Path> directory) {
        try {
            if (channel != null) {
                channel.close();
            }
        } catch (IOException ignored) {
            // Preserve the original open failure.
        }
        try {
            if (directory != null) {
                directory.close();
            }
        } catch (IOException ignored) {
            // Preserve the original open failure.
        }
    }

    /**
     * 日志文件元数据。
     */
    public record LogFileInfo(String name, long size, Instant modifiedAt) {
    }

    /**
     * 绑定目录句柄和文件句柄的安全读取对象。
     */
    public static final class OpenedLogFile implements AutoCloseable {

        private static final int COPY_BUFFER_SIZE = 16 * 1024;

        private final String fileName;
        private final DirectoryStream<Path> directory;
        private final SeekableByteChannel channel;
        private final Object fileKey;

        private OpenedLogFile(String fileName, DirectoryStream<Path> directory,
                              SeekableByteChannel channel, Object fileKey) {
            this.fileName = fileName;
            this.directory = directory;
            this.channel = channel;
            this.fileKey = fileKey;
        }

        public String fileName() {
            return fileName;
        }

        public long size() throws IOException {
            return channel.size();
        }

        public int read(ByteBuffer buffer, long position) throws IOException {
            channel.position(position);
            return channel.read(buffer);
        }

        public void copyTo(OutputStream output) throws IOException {
            channel.position(0);
            ByteBuffer buffer = ByteBuffer.allocate(COPY_BUFFER_SIZE);
            while (channel.read(buffer) != -1) {
                buffer.flip();
                output.write(buffer.array(), 0, buffer.remaining());
                buffer.clear();
            }
        }

        private Object fileKey() {
            return fileKey;
        }

        @Override
        public void close() {
            IOException failure = null;
            try {
                channel.close();
            } catch (IOException e) {
                failure = e;
            }
            try {
                if (directory != null) {
                    directory.close();
                }
            } catch (IOException e) {
                if (failure == null) {
                    failure = e;
                } else {
                    failure.addSuppressed(e);
                }
            }
            if (failure != null) {
                throw new LogFileException("failed to close log file", failure);
            }
        }
    }

    /**
     * 日志文件访问异常。
     */
    public static class LogFileException extends RuntimeException {

        public LogFileException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /**
     * 指定日志文件不存在。
     */
    public static final class LogFileNotFoundException extends LogFileException {

        public LogFileNotFoundException(String fileName) {
            super("log file not found: " + fileName, null);
        }
    }
}
