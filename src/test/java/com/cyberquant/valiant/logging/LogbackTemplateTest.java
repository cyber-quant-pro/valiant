package com.cyberquant.valiant.logging;

import static org.junit.Assert.assertTrue;

import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.joran.JoranConfigurator;
import ch.qos.logback.core.status.StatusUtil;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Files;
import java.nio.file.Path;

public class LogbackTemplateTest {

    @Rule
    public final TemporaryFolder temporaryFolder = new TemporaryFolder();

    @Test
    public void reusableLogbackTemplateLoadsWithoutErrors() throws Exception {
        Path logDirectory = temporaryFolder.newFolder("logs").toPath();
        Path wrapper = temporaryFolder.newFile("logback.xml").toPath();
        String configuration = """
            <configuration>
                <property name="APP_NAME" value="test-app" />
                <property name="LOG_HOME" value="%s" />
                <property name="LOG_PATTERN" value="%%level %%msg%%n" />
                <include resource="com/cyberquant/valiant/logging/logback-valiant.xml" />
            </configuration>
            """.formatted(logDirectory);
        Files.writeString(wrapper, configuration);

        LoggerContext context = new LoggerContext();
        long startedAt = System.currentTimeMillis();
        try {
            JoranConfigurator configurator = new JoranConfigurator();
            configurator.setContext(context);
            configurator.doConfigure(wrapper.toFile());

            assertTrue(new StatusUtil(context).isErrorFree(startedAt));
        } finally {
            context.stop();
        }
    }
}
