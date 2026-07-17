package com.cyberquant.valiant.logging;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Stream;

public class SensitiveLoggingPolicyTest {

    private static final Pattern JSON_LOGGING = Pattern.compile(
        "log\\.(?:trace|debug|info|warn|error)\\([^;]*JSON\\.toJSONString", Pattern.DOTALL);
    private static final Pattern HARDCODED_EVENT = Pattern.compile("event=[A-Za-z0-9_.:-]+");

    @Test
    public void ctpAdaptersDoNotLogSerializedRequestsOrResponses() throws Exception {
        String traderSource = source("adapter/TdApi.java");
        String marketSource = source("adapter/MdApi.java");
        String requestSource = source("utils/RequestUtils.java");

        assertFalse(JSON_LOGGING.matcher(traderSource).find());
        assertFalse(JSON_LOGGING.matcher(marketSource).find());
        assertFalse(JSON_LOGGING.matcher(requestSource).find());
        assertFalse(traderSource.contains("reqAuth:"));
        assertFalse(traderSource.contains("reqUserLogin:"));
        assertFalse(traderSource.contains("pRspUserLogin:"));
    }

    @Test
    public void productionEventNamesUseCentralConstants() throws Exception {
        assertTrue(HARDCODED_EVENT.matcher("event=strategy.callback.failed").find());
        assertFalse(HARDCODED_EVENT.matcher("event={}").find());

        List<Path> sourceFiles;
        try (Stream<Path> paths = Files.walk(Path.of("src/main/java"))) {
            sourceFiles = paths.filter(path -> path.toString().endsWith(".java")).toList();
        }

        for (Path sourceFile : sourceFiles) {
            String source = Files.readString(sourceFile);
            assertFalse(sourceFile.toString(), HARDCODED_EVENT.matcher(source).find());
        }
    }

    private static String source(String relativePath) throws Exception {
        return Files.readString(Path.of("src/main/java/com/cyberquant/valiant").resolve(relativePath));
    }
}
