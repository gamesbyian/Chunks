package io.github.gamesbyian.chunks.unrarprobe;

import android.os.Process;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** One active request in the disposable isolated process. */
final class WorkerDeadline {
    private final ScheduledThreadPoolExecutor timer = new ScheduledThreadPoolExecutor(1);
    private ScheduledFuture<?> deadline, cpuPoll;
    private long latest;
    private boolean terminating;

    WorkerDeadline() {
        timer.setRemoveOnCancelPolicy(true);
    }

    synchronized boolean begin(long attempt, long millis) {
        if (attempt <= latest || deadline != null || terminating) return false;
        latest = attempt;
        deadline = timer.schedule(() -> abort(attempt), millis, TimeUnit.MILLISECONDS);
        return true;
    }

    // Sample cumulative process CPU, not elapsed wall time. This is a
    // watchdog with scheduling latency, not a kernel-enforced hard limit.
    synchronized boolean limitCpu(long attempt, long millis, Runnable beforeAbort) {
        if (attempt != latest || deadline == null || terminating || cpuPoll != null || millis <= 0)
            return false;
        long baseline = Process.getElapsedCpuTime();
        cpuPoll = timer.scheduleWithFixedDelay(() -> {
            synchronized (WorkerDeadline.this) {
                if (attempt != latest || deadline == null || terminating) return;
                long used = Process.getElapsedCpuTime() - baseline;
                if (used < 0 || used >= millis) {
                    try {
                        if (used >= millis && beforeAbort != null) beforeAbort.run();
                    } finally { abort(attempt); }
                }
            }
        }, 50, 50, TimeUnit.MILLISECONDS);
        return true;
    }

    synchronized void complete(long attempt) {
        if (attempt != latest || deadline == null || terminating) return;
        deadline.cancel(false);
        deadline = null;
        if (cpuPoll != null) { cpuPoll.cancel(false); cpuPoll = null; }
    }

    synchronized boolean abort(long attempt) {
        if (attempt != latest || deadline == null || terminating) return false;
        terminating = true;
        Process.killProcess(Process.myPid());
        return true;
    }

    synchronized void close() {
        if (deadline != null && !terminating) abort(latest);
        terminating = true;
        timer.shutdownNow();
    }
}
