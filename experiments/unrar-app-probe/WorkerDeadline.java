package io.github.gamesbyian.chunks.unrarprobe;

import android.os.Process;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** One active request in the disposable isolated process. */
final class WorkerDeadline {
    private final ScheduledThreadPoolExecutor timer = new ScheduledThreadPoolExecutor(1);
    private ScheduledFuture<?> deadline, cpuPoll, memoryPoll;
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

    // VmRSS is sampled resident memory, not a hard limit or a heap quota.
    // Use the already qualified fixed self-status path; never accept a caller path.
    private static long residentKiB() throws java.io.IOException {
        try (java.io.BufferedReader reader = java.nio.file.Files.newBufferedReader(
                java.nio.file.Paths.get("/proc/self/status"))) {
            for (String line; (line = reader.readLine()) != null;) {
                if (!line.startsWith("VmRSS:")) continue;
                String[] fields = line.substring(6).trim().split("\\s+");
                if (fields.length != 2 || !"kB".equals(fields[1])) break;
                long value = Long.parseLong(fields[0]);
                if (value > 0) return value;
                break;
            }
        } catch (NumberFormatException invalid) {
            throw new java.io.IOException("resident counter malformed");
        }
        throw new java.io.IOException("resident counter unavailable");
    }

    synchronized boolean limitResidentGrowth(long attempt, long kib, Runnable beforeAbort)
            throws java.io.IOException {
        if (attempt != latest || deadline == null || terminating || memoryPoll != null || kib <= 0)
            return false;
        long baseline = residentKiB();
        memoryPoll = timer.scheduleWithFixedDelay(() -> {
            synchronized (WorkerDeadline.this) {
                if (attempt != latest || deadline == null || terminating) return;
                try {
                    if (residentKiB() - baseline >= kib) {
                        try { beforeAbort.run(); } finally { abort(attempt); }
                    }
                } catch (java.io.IOException unavailable) {
                    // Missing evidence must terminate without a success marker.
                    abort(attempt);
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
        if (memoryPoll != null) { memoryPoll.cancel(false); memoryPoll = null; }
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
