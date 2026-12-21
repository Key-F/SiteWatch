package ru.sitewatch.app;

import java.io.IOException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

public final class ReportDeliveryTest {
    private static void expect(boolean condition, String reason) {
        if (!condition) throw new AssertionError(reason);
    }

    private static void waitsForAcknowledgement() throws Exception {
        AtomicBoolean pending = new AtomicBoolean(true);
        AtomicInteger retries = new AtomicInteger();
        CountDownLatch waiting = new CountDownLatch(1);
        CompletableFuture<Void> upload = new CompletableFuture<Void>() {
            @Override public Void get(long timeout, TimeUnit unit)
                    throws InterruptedException, ExecutionException, TimeoutException {
                waiting.countDown();
                return super.get(timeout, unit);
            }
        };
        FutureTask<Void> check = new FutureTask<>(() -> {
            ReportDelivery.await(() -> upload, pending::get, retries::incrementAndGet, 5000);
            return null;
        });
        new Thread(check).start();
        try {
            expect(waiting.await(5, TimeUnit.SECONDS), "Upload wait was skipped");
            expect(!check.isDone(), "Check completed before acknowledgement");
            pending.set(false); // uploader committed the acknowledgement
        } finally {
            upload.complete(null);
        }
        check.get(5, TimeUnit.SECONDS);
        expect(retries.get() == 0, "Acknowledged batch was retried");
    }

    private static void recovery() {
        AtomicInteger retries = new AtomicInteger();
        ReportDelivery.await(() -> { throw new AssertionError("No outstanding rows"); },
                () -> false, retries::incrementAndGet, 1000);
        expect(retries.get() == 0, "Empty queue");

        ReportDelivery.await(() -> CompletableFuture.completedFuture(null),
                () -> true, retries::incrementAndGet, 1000);
        expect(retries.get() == 1, "Successful worker with an offline queue must retry");

        CompletableFuture<Void> stalled = new CompletableFuture<>();
        ReportDelivery.await(() -> stalled, () -> true, retries::incrementAndGet, 1);
        expect(stalled.isCancelled() && retries.get() == 2, "Timeout keeps the queue");

        CompletableFuture<Void> failed = new CompletableFuture<>();
        failed.completeExceptionally(new IOException());
        ReportDelivery.await(() -> failed, () -> true, retries::incrementAndGet, 1000);
        expect(retries.get() == 3, "Worker exception keeps the queue");

        CompletableFuture<Void> cancelled = new CompletableFuture<>();
        cancelled.cancel(true);
        ReportDelivery.await(() -> cancelled, () -> true, retries::incrementAndGet, 1000);
        expect(retries.get() == 4, "Cancelled upload keeps the queue");

        Thread.currentThread().interrupt();
        ReportDelivery.await(() -> { throw new AssertionError("Stopped job started an upload"); },
                () -> true, retries::incrementAndGet, 1000);
        expect(Thread.interrupted() && retries.get() == 5, "Job cancellation keeps the queue");
    }

    private static void blocked(String active, String assigned, boolean bound) {
        try {
            ReportDelivery.network(active, assigned, bound);
            throw new AssertionError("Should wait for a usable default network");
        } catch (IOException expected) {}
    }

    public static void main(String[] args) throws Exception {
        waitsForAcknowledgement();
        recovery();
        expect("wifi".equals(ReportDelivery.network("wifi", null, false)), "Default network");
        expect("vpn".equals(ReportDelivery.network("vpn", "vpn", false)), "Assigned VPN");
        blocked("vpn", "wifi", false);
        blocked("wifi", "vpn", false);
        blocked(null, "wifi", false);
        blocked("mobile", null, true);
        System.out.println("ReportDeliveryTest OK");
    }
}
