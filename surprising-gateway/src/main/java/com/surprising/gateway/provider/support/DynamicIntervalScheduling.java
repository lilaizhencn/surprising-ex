package com.surprising.gateway.provider.support;

import com.surprising.trading.api.utils.Guards;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;
import java.util.function.LongSupplier;
import org.springframework.context.SmartLifecycle;
import org.springframework.scheduling.TaskScheduler;

/**
 * Base SmartLifecycle scheduler where each registered job owns its dynamic deadline without
 * overlapping runs.
 */
public abstract class DynamicIntervalScheduling implements SmartLifecycle {
    private final List<Job> jobs = new ArrayList<>();
    private volatile boolean running;

    protected final void addJob(
            TaskScheduler scheduler, Runnable action, LongSupplier delayMillis) {
        jobs.add(new Job(scheduler, action, delayMillis));
    }

    protected final void refreshJobs() {
        jobs.forEach(Job::refresh);
    }

    @Override
    public synchronized void start() {
        if (running) return;
        jobs.forEach(Job::start);
        running = true;
    }

    @Override
    public synchronized void stop() {
        running = false;
        jobs.forEach(Job::stop);
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    private static final class Job {
        private final TaskScheduler scheduler;
        private final Runnable action;
        private final LongSupplier delayMillis;
        private ScheduledFuture<?> future;
        private long periodMillis, lastStartedNanos, lastCompletedNanos, generation;
        private boolean stopped = true, executing;

        Job(TaskScheduler scheduler, Runnable action, LongSupplier delayMillis) {
            this.scheduler = scheduler;
            this.action = action;
            this.delayMillis = delayMillis;
        }

        synchronized void start() {
            if (!stopped) return;
            periodMillis = positiveDelay();
            stopped = false;
            lastStartedNanos = 0;
            if (!executing) schedule();
        }

        synchronized void refresh() {
            long period = positiveDelay();
            if (period == periodMillis) return;
            periodMillis = period;
            if (!stopped && !executing) {
                if (future != null) future.cancel(false);
                schedule();
            }
        }

        synchronized void stop() {
            stopped = true;
            generation++;
            if (future != null) future.cancel(false);
        }

        private long positiveDelay() {
            long value = delayMillis.getAsLong();
            Guards.rejectIf(value <= 0, "maintenance interval must be positive");
            return value;
        }

        private void schedule() {
            long token = ++generation;
            long now = System.nanoTime();
            long remaining =
                    lastStartedNanos == 0
                            ? 0
                            : Math.max(
                                    TimeUnit.MILLISECONDS.toNanos(periodMillis)
                                            - (now - lastStartedNanos),
                                    TimeUnit.MILLISECONDS.toNanos(25) - (now - lastCompletedNanos));
            future =
                    scheduler.schedule(
                            () -> run(token),
                            scheduler.getClock().instant().plusNanos(Math.max(0, remaining)));
        }

        private void run(long token) {
            synchronized (this) {
                if (stopped || token != generation) return;
                executing = true;
                lastStartedNanos = System.nanoTime();
            }
            try {
                action.run();
            } finally {
                synchronized (this) {
                    executing = false;
                    lastCompletedNanos = System.nanoTime();
                    if (!stopped) schedule();
                }
            }
        }
    }
}
