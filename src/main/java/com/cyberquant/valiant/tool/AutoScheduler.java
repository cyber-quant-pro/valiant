package com.cyberquant.valiant.tool;

import com.cyberquant.valiant.App;
import com.cyberquant.valiant.logging.LoggingContext;
import lombok.extern.slf4j.Slf4j;

import java.time.DayOfWeek;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.temporal.ChronoUnit;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

@Slf4j
public class AutoScheduler {

    private static final AtomicInteger THREAD_COUNTER = new AtomicInteger();

    private final ScheduledExecutorService scheduler = createScheduler();

    // App 初始化与清理的调度时刻。
    private static final LocalTime DAY_INIT_TIME = LocalTime.of(8, 45);
    private static final LocalTime DAY_DESTROY_TIME = LocalTime.of(15, 15);
    private static final LocalTime NIGHT_INIT_TIME = LocalTime.of(20, 45);
    private static final LocalTime NIGHT_DESTROY_TIME = LocalTime.of(2, 45);

    private final App app;

    private boolean scheduled;

    private boolean shutdown;

    public AutoScheduler(App app) {
        this.app = app;
    }

    public synchronized void schedule() {
        if (shutdown) {
            throw new IllegalStateException("AutoScheduler has been shutdown");
        }
        if (scheduled) {
            log.debug("AutoScheduler already scheduled, ignore duplicate schedule");
            return;
        }
        scheduled = true;

        runSafely("Startup Init", this::initIfWithinStartupWindow);
        scheduleTask("Day Init", DAY_INIT_TIME, app::init, true);
        scheduleTask("Day Destroy", DAY_DESTROY_TIME, app::destroy, true);
        scheduleTask("Night Init", NIGHT_INIT_TIME, app::init, true);
        scheduleTask("Night Destroy", NIGHT_DESTROY_TIME, app::destroy, false);
        log.info("AutoScheduler schedule success");
    }

    public synchronized void shutdown() {
        if (shutdown) {
            return;
        }
        shutdown = true;
        scheduler.shutdownNow();
        if (Thread.currentThread().getName().startsWith("auto-scheduler-")) {
            log.info("AutoScheduler shutdown requested by scheduler thread");
            return;
        }
        try {
            if (!scheduler.awaitTermination(5, TimeUnit.SECONDS)) {
                log.warn("AutoScheduler did not terminate within timeout");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warn("Interrupted while shutting down AutoScheduler", e);
        }
        log.info("AutoScheduler shutdown success");
    }

    private void scheduleTask(String taskName, LocalTime targetTime, Runnable task, boolean weekdaysOnly) {
        scheduler.scheduleAtFixedRate(() -> {
            DayOfWeek day = LocalDateTime.now().getDayOfWeek();
            if (!weekdaysOnly || day.getValue() <= DayOfWeek.FRIDAY.getValue()) {
                runSafely(taskName, task);
            }
        }, initialDelaySeconds(targetTime, weekdaysOnly), 24 * 60 * 60, TimeUnit.SECONDS);
    }

    void runSafely(String taskName, Runnable task) {
        try {
            task.run();
        } catch (VirtualMachineError | ThreadDeath fatal) {
            throw fatal;
        } catch (Throwable throwable) {
            log.error("AutoScheduler task {} failed", taskName, throwable);
        }
    }

    synchronized boolean isScheduled() {
        return scheduled;
    }

    synchronized boolean isShutdown() {
        return shutdown;
    }

    private long initialDelaySeconds(LocalTime targetTime, boolean weekdaysOnly) {
        LocalDateTime now = LocalDateTime.now();
        LocalDateTime nextRun = now.with(targetTime);

        if (now.isAfter(nextRun)) {
            nextRun = nextRun.plusDays(1);
        }

        if (weekdaysOnly) {
            while (nextRun.getDayOfWeek().getValue() > 5) {
                nextRun = nextRun.plusDays(1);
            }
        }

        return ChronoUnit.SECONDS.between(now, nextRun);
    }

    private void initIfWithinStartupWindow() {
        LocalDateTime now = LocalDateTime.now();
        LocalTime currentTime = now.toLocalTime();
        DayOfWeek day = now.getDayOfWeek();

        // 日盘启动窗口由初始化和清理时刻决定。
        if (day.getValue() <= 5 &&
                currentTime.isAfter(DAY_INIT_TIME) && currentTime.isBefore(DAY_DESTROY_TIME)) {
            app.init();
        }

        // 周一至周五晚间及周六凌晨按夜盘启动窗口处理。
        LocalDateTime nightStart = null;
        LocalDateTime nightEnd = null;

        if (day.getValue() <= 5) {
            // 周一到周五，检查当天夜盘
            nightStart = now.with(NIGHT_INIT_TIME);
            nightEnd = now.plusDays(1).with(NIGHT_DESTROY_TIME);
        } else if (day == DayOfWeek.SATURDAY && currentTime.isBefore(NIGHT_DESTROY_TIME)) {
            // 周六凌晨，检查周五夜盘
            nightStart = now.minusDays(1).with(NIGHT_INIT_TIME);
            nightEnd = now.with(NIGHT_DESTROY_TIME);
        }

        if (nightStart != null && nightEnd != null &&
                now.isAfter(nightStart) && now.isBefore(nightEnd)) {
            app.init();
        }
    }

    private static ScheduledExecutorService createScheduler() {
        ThreadFactory threadFactory = runnable -> {
            Thread thread = new Thread(LoggingContext.wrap(runnable),
                "auto-scheduler-" + THREAD_COUNTER.incrementAndGet());
            thread.setUncaughtExceptionHandler((currentThread, throwable) ->
                    log.error("Uncaught exception in {}", currentThread.getName(), throwable));
            return thread;
        };
        ScheduledThreadPoolExecutor executor = new ScheduledThreadPoolExecutor(1, threadFactory);
        executor.setRemoveOnCancelPolicy(true);
        return executor;
    }
}
