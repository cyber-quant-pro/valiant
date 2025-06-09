package com.cyberquant.valiant.tool;

import com.cyberquant.valiant.App;

import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

public class AutoScheduler {
    private final ScheduledExecutorService scheduler = Executors.newScheduledThreadPool(1);

    // 定义任务时间
    private static final LocalTime INIT_DAY = LocalTime.of(8, 45);    // 日盘 init
    private static final LocalTime DESTROY_DAY = LocalTime.of(15, 15); // 日盘 destroy
    private static final LocalTime INIT_NIGHT = LocalTime.of(20, 45);  // 夜盘 init
    private static final LocalTime DESTROY_NIGHT = LocalTime.of(2, 45); // 夜盘 destroy

    // 交易时间范围
    private static final LocalTime DAY_START = LocalTime.of(9, 0);
    private static final LocalTime DAY_END = LocalTime.of(15, 0);
    private static final LocalTime NIGHT_START = LocalTime.of(21, 0);
    private static final LocalTime NIGHT_END = LocalTime.of(2, 30);

    private App app;

    public AutoScheduler(App app) {
        this.app = app;
    }

    public void schedule() {
        // 检查启动时是否需要立即执行 init
        checkAndRunInitAtStartup();

        // 调度任务
        scheduleTask("Day Init", INIT_DAY, app::init, true);
        scheduleTask("Day Destroy", DESTROY_DAY, app::destroy, true);
        scheduleTask("Night Init", INIT_NIGHT, app::init, true);
        scheduleTask("Night Destroy", DESTROY_NIGHT, app::destroy, false);
    }

    private void scheduleTask(String taskName, LocalTime targetTime, Runnable task, boolean workdayOnly) {
        scheduler.scheduleAtFixedRate(() -> {
            LocalDateTime now = LocalDateTime.now();
            DayOfWeek day = now.getDayOfWeek();

            // 检查是否需要执行（工作日限制或次日凌晨）
            if ((!workdayOnly || day.getValue() <= 5) &&
                    (Objects.equals("Night Destroy",taskName) || day.getValue() != 5 || targetTime != DESTROY_NIGHT)) {
                task.run();
            }
        }, calculateInitialDelay(targetTime, workdayOnly), 24 * 60 * 60, TimeUnit.SECONDS);
    }

    private long calculateInitialDelay(LocalTime targetTime, boolean workdayOnly) {
        LocalDateTime now = LocalDateTime.now();
        LocalDateTime nextRun = now.with(targetTime);

        if (now.isAfter(nextRun)) {
            nextRun = nextRun.plusDays(1);
        }

        if (workdayOnly) {
            while (nextRun.getDayOfWeek().getValue() > 5) {
                nextRun = nextRun.plusDays(1);
            }
        }

        return ChronoUnit.SECONDS.between(now, nextRun);
    }

    private void checkAndRunInitAtStartup() {
        LocalDateTime now = LocalDateTime.now();
        LocalTime currentTime = now.toLocalTime();
        DayOfWeek day = now.getDayOfWeek();

        // 检查日盘交易时间 (9:00 - 15:00)
        if (day.getValue() <= 5 &&
                currentTime.isAfter(INIT_DAY) && currentTime.isBefore(DESTROY_DAY)) {
            app.init();
        }

        // 检查夜盘交易时间 (21:00 - 次日 2:30)
        LocalDateTime nightStart = null;
        LocalDateTime nightEnd = null;

        if (day.getValue() <= 5) {
            // 周一到周五，检查当天夜盘
            nightStart = now.with(INIT_NIGHT);
            nightEnd = now.plusDays(1).with(DESTROY_NIGHT);
        } else if (day == DayOfWeek.SATURDAY && currentTime.isBefore(DESTROY_NIGHT)) {
            // 周六凌晨，检查周五夜盘
            nightStart = now.minusDays(1).with(INIT_NIGHT);
            nightEnd = now.with(DESTROY_NIGHT);
        }
        // 周一凌晨 (day == MONDAY && currentTime < 2:30) 不设置 nightStart 和 nightEnd
        // 周日或周六 2:30 之后，也不设置

        if (nightStart != null && nightEnd != null &&
                now.isAfter(nightStart) && now.isBefore(nightEnd)) {
            app.init();
        }
    }
}