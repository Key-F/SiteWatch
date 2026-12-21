package ru.sitewatch.app;

import java.io.IOException;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/** Keep the check alive until the uploader commits, with a bounded wait for slow networks. */
final class ReportDelivery {
    private ReportDelivery() {}

    static void await(Supplier<Future<?>> send, BooleanSupplier pending, Runnable retry, long timeoutMs) {
        if (!pending.getAsBoolean()) return;
        Future<?> task = null;
        try {
            if (Thread.currentThread().isInterrupted()) return;
            task = send.get();
            task.get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException | CancellationException | TimeoutException ignored) {
            // Only a server acknowledgement removes a persisted report.
        } finally {
            if (task != null && !task.isDone()) task.cancel(true);
            // A completed worker can also have stopped on a temporary network failure.
            if (pending.getAsBoolean()) retry.run();
        }
    }

    /** A job must never reuse an old route after a default-network or VPN change. */
    static <T> T network(T active, T assigned, boolean processBound) throws IOException {
        if (processBound || active == null || (assigned != null && !assigned.equals(active))) {
            throw new IOException("Waiting for the default network");
        }
        return assigned == null ? active : assigned;
    }
}
