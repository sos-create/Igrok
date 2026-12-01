package ru.soscreate.igrok;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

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

    private AsyncFileWriter() { }

    static void execute(Runnable task) {
        EXECUTOR.execute(task);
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
