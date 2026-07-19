package com.cyberquant.valiant.management;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import com.alibaba.fastjson2.JSONWriter;
import com.cyberquant.valiant.management.ConfigValidationResult.ConfigValidationError;

import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.locks.ReentrantLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * 管理策略应用的外置 appConfig.json 和不可变历史版本。
 */
public final class ConfigStore {

    private static final Pattern APP_NAME_PATTERN = Pattern.compile("[A-Za-z0-9._-]+");
    private static final Pattern VERSION_PATTERN = Pattern.compile("[a-f0-9]{64}");
    private static final String CONFIG_FILE_NAME = "appConfig.json";
    private static final String REVISION_SUFFIX = ".json";
    private static final int MAX_REVISIONS_QUERY_LIMIT = 100;
    private static final int PROCESS_LOCK_STRIPES = 64;
    private static final ReentrantLock[] PROCESS_LOCKS = createProcessLocks();

    private final Path valiantRoot;
    private final Path instanceRoot;
    private final Path appDirectory;
    private final Path configDirectory;
    private final Path configPath;
    private final Path revisionsDirectory;
    private final Path fileLockPath;
    private final ConfigValidator validator;
    private final ConfigFileWriter fileWriter;
    private final ReentrantReadWriteLock lock = new ReentrantReadWriteLock();
    private final ReentrantLock processLock;

    /**
     * 使用默认 Valiant 根目录创建配置存储。
     *
     * @param appName 应用名称
     * @param validator 应用扩展校验器
     * @return 配置存储
     */
    public static ConfigStore forApplication(String appName, ConfigValidator validator) {
        String userHome = System.getProperty("user.home");
        if (userHome == null || userHome.isBlank()) {
            throw new ConfigStoreException("user.home is not configured");
        }
        return new ConfigStore(Path.of(userHome, ".valiant"), appName, validator);
    }

    /**
     * 使用可注入根目录创建配置存储。
     *
     * @param valiantRoot Valiant 根目录，例如 {@code ~/.valiant}
     * @param appName 应用名称
     * @param validator 应用扩展校验器
     */
    public ConfigStore(Path valiantRoot, String appName, ConfigValidator validator) {
        this(valiantRoot, appName, validator, ConfigStore::writeAtomically);
    }

    ConfigStore(Path valiantRoot, String appName, ConfigValidator validator, ConfigFileWriter fileWriter) {
        if (valiantRoot == null) {
            throw new IllegalArgumentException("valiantRoot is null");
        }
        validateAppName(appName);
        this.valiantRoot = valiantRoot.toAbsolutePath().normalize();
        this.instanceRoot = this.valiantRoot.resolve("instance").normalize();
        this.appDirectory = instanceRoot.resolve(appName).normalize();
        this.configDirectory = appDirectory.resolve("config").normalize();
        if (!configDirectory.startsWith(instanceRoot) || configDirectory.equals(instanceRoot)) {
            throw new IllegalArgumentException("appName escapes valiant instance directory");
        }
        this.configPath = configDirectory.resolve(CONFIG_FILE_NAME);
        this.revisionsDirectory = configDirectory.resolve("revisions");
        this.fileLockPath = configDirectory.resolve(".config.lock");
        this.validator = validator == null ? ConfigValidator.acceptingAll() : validator;
        this.fileWriter = Objects.requireNonNull(fileWriter, "fileWriter");
        this.processLock = processLockFor(configPath);
    }

    /**
     * 仅在外置配置不存在时使用 JAR 模板初始化。
     *
     * @param bundledConfig JAR 内 appConfig.json URL
     * @return 当前外置配置快照
     */
    public ConfigSnapshot initializeIfMissing(URL bundledConfig) {
        lock.writeLock().lock();
        processLock.lock();
        try {
            prepareConfigDirectory();
            return withFileLock(() -> initializeUnderFileLock(bundledConfig));
        } finally {
            processLock.unlock();
            lock.writeLock().unlock();
        }
    }

    /**
     * 读取当前外置配置。
     *
     * @return 当前配置快照
     */
    public ConfigSnapshot read() {
        lock.readLock().lock();
        try {
            return readSnapshot();
        } finally {
            lock.readLock().unlock();
        }
    }

    /**
     * 返回当前文件版本，即使当前内容不是合法 JSON 也可用于修复时的 If-Match。
     *
     * @return 当前文件 SHA-256
     */
    public String currentVersion() {
        lock.readLock().lock();
        try {
            return readCurrentFile().version();
        } finally {
            lock.readLock().unlock();
        }
    }

