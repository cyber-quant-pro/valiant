package com.cyberquant.valiant.management;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;

import org.junit.Rule;
import org.junit.Test;
import org.junit.Assume;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

public class LogFileServiceTest {

    @Rule
    public final TemporaryFolder temporaryFolder = new TemporaryFolder();

    @Test
    public void listAndTailOnlyReadBoundedInstanceFiles() throws Exception {
        Path directory = temporaryFolder.newFolder("logs").toPath();
        Files.writeString(directory.resolve("application.log"), "one\ntwo\nthree\n");
        Files.writeString(directory.resolve("ignored.txt"), "ignored");
        LogFileService service = new LogFileService(directory);

        assertEquals(List.of("three"), service.tail("application.log", 1));
        assertEquals(1, service.files().size());
        assertEquals("application.log", service.files().getFirst().name());
        assertThrows(IllegalArgumentException.class, () -> service.tail("../application.log", 1));
        assertThrows(IllegalArgumentException.class,
            () -> service.tail("application.log", LogFileService.MAX_TAIL_LINES + 1));
        assertThrows(IllegalArgumentException.class, () -> service.tail("application.log", 0));
        assertThrows(LogFileService.LogFileNotFoundException.class, () -> service.open("missing.log"));
    }

    @Test
    public void symbolicLinksAndCompressedTailAreRejected() throws Exception {
        Path directory = temporaryFolder.newFolder("secure-logs").toPath();
        Path outside = temporaryFolder.newFile("outside.log").toPath();
        Files.writeString(directory.resolve("application.2026-07-17.0.log.gz"), "not-really-compressed");
        LogFileService service = new LogFileService(directory);

        assertThrows(IllegalArgumentException.class,
            () -> service.tail("application.2026-07-17.0.log.gz", 10));

        Path link = directory.resolve("linked.log");
        try {
            Files.createSymbolicLink(link, outside);
        } catch (java.nio.file.FileSystemException e) {
            Assume.assumeNoException("symbolic-link privilege is unavailable", e);
        }
        assertThrows(LogFileService.LogFileException.class, () -> service.open("linked.log"));
    }
}
