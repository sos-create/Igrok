package ru.soscreate.igrok;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Serializes plugin disk writes away from Paper's server thread.
 * The queue is deliberately single-threaded so snapshots for the same plugin
 * cannot overwrite each other out of order.
 */
final class AsyncFileWriter {
    private static final ExecutorService EXECUTOR = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "Igrok-persistence");
        thread.setDaemon(true);
        return thread;
    });

    private static final AtomicInteger PENDING = new AtomicInteger();
    private static final Object IDLE_MONITOR = new Object();

    private AsyncFileWriter() { }

    static void execute(Runnable task) {
        if (task == null) throw new IllegalArgumentException("task is null");
        PENDING.incrementAndGet();
        try {
            EXECUTOR.execute(() -> {
                try {
                    task.run();
                } finally {
                    if (PENDING.decrementAndGet() == 0) {
                        synchronized (IDLE_MONITOR) {
                            IDLE_MONITOR.notifyAll();
                        }
                    }
                }
            });
        } catch (RuntimeException rejected) {
            if (PENDING.decrementAndGet() == 0) {
                synchronized (IDLE_MONITOR) {
                    IDLE_MONITOR.notifyAll();
                }
            }
            throw rejected;
        }
    }

    /**
     * Waits for queued persistence operations, including follow-up snapshots
     * scheduled by a writer that was already running. Call only during disable,
     * never from a regular server tick.
     */
    static boolean awaitIdle(long timeout, TimeUnit unit) {
        long remaining = unit.toNanos(timeout);
        long deadline = System.nanoTime() + remaining;
        synchronized (IDLE_MONITOR) {
            while (PENDING.get() > 0) {
                if (remaining <= 0L) return false;
                long millis = Math.max(1L, TimeUnit.NANOSECONDS.toMillis(remaining));
                try {
                    IDLE_MONITOR.wait(millis);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return false;
                }
                remaining = deadline - System.nanoTime();
            }
        }
        return true;
    }

    static void writeTextAtomically(File target, String content) throws IOException {
        if (target == null) throw new IOException("target file is null");
        File parent = target.getAbsoluteFile().getParentFile();
        if (parent == null) throw new IOException("target has no parent directory");
        Files.createDirectories(parent.toPath());

        File temporary = new File(parent, target.getName() + ".tmp");
        Files.writeString(temporary.toPath(), content, StandardCharsets.UTF_8);
        try {
            Files.move(temporary.toPath(), target.toPath(),
                    StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException unsupported) {
            Files.move(temporary.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
        }
    }
}