    /**
     * 校验候选配置但不写入。
     *
     * @param candidate 候选配置
     * @return 校验结果
     */
    public ConfigValidationResult validate(JSONObject candidate) {
        if (candidate == null) {
            ConfigValidationError error = new ConfigValidationError("$", "CONFIG_REQUIRED", "config is required");
            return ConfigValidationResult.failure(List.of(error));
        }
        ConfigValidationResult result = validator.validate(copy(candidate));
        if (result == null) {
            throw new ConfigStoreException("config validator returned null");
        }
        return result;
    }

    /**
     * 以乐观版本检查保存配置。
     *
     * @param candidate 候选配置
     * @param expectedVersion 调用方读取到的版本
     * @return 新配置快照
     */
    public ConfigSnapshot save(JSONObject candidate, String expectedVersion) {
        lock.writeLock().lock();
        processLock.lock();
        try {
            prepareConfigDirectory();
            return withFileLock(() -> saveUnderFileLock(candidate, expectedVersion));
        } finally {
            processLock.unlock();
            lock.writeLock().unlock();
        }
    }

    /**
     * 查询最近配置版本。
     *
     * @param limit 最大返回数量，范围 1～100
     * @return 按更新时间倒序排列的版本列表
     */
    public List<ConfigRevision> revisions(int limit) {
        if (limit < 1 || limit > MAX_REVISIONS_QUERY_LIMIT) {
            throw new IllegalArgumentException("limit must be between 1 and " + MAX_REVISIONS_QUERY_LIMIT);
        }
        lock.readLock().lock();
        try {
            CurrentFile current = readCurrentFile();
            Map<String, ConfigRevision> revisionsByVersion = new LinkedHashMap<>();
            revisionsByVersion.put(current.version(), toRevision(current, true));
            loadHistoricalRevisions(revisionsByVersion);
            return revisionsByVersion.values().stream()
                .sorted(Comparator.comparing(ConfigRevision::updatedAt).reversed())
                .limit(limit)
                .map(this::verifyRevision)
                .toList();
        } finally {
            lock.readLock().unlock();
        }
    }

    /**
     * 回滚到指定历史版本并生成新的当前版本。
     *
     * @param targetVersion 目标历史版本
     * @param expectedVersion 当前期望版本
     * @return 回滚后的配置快照
     */
    public ConfigSnapshot rollback(String targetVersion, String expectedVersion) {
        lock.writeLock().lock();
        processLock.lock();
        try {
            prepareConfigDirectory();
            return withFileLock(() -> rollbackUnderFileLock(targetVersion, expectedVersion));
        } finally {
            processLock.unlock();
            lock.writeLock().unlock();
        }
    }

    /**
     * 返回当前配置文件路径。
     *
     * @return 外置 appConfig.json 路径
     */
    public Path configPath() {
        return configPath;
    }

    private ConfigSnapshot initializeUnderFileLock(URL bundledConfig) {
        rejectSymbolicLinks();
        if (Files.exists(configPath, LinkOption.NOFOLLOW_LINKS)) {
            secureExistingConfig();
            return readSnapshot();
        }
        if (bundledConfig == null) {
            throw new ConfigStoreException("bundled appConfig.json is unavailable");
        }
        byte[] template = readBundledConfig(bundledConfig);
        validateCandidate(parseObject(template));
        fileWriter.write(configPath, template, false);
        return readSnapshot();
    }

    private ConfigSnapshot saveUnderFileLock(JSONObject candidate, String expectedVersion) {
        rejectSymbolicLinks();
        CurrentFile current = readCurrentFile();
        requireExpectedVersion(current.version(), expectedVersion);
        if (candidate == null) {
            validateCandidate(null);
        }
        JSONObject candidateSnapshot = copy(candidate);
        validateCandidate(candidateSnapshot);
        persistRevision(current);
        fileWriter.write(configPath, normalizedBytes(candidateSnapshot), true);
        return readSnapshot();
    }

    private ConfigSnapshot rollbackUnderFileLock(String targetVersion, String expectedVersion) {
        rejectSymbolicLinks();
        CurrentFile current = readCurrentFile();
        requireExpectedVersion(current.version(), expectedVersion);
        byte[] targetBytes = loadRevisionBytes(targetVersion, current);
        JSONObject target = parseObject(targetBytes);
        validateCandidate(target);
        persistRevision(current);
        fileWriter.write(configPath, normalizedBytes(target), true);
        return readSnapshot();
    }

