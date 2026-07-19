package com.cyberquant.valiant.management;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import com.alibaba.fastjson2.JSONObject;
import com.cyberquant.valiant.management.ConfigStore.ConfigStoreException;
import com.cyberquant.valiant.management.ConfigStore.ConfigValidationException;
import com.cyberquant.valiant.management.ConfigStore.ConfigVersionConflictException;
import org.junit.Rule;
import org.junit.Test;
import org.junit.Assume;
import org.junit.rules.TemporaryFolder;

import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

public class ConfigStoreTest {

    @Rule
    public final TemporaryFolder temporaryFolder = new TemporaryFolder();

    @Test
    public void initializesExactExternalPathOnceAndPreservesExistingConfig() throws Exception {
        Path root = temporaryFolder.newFolder("root").toPath();
        URL firstTemplate = template("{\"account\":\"first\"}");
        ConfigStore store = new ConfigStore(root, "sar", ConfigValidator.acceptingAll());

        ConfigSnapshot first = store.initializeIfMissing(firstTemplate);
        assertEquals(root.resolve("instance/sar/config/appConfig.json"), store.configPath());
        assertEquals("first", first.config().getString("account"));

        ConfigSnapshot second = store.initializeIfMissing(template("{\"account\":\"second\"}"));
        assertEquals("first", second.config().getString("account"));
    }

    @Test
    public void rejectsTraversalAndSymbolicAppNames() throws Exception {
        Path root = temporaryFolder.newFolder("safe-root").toPath();
        for (String appName : List.of(".", "..", "../sar", "sar/other", "sar other")) {
            assertThrows(IllegalArgumentException.class,
                () -> new ConfigStore(root, appName, ConfigValidator.acceptingAll()));
        }
    }

    @Test
    public void saveChecksVersionAndCreatesRollbackHistory() throws Exception {
        ConfigStore store = store("history", "{\"value\":1}");
        ConfigSnapshot initial = store.read();

        JSONObject secondConfig = new JSONObject();
        secondConfig.put("value", 2);
        ConfigSnapshot second = store.save(secondConfig, initial.version());
        assertNotEquals(initial.version(), second.version());
        assertEquals(2, store.read().config().getIntValue("value"));
        assertTrue(store.revisions(10).stream().anyMatch(revision -> revision.version().equals(initial.version())));

        byte[] beforeConflict = Files.readAllBytes(store.configPath());
        assertThrows(ConfigVersionConflictException.class, () -> store.save(new JSONObject(), initial.version()));
        assertTrue(java.util.Arrays.equals(beforeConflict, Files.readAllBytes(store.configPath())));

        ConfigSnapshot rolledBack = store.rollback(initial.version(), second.version());
        assertEquals(1, rolledBack.config().getIntValue("value"));
        assertTrue(store.revisions(10).stream().anyMatch(revision -> revision.version().equals(second.version())));
    }

    @Test
    public void invalidCurrentJsonCanBeRepairedUsingRawVersion() throws Exception {
        ConfigStore store = store("repair", "{\"value\":1}");
        Files.writeString(store.configPath(), "{broken", StandardCharsets.UTF_8);
        String brokenVersion = store.currentVersion();
        assertThrows(ConfigStoreException.class, store::read);

        JSONObject repaired = new JSONObject();
        repaired.put("value", 3);
        ConfigSnapshot snapshot = store.save(repaired, brokenVersion);

        assertEquals(3, snapshot.config().getIntValue("value"));
        assertTrue(store.revisions(10).stream().anyMatch(revision -> revision.version().equals(brokenVersion)));
    }

    @Test
    public void nullCandidateUsesValidationContract() throws Exception {
        ConfigStore store = store("null-candidate", "{\"value\":1}");
        assertThrows(ConfigValidationException.class, () -> store.save(null, store.currentVersion()));
    }

