package com.cyberquant.valiant.tool;

import com.alibaba.fastjson2.JSONObject;
import com.cyberquant.valiant.App;
import com.cyberquant.valiant.LifeCycle;
import com.cyberquant.valiant.adapter.MdApi;
import org.junit.Test;

import java.lang.reflect.Field;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class AutoSchedulerTest {

    @Test
    public void scheduleIsIdempotentAndShutdownIsTerminal() {
        App app = App.useConfig("scheduler-test", config());
        AutoScheduler scheduler = new AutoScheduler(app);

        try {
            scheduler.schedule();
            scheduler.schedule();

            assertTrue(scheduler.isScheduled());
            scheduler.shutdown();
            scheduler.shutdown();
            assertTrue(scheduler.isShutdown());

            try {
                scheduler.schedule();
                fail("schedule after shutdown should fail");
            } catch (IllegalStateException expected) {
                assertTrue(expected.getMessage().contains("shutdown"));
            }
        } finally {
            scheduler.shutdown();
        }
    }

    @Test
    public void taskFailureDoesNotBlockFollowingTask() {
        AutoScheduler scheduler = new AutoScheduler(App.useConfig("task-test", config()));
        AtomicInteger executions = new AtomicInteger();

        try {
            scheduler.runSafely("failing", () -> {
                throw new AssertionError("expected");
            });
            scheduler.runSafely("following", executions::incrementAndGet);

            assertEquals(1, executions.get());
        } finally {
            scheduler.shutdown();
        }
    }

    @Test
    public void virtualMachineErrorIsNotSwallowed() {
        AutoScheduler scheduler = new AutoScheduler(App.useConfig("fatal-task-test", config()));

        try {
            scheduler.runSafely("fatal", () -> {
                throw new OutOfMemoryError("expected");
            });
            fail("VirtualMachineError must escape the scheduler boundary");
        } catch (OutOfMemoryError expected) {
            assertEquals("expected", expected.getMessage());
        } finally {
            scheduler.shutdown();
        }
    }

    @Test
    public void appStopIsTerminalAndIsolatesDestroyFailures() {
        App app = App.useConfig("stop-test", config());
        AtomicInteger destroyed = new AtomicInteger();
        app.toolList().add(new LifeCycle() {
            @Override
            public void destroy() {
                throw new IllegalStateException("expected");
            }
        });
        app.toolList().add(new LifeCycle() {
            @Override
            public void destroy() {
                destroyed.incrementAndGet();
            }
        });

        app.init();
        app.start();
        app.stop();

        assertEquals(1, destroyed.get());
        try {
            app.start();
            fail("a stopped app must not restart");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("stopped"));
        }
    }

    @Test
    public void destroyRequestedByManagedWorkerUsesExternalCoordinator() throws Exception {
        App app = App.useConfig("coordinator-test", config());
        CountDownLatch destroyed = new CountDownLatch(1);
        app.toolList().add(new LifeCycle() {
            @Override
            public void destroy() {
                destroyed.countDown();
            }
        });
        app.init();
        Thread callbackThread = new Thread(app::destroy, "dispatch-pool-test");

        callbackThread.start();
        callbackThread.join(1_000);

        assertTrue("destroy request should return from callback worker", !callbackThread.isAlive());
        assertTrue("coordinator should finish component cleanup",
                destroyed.await(2, TimeUnit.SECONDS));
    }

    @Test
    public void retainedDependenciesAreDestroyedAfterDelayedCallbacksStop() throws Exception {
        App app = App.useConfig("deferred-cleanup-test", config());
        CompletableFuture<Void> callbacksStopped = new CompletableFuture<>();
        CountDownLatch toolDestroyed = new CountDownLatch(1);
        app.toolList().add(new LifeCycle() {
            @Override
            public void destroy() {
                toolDestroyed.countDown();
            }
        });
        app.init();
        MdApi delayedMdApi = new MdApi(app) {
            @Override
            public void destroy() {
                throw new IllegalStateException("callbacks still running");
            }

            @Override
            public CompletableFuture<Void> shutdownCompletion() {
                return callbacksStopped;
            }
        };
        Field mdApiField = App.class.getDeclaredField("mdApi");
        mdApiField.setAccessible(true);
        mdApiField.set(app, delayedMdApi);

        app.destroy();
        assertEquals("dependency must be retained while callbacks run", 1L, toolDestroyed.getCount());
        app.stop();
        app.destroy();
        assertEquals("a second shutdown cannot release a live dependency", 1L, toolDestroyed.getCount());
        assertEquals("ERROR", app.runtimeHealth().lifecycleStatus().name());

        callbacksStopped.complete(null);
        assertTrue("dependency should be released after callbacks stop",
                toolDestroyed.await(2, TimeUnit.SECONDS));
    }

    private static JSONObject config() {
        JSONObject config = new JSONObject();
        config.put("pattern", "real");
        config.put("connectInfo", new JSONObject());
        config.put("useMd", false);
        config.put("useTd", false);
        config.put("enableWebServer", false);
        return config;
    }
}