    private void prepareConfigDirectory() {
        rejectSymbolicLink(valiantRoot, "Valiant root");
        rejectSymbolicLink(instanceRoot, "instance directory");
        rejectSymbolicLink(appDirectory, "application directory");
        rejectSymbolicLink(configDirectory, "config directory");
        createDirectory(configDirectory);
        rejectSymbolicLinks();
    }

    private void rejectSymbolicLinks() {
        rejectSymbolicLink(configPath, "appConfig.json");
        rejectSymbolicLink(revisionsDirectory, "revisions directory");
        rejectSymbolicLink(fileLockPath, "config lock");
    }

    private static void rejectSymbolicLink(Path path, String description) {
        if (Files.isSymbolicLink(path)) {
            throw new ConfigStoreException(description + " must not be a symbolic link: " + path);
        }
    }

    private void secureExistingConfig() {
        if (!Files.isRegularFile(configPath, LinkOption.NOFOLLOW_LINKS)) {
            throw new ConfigStoreException("appConfig.json is not a regular file: " + configPath);
        }
        try {
            setDirectoryPermissions(configDirectory);
            setFilePermissions(configPath);
        } catch (IOException e) {
            throw new ConfigStoreException("failed to secure existing appConfig.json", e);
        }
    }

    private <T> T withFileLock(Supplier<T> action) {
        rejectSymbolicLink(fileLockPath, "config lock");
        try (FileChannel channel = FileChannel.open(fileLockPath,
            StandardOpenOption.CREATE, StandardOpenOption.WRITE)) {
            setFilePermissions(fileLockPath);
            try (FileLock ignored = channel.lock()) {
                return action.get();
            }
        } catch (IOException e) {
            throw new ConfigStoreException("failed to lock config store: " + fileLockPath, e);
        }
    }

    private ConfigSnapshot readSnapshot() {
        CurrentFile current = readCurrentFile();
        JSONObject config = parseObject(current.bytes());
        return new ConfigSnapshot(config, current.version(), current.version(), current.updatedAt(), configPath);
    }

    private CurrentFile readCurrentFile() {
        rejectSymbolicLink(configPath, "appConfig.json");
        if (!Files.isRegularFile(configPath, LinkOption.NOFOLLOW_LINKS)) {
            throw new ConfigStoreException("current appConfig.json is unavailable: " + configPath);
        }
        byte[] bytes = readBytes(configPath, "current appConfig.json");
        return new CurrentFile(bytes, sha256(bytes), lastModified(configPath));
    }

    private void validateCandidate(JSONObject candidate) {
        ConfigValidationResult result = validate(candidate);
        if (!result.valid()) {
            throw new ConfigValidationException(result.errors());
        }
    }

    private static void requireExpectedVersion(String currentVersion, String expectedVersion) {
        if (expectedVersion == null || expectedVersion.isBlank()) {
            throw new ConfigVersionConflictException("expected version is required", currentVersion);
        }
        if (!Objects.equals(currentVersion, expectedVersion)) {
            throw new ConfigVersionConflictException("config version conflict", currentVersion);
        }
    }

    private void persistRevision(CurrentFile current) {
        rejectSymbolicLink(revisionsDirectory, "revisions directory");
        createDirectory(revisionsDirectory);
        Path revisionPath = revisionPath(current.version());
        rejectSymbolicLink(revisionPath, "config revision");
        if (Files.exists(revisionPath, LinkOption.NOFOLLOW_LINKS)) {
            byte[] existing = readBytes(revisionPath, "config revision");
            if (!current.version().equals(sha256(existing))) {
                throw new ConfigStoreException("config revision checksum mismatch: " + current.version());
            }
            return;
        }
        fileWriter.write(revisionPath, current.bytes(), false);
    }

    private void loadHistoricalRevisions(Map<String, ConfigRevision> revisionsByVersion) {
        if (!Files.isDirectory(revisionsDirectory, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        try (Stream<Path> paths = Files.list(revisionsDirectory)) {
            paths.filter(path -> Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS))
                .filter(this::isRevisionFile)
                .forEach(path -> {
                    String version = versionFromRevisionPath(path);
                    ConfigRevision revision = new ConfigRevision(version, version, lastModified(path), false);
                    revisionsByVersion.putIfAbsent(version, revision);
                });
        } catch (IOException e) {
            throw new ConfigStoreException("failed to list config revisions", e);
        }
    }

    private ConfigRevision verifyRevision(ConfigRevision revision) {
        if (revision.current()) {
            return revision;
        }
        Path path = revisionPath(revision.version());
        byte[] bytes = readBytes(path, "config revision");
        String actualSha256 = sha256(bytes);
        if (!revision.version().equals(actualSha256)) {
            throw new ConfigStoreException("config revision checksum mismatch: " + revision.version());
        }
        return new ConfigRevision(revision.version(), actualSha256, revision.updatedAt(), false);
    }

    private byte[] loadRevisionBytes(String targetVersion, CurrentFile current) {
        validateVersion(targetVersion);
        if (Objects.equals(current.version(), targetVersion)) {
            return current.bytes();
        }
        Path path = revisionPath(targetVersion);
        rejectSymbolicLink(path, "config revision");
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
            throw new ConfigRevisionNotFoundException(targetVersion);
        }
        byte[] bytes = readBytes(path, "config revision");
        if (!Objects.equals(sha256(bytes), targetVersion)) {
            throw new ConfigStoreException("config revision checksum mismatch: " + targetVersion);
        }
        return bytes;
    }

