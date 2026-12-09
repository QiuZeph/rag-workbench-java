package com.ragworkbench.provider;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;

public final class CancellationToken {
    @FunctionalInterface
    public interface Registration extends AutoCloseable {
        @Override void close();
    }

    private final Map<Object, Runnable> callbacks = new LinkedHashMap<>();
    private enum StopReason { CANCELLED, TIMEOUT }

    private volatile StopReason stopReason;

    public void cancel() {
        stop(StopReason.CANCELLED);
    }

    public void expire() {
        stop(StopReason.TIMEOUT);
    }

    public boolean isTimedOut() {
        return stopReason == StopReason.TIMEOUT;
    }

    private void stop(StopReason reason) {
        ArrayList<Runnable> pending;
        synchronized (this) {
            if (stopReason != null) return;
            stopReason = reason;
            pending = new ArrayList<>(callbacks.values());
            callbacks.clear();
        }
        for (Runnable callback : pending) {
            try {
                callback.run();
            } catch (RuntimeException ignored) {
                // One cancellation hook cannot prevent the others from running.
            }
        }
    }

    public boolean isCancelled() {
        return stopReason != null || Thread.currentThread().isInterrupted();
    }

    public void throwIfCancelled() {
        if (isCancelled()) throw new CancellationException("Request cancelled");
    }

    public Registration onCancel(Runnable callback) {
        Objects.requireNonNull(callback);
        Object key = new Object();
        synchronized (this) {
            if (stopReason == null) {
                callbacks.put(key, callback);
                return () -> {
                    synchronized (this) {
                        callbacks.remove(key);
                    }
                };
            }
        }
        callback.run();
        return () -> {};
    }

    public Registration interruptCurrentThread() {
        Thread thread = Thread.currentThread();
        return onCancel(thread::interrupt);
    }

    public <T> T within(long timeoutMs, Supplier<T> operation) throws TimeoutException {
        throwIfCancelled();
        var task = new FutureTask<>(() -> {
            throwIfCancelled();
            return operation.get();
        });
        try (var registration = onCancel(() -> task.cancel(true))) {
            Thread.startVirtualThread(task);
            T result = task.get(timeoutMs, TimeUnit.MILLISECONDS);
            throwIfCancelled();
            return result;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new CancellationException("Request interrupted");
        } catch (ExecutionException e) {
            if (e.getCause() instanceof RuntimeException cause) throw cause;
            if (e.getCause() instanceof Error cause) throw cause;
            throw new IllegalStateException(e.getCause());
        } finally {
            task.cancel(true);
        }
    }
}