    @Test
    public void existingFilePermissionsAreConvergedAndSnapshotDoesNotLeakConfig() throws Exception {
        ConfigStore store = store("permissions", "{\"password\":\"secret-value\"}");
        try {
            Files.setPosixFilePermissions(store.configPath(), PosixFilePermissions.fromString("rw-r--r--"));
            store.initializeIfMissing(template("{\"ignored\":true}"));
            assertEquals(PosixFilePermissions.fromString("rw-------"),
                Files.getPosixFilePermissions(store.configPath()));
            assertEquals(PosixFilePermissions.fromString("rwx------"),
                Files.getPosixFilePermissions(store.configPath().getParent()));
        } catch (UnsupportedOperationException ignored) {
            // Permission assertions are only applicable to POSIX file systems.
        }
        assertFalse(store.read().toString().contains("secret-value"));
    }

    @Test
    public void samePathStoresSerializeConcurrentVersionChecks() throws Exception {
        Path root = temporaryFolder.newFolder("concurrent-root").toPath();
        ConfigStore firstStore = new ConfigStore(root, "concurrent", ConfigValidator.acceptingAll());
        firstStore.initializeIfMissing(template("{\"value\":1}"));
        ConfigStore secondStore = new ConfigStore(root, "concurrent", ConfigValidator.acceptingAll());
        String expectedVersion = firstStore.currentVersion();
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<ConfigSnapshot> first = executor.submit(() -> saveAfter(start, firstStore, 2, expectedVersion));
            Future<ConfigSnapshot> second = executor.submit(() -> saveAfter(start, secondStore, 3, expectedVersion));
            start.countDown();

            int successful = 0;
            int conflicts = 0;
            for (Future<ConfigSnapshot> future : List.of(first, second)) {
                try {
                    future.get();
                    successful++;
                } catch (ExecutionException e) {
                    if (e.getCause() instanceof ConfigVersionConflictException) {
                        conflicts++;
                    } else {
                        throw e;
                    }
                }
            }
            assertEquals(1, successful);
            assertEquals(1, conflicts);
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    public void persistenceFailureLeavesCurrentFileUnchanged() throws Exception {
        Path root = temporaryFolder.newFolder("failure-root").toPath();
        ConfigStore initialized = new ConfigStore(root, "failure", ConfigValidator.acceptingAll());
        initialized.initializeIfMissing(template("{\"value\":1}"));
        byte[] original = Files.readAllBytes(initialized.configPath());
        ConfigStore failingStore = new ConfigStore(root, "failure", ConfigValidator.acceptingAll(),
            (target, bytes, replaceExisting) -> {
                if (replaceExisting) {
                    throw new ConfigStoreException("injected atomic move failure");
                }
            });

        JSONObject candidate = new JSONObject();
        candidate.put("value", 2);
        assertThrows(ConfigStoreException.class, () -> failingStore.save(candidate, failingStore.currentVersion()));
        assertTrue(java.util.Arrays.equals(original, Files.readAllBytes(initialized.configPath())));
    }

    @Test
    public void symbolicLinkApplicationDirectoryIsRejected() throws Exception {
        Path root = temporaryFolder.newFolder("symlink-root").toPath();
        Path instance = Files.createDirectories(root.resolve("instance"));
        Path outside = temporaryFolder.newFolder("outside").toPath();
        try {
            Files.createSymbolicLink(instance.resolve("sar"), outside);
        } catch (java.nio.file.FileSystemException e) {
            Assume.assumeNoException("symbolic-link privilege is unavailable", e);
        }
        ConfigStore store = new ConfigStore(root, "sar", ConfigValidator.acceptingAll());

        assertThrows(ConfigStoreException.class, () -> store.initializeIfMissing(template("{\"value\":1}")));
    }

    private static ConfigSnapshot saveAfter(CountDownLatch start, ConfigStore store, int value,
                                            String expectedVersion) throws InterruptedException {
        start.await();
        JSONObject candidate = new JSONObject();
        candidate.put("value", value);
        return store.save(candidate, expectedVersion);
    }

    private ConfigStore store(String appName, String content) throws Exception {
        Path root = temporaryFolder.newFolder(appName).toPath();
        ConfigStore store = new ConfigStore(root, appName, ConfigValidator.acceptingAll());
        store.initializeIfMissing(template(content));
        return store;
    }

    private URL template(String content) throws Exception {
        Path file = temporaryFolder.newFile().toPath();
        Files.writeString(file, content, StandardCharsets.UTF_8);
        return file.toUri().toURL();
    }
}