    private Path revisionPath(String version) {
        validateVersion(version);
        return revisionsDirectory.resolve(version + REVISION_SUFFIX);
    }

    private static void validateVersion(String version) {
        if (version == null || !VERSION_PATTERN.matcher(version).matches()) {
            throw new IllegalArgumentException("invalid config version");
        }
    }

    private boolean isRevisionFile(Path path) {
        String fileName = path.getFileName().toString();
        return fileName.endsWith(REVISION_SUFFIX)
            && VERSION_PATTERN.matcher(fileName.substring(0, fileName.length() - REVISION_SUFFIX.length())).matches();
    }

    private static String versionFromRevisionPath(Path path) {
        String fileName = path.getFileName().toString();
        return fileName.substring(0, fileName.length() - REVISION_SUFFIX.length());
    }

    private static ConfigRevision toRevision(CurrentFile current, boolean isCurrent) {
        return new ConfigRevision(current.version(), current.version(), current.updatedAt(), isCurrent);
    }

    private static ReentrantLock processLockFor(Path configPath) {
        int index = Math.floorMod(configPath.hashCode(), PROCESS_LOCK_STRIPES);
        return PROCESS_LOCKS[index];
    }

    private static ReentrantLock[] createProcessLocks() {
        ReentrantLock[] locks = new ReentrantLock[PROCESS_LOCK_STRIPES];
        java.util.Arrays.setAll(locks, ignored -> new ReentrantLock());
        return locks;
    }

    private static void validateAppName(String appName) {
        if (appName == null || !APP_NAME_PATTERN.matcher(appName).matches()
            || ".".equals(appName) || "..".equals(appName)) {
            throw new IllegalArgumentException("appName must match " + APP_NAME_PATTERN.pattern()
                + " and must not be '.' or '..'");
        }
    }

    private static byte[] readBundledConfig(URL bundledConfig) {
        try (InputStream input = bundledConfig.openStream()) {
            return input.readAllBytes();
        } catch (IOException e) {
            throw new ConfigStoreException("failed to read bundled appConfig.json", e);
        }
    }

    private static byte[] normalizedBytes(JSONObject config) {
        return JSON.toJSONBytes(config, JSONWriter.Feature.PrettyFormat);
    }

    private static JSONObject copy(JSONObject source) {
        return JSON.parseObject(JSON.toJSONBytes(source));
    }

    private static JSONObject parseObject(byte[] bytes) {
        try {
            JSONObject parsed = JSON.parseObject(bytes);
            if (parsed == null) {
                throw new ConfigStoreException("appConfig.json must contain a JSON object");
            }
            return parsed;
        } catch (ConfigStoreException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new ConfigStoreException("appConfig.json is not valid JSON", e);
        }
    }

    private static byte[] readBytes(Path path, String description) {
        try {
            return Files.readAllBytes(path);
        } catch (IOException e) {
            throw new ConfigStoreException("failed to read " + description + ": " + path, e);
        }
    }

    private static Instant lastModified(Path path) {
        try {
            return Files.getLastModifiedTime(path, LinkOption.NOFOLLOW_LINKS).toInstant();
        } catch (IOException e) {
            throw new ConfigStoreException("failed to read last modified time: " + path, e);
        }
    }

    private static String sha256(byte[] bytes) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return java.util.HexFormat.of().formatHex(digest.digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
    }

