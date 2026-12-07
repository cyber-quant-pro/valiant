package com.cyberquant.valiant;

import com.alibaba.fastjson2.JSONObject;
import com.cyberquant.valiant.management.RuntimeHealthSnapshot.LifecycleStatus;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

public class AppLifecycleTest {

    private App app;
    private Thread.UncaughtExceptionHandler previousHandler;
    private final List<String> events = new ArrayList<>();
    private final List<Action> observedActions = new ArrayList<>();

    @Before
    public void configure() {
        previousHandler = Thread.getDefaultUncaughtExceptionHandler();
        JSONObject config = new JSONObject();
        config.put("connectInfo", new JSONObject());
        config.put("useMd", false);
        config.put("useTd", false);
        app = App.useConfig("app-lifecycle-test", config);
    }

    @After
    public void stop() {
        try {
            app.stop();
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(previousHandler);
        }
    }

    @Test
    public void appInitSharesActionWithStrategiesAndToolsUntilDestroyCompletes() {
        app.addStrategy(recordingStrategy("first"));
        app.addStrategy(recordingStrategy("second"));
        app.toolList().add(new LifeCycle() {
            @Override
            public void init() {
                record("init tool");
            }

            @Override
            public void destroy() {
                record("destroy tool");
            }
        });

        List<String> expected = List.of("init first", "init second", "init tool",
            "destroy first", "destroy second", "destroy tool");
        Action previousAction = null;
        for (int cycle = 0; cycle < 2; cycle++) {
            app.init();
            app.init();
            assertEquals(LifecycleStatus.ACTIVE, app.runtimeHealth().lifecycleStatus());
            Action currentAction = app.action();
            assertNotNull(currentAction);
            assertNotSame(previousAction, currentAction);

            app.destroy();
            app.destroy();
            assertEquals(expected, events);
            observedActions.forEach(action -> assertSame(currentAction, action));
            assertNull(app.action());
            assertEquals(LifecycleStatus.DORMANT, app.runtimeHealth().lifecycleStatus());
            previousAction = currentAction;
            events.clear();
            observedActions.clear();
        }
    }

    @Test
    public void failedStrategyInitCleansUpAndAppInitCanRetry() {
        app.addStrategy(recordingStrategy("first"));
        app.addStrategy(new Strategy() {
            private boolean fail = true;

            @Override
            public void init() {
                if (fail) {
                    fail = false;
                    throw new IllegalStateException("first attempt failed");
                }
                record("init second");
            }
        });

        assertThrows(IllegalStateException.class, app::init);
        assertEquals(List.of("init first", "destroy first"), events);
        assertEquals(LifecycleStatus.ERROR, app.runtimeHealth().lifecycleStatus());
        assertTrue(app.runtimeHealth().reason().contains("first attempt failed"));
        assertNull(app.action());

        events.clear();
        app.init();
        assertEquals(List.of("init first", "init second"), events);
        assertEquals(LifecycleStatus.ACTIVE, app.runtimeHealth().lifecycleStatus());
    }

    @Test
    public void strategyAssertionFailureClearsActionBeforeAppInitRetry() {
        app.addStrategy(recordingStrategy("first"));
        app.addStrategy(new Strategy() {
            private boolean firstAttempt = true;

            @Override
            public void init() {
                if (firstAttempt) {
                    firstAttempt = false;
                    throw new AssertionError("strategy invariant violated");
                }
            }
        });

        assertThrows(AssertionError.class, app::init);
        assertEquals(List.of("init first", "destroy first"), events);
        assertNull(app.action());
        assertEquals(LifecycleStatus.ERROR, app.runtimeHealth().lifecycleStatus());
        app.init();
        assertNotNull(app.action());
        assertEquals(LifecycleStatus.ACTIVE, app.runtimeHealth().lifecycleStatus());
    }

    @Test(timeout = 10_000)
    public void stopDuringStrategyInitSkipsRemainingInitAndExternalStopWaitsForDestroy() throws Exception {
        CountDownLatch destroying = new CountDownLatch(1);
        CountDownLatch allowCleanup = new CountDownLatch(1);
        AtomicBoolean destroyed = new AtomicBoolean();
        AtomicBoolean secondInitialized = new AtomicBoolean();
        AtomicBoolean toolInitialized = new AtomicBoolean();
        app.addStrategy(new Strategy() {
            @Override
            public void init() {
                app.stop();
            }

            @Override
            public void destroy() {
                destroying.countDown();
                try {
                    if (!allowCleanup.await(5, TimeUnit.SECONDS)) {
                        throw new AssertionError("test did not release cleanup");
                    }
                    destroyed.set(true);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(e);
                }
            }
        });
        app.addStrategy(new Strategy() {
            @Override
            public void init() {
                secondInitialized.set(true);
            }
        });
        app.toolList().add(new LifeCycle() {
            @Override
            public void init() {
                toolInitialized.set(true);
            }
        });

        app.init();
        CountDownLatch externalCaller = new CountDownLatch(1);
        CompletableFuture<Boolean> externalStop;
        try {
            assertTrue(destroying.await(2, TimeUnit.SECONDS));
            assertFalse(secondInitialized.get());
            assertFalse(toolInitialized.get());
            externalStop = CompletableFuture.supplyAsync(() -> {
                externalCaller.countDown();
                app.stop();
                return destroyed.get();
            });
            assertTrue(externalCaller.await(2, TimeUnit.SECONDS));
            assertThrows(TimeoutException.class, () -> externalStop.get(100, TimeUnit.MILLISECONDS));
        } finally {
            allowCleanup.countDown();
        }
        assertTrue(externalStop.get(2, TimeUnit.SECONDS));
        assertNull(app.action());
        assertEquals(LifecycleStatus.STOPPED, app.runtimeHealth().lifecycleStatus());
    }

    private Strategy recordingStrategy(String name) {
        return new Strategy() {
            @Override
            public void init() {
                record("init " + name);
            }

            @Override
            public void destroy() {
                record("destroy " + name);
            }
        };
    }

    private void record(String event) {
        events.add(event);
        observedActions.add(app.action());
    }
}
