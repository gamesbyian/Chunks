package io.github.gamesbyian.chunks.unrarprobe;

import android.os.Process;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** One active request in the disposable isolated process. */
final class WorkerDeadline {
    private final ScheduledThreadPoolExecutor timer = new ScheduledThreadPoolExecutor(1);
    private ScheduledFuture<?> deadline;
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

    synchronized void complete(long attempt) {
        if (attempt != latest || deadline == null || terminating) return;
        deadline.cancel(false);
        deadline = null;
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