    private static void writeAtomically(Path target, byte[] bytes, boolean replaceExisting) {
        Path parent = target.getParent();
        createDirectory(parent);
        Path temporary = null;
        boolean committed = false;
        try {
            temporary = Files.createTempFile(parent, ".appConfig-", ".tmp");
            setFilePermissions(temporary);
            writeAndForce(temporary, bytes);
            forceDirectory(parent);
            moveAtomically(temporary, target, replaceExisting);
            temporary = null;
            committed = true;
            forceDirectory(parent);
        } catch (IOException e) {
            if (committed) {
                throw new ConfigCommitUncertainException(target, sha256(bytes), e);
            }
            throw new ConfigStoreException("failed to persist config file: " + target, e);
        } finally {
            deleteTemporaryFile(temporary);
        }
    }

    private static void writeAndForce(Path target, byte[] bytes) throws IOException {
        try (FileChannel channel = FileChannel.open(target, StandardOpenOption.WRITE,
            StandardOpenOption.TRUNCATE_EXISTING)) {
            ByteBuffer buffer = ByteBuffer.wrap(bytes);
            while (buffer.hasRemaining()) {
                channel.write(buffer);
            }
            channel.force(true);
        }
    }

    private static void moveAtomically(Path source, Path target, boolean replaceExisting) throws IOException {
        try {
            if (replaceExisting) {
                Files.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                return;
            }
            Files.move(source, target, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            throw new IOException("atomic move is not supported for " + target, e);
        }
    }

    private static void createDirectory(Path directory) {
        try {
            Files.createDirectories(directory);
            setDirectoryPermissions(directory);
        } catch (IOException e) {
            throw new ConfigStoreException("failed to create config directory: " + directory, e);
        }
    }

    private static void setDirectoryPermissions(Path directory) throws IOException {
        try {
            Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rwx------"));
        } catch (UnsupportedOperationException ignored) {
            // Non-POSIX file systems do not expose Unix permissions.
        }
    }

    private static void setFilePermissions(Path file) throws IOException {
        try {
            Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
        } catch (UnsupportedOperationException ignored) {
            // Non-POSIX file systems do not expose Unix permissions.
        }
    }

    private static void forceDirectory(Path directory) throws IOException {
        if (!Files.getFileStore(directory).supportsFileAttributeView("posix")) {
            // Windows does not allow opening a directory as a FileChannel. The file itself is still forced.
            return;
        }
        try (FileChannel channel = FileChannel.open(directory, StandardOpenOption.READ)) {
            channel.force(true);
        }
    }

    private static void deleteTemporaryFile(Path temporary) {
        if (temporary == null) {
            return;
        }
        try {
            Files.deleteIfExists(temporary);
        } catch (IOException ignored) {
            // The target file remains authoritative; stale temp files can be removed by maintenance.
        }
    }

    private record CurrentFile(byte[] bytes, String version, Instant updatedAt) {

        private CurrentFile {
            bytes = bytes.clone();
        }

        @Override
        public byte[] bytes() {
            return bytes.clone();
        }
    }

    @FunctionalInterface
    interface ConfigFileWriter {

        void write(Path target, byte[] bytes, boolean replaceExisting);
    }

    /**
     * 配置存储基础异常。
     */
    public static class ConfigStoreException extends RuntimeException {

        public ConfigStoreException(String message) {
            super(message);
        }

        public ConfigStoreException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /**
     * rename 已完成但目录 fsync 失败，调用方必须重新读取当前版本确认结果。
     */
    public static final class ConfigCommitUncertainException extends ConfigStoreException {

        private final Path target;
        private final String candidateVersion;

        public ConfigCommitUncertainException(Path target, String candidateVersion, Throwable cause) {
            super("config was renamed but directory fsync failed; re-read current version", cause);
            this.target = target;
            this.candidateVersion = candidateVersion;
        }

        public Path target() {
            return target;
        }

        public String candidateVersion() {
            return candidateVersion;
        }
    }

    /**
     * 配置版本冲突异常。
     */
    public static final class ConfigVersionConflictException extends ConfigStoreException {

        private final String currentVersion;

        public ConfigVersionConflictException(String message, String currentVersion) {
            super(message);
            this.currentVersion = currentVersion;
        }

        public String currentVersion() {
            return currentVersion;
        }
    }

    /**
     * 配置校验异常。
     */
    public static final class ConfigValidationException extends ConfigStoreException {

        private final List<ConfigValidationError> errors;

        public ConfigValidationException(List<ConfigValidationError> errors) {
            super("config validation failed");
            this.errors = List.copyOf(errors);
        }

        public List<ConfigValidationError> errors() {
            return errors;
        }
    }

    /**
     * 配置历史不存在异常。
     */
    public static final class ConfigRevisionNotFoundException extends ConfigStoreException {

        public ConfigRevisionNotFoundException(String version) {
            super("config revision not found: " + version);
        }
    }
}
