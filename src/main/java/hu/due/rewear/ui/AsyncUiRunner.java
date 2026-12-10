package hu.due.rewear.ui;

import javax.swing.SwingUtilities;
import javax.swing.SwingWorker;
import java.awt.Component;
import java.awt.Cursor;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * Lightweight off-EDT {@link SwingWorker} helper keeping the Swing UI responsive during
 * heavy SQLite queries, CSV exports, and 250 DPI OpenPDF renders.
 * Supports keyed generation tracking ({@link #runLatest}) so rapid filter or refresh clicks
 * silently discard stale responses instead of overwriting newer UI state.
 */
public final class AsyncUiRunner {

    private static final Map<String, AtomicLong> GENERATIONS = new ConcurrentHashMap<>();
    private static final Set<SwingWorker<?, ?>> IN_FLIGHT = ConcurrentHashMap.newKeySet();
    private static final Map<Component, AtomicInteger> WAIT_DEPTH = Collections.synchronizedMap(new WeakHashMap<>());

    private AsyncUiRunner() {
    }

    static void awaitPending() {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!IN_FLIGHT.isEmpty() && System.nanoTime() < deadline) {
            for (SwingWorker<?, ?> worker : List.copyOf(IN_FLIGHT)) {
                try {
                    long remainingMs = Math.max(1L, TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()));
                    worker.get(remainingMs, TimeUnit.MILLISECONDS);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return;
                } catch (ExecutionException | CancellationException | TimeoutException ignored) {
                    // Worker finished or was cancelled; continue awaiting any remaining tasks.
                }
            }
            flushEdt();
        }
        flushEdt();
    }

    private static void flushEdt() {
        if (SwingUtilities.isEventDispatchThread()) {
            return;
        }
        try {
            SwingUtilities.invokeAndWait(() -> { });
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        } catch (java.lang.reflect.InvocationTargetException ignored) {
            // No-op runnable cannot throw.
        }
    }

    /** Executes {@code backgroundWork} off the EDT, toggles wait cursor on {@code owner}, and delivers result on the EDT. */
    public static <T> void run(Component owner,
                               Callable<T> backgroundWork,
                               Consumer<T> onSuccess,
                               Consumer<Throwable> onError) {
        Objects.requireNonNull(backgroundWork, "backgroundWork");
        setWaitCursor(owner, true);
        SwingWorker<T, Void> worker = new SwingWorker<>() {
            @Override
            protected T doInBackground() throws Exception {
                return backgroundWork.call();
            }

            @Override
            protected void done() {
                try {
                    deliver(this, onSuccess, onError);
                } finally {
                    setWaitCursor(owner, false);
                    IN_FLIGHT.remove(this);
                }
            }
        };
        IN_FLIGHT.add(worker);
        worker.execute();
    }

    /**
     * Keyed latest-wins variant: if another task with the same {@code key} starts before this one
     * completes, the older result is silently dropped so rapid UI refreshes never race out-of-order.
     */
    public static <T> void runLatest(String key,
                                     Component owner,
                                     Callable<T> backgroundWork,
                                     Consumer<T> onSuccess,
                                     Consumer<Throwable> onError) {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(backgroundWork, "backgroundWork");
        AtomicLong counter = GENERATIONS.computeIfAbsent(key, k -> new AtomicLong(0L));
        long myGen = counter.incrementAndGet();

        setWaitCursor(owner, true);
        SwingWorker<T, Void> worker = new SwingWorker<>() {
            @Override
            protected T doInBackground() throws Exception {
                return backgroundWork.call();
            }

            @Override
            protected void done() {
                try {
                    if (counter.get() != myGen) {
                        return; // Superseded by a newer request for the same key
                    }
                    deliver(this, onSuccess, onError);
                } finally {
                    setWaitCursor(owner, false);
                    IN_FLIGHT.remove(this);
                }
            }
        };
        IN_FLIGHT.add(worker);
        worker.execute();
    }

    /**
     * Hands a finished worker's outcome to the caller on the EDT.
     *
     * <p>A failure of the success handler itself — a screen that cannot show the result it was given — goes to
     * {@code onError} like a failure of the work, so the user sees it in the same place. A failure with nowhere
     * to go (no {@code onError}, or {@code onError} failing in turn) is handed to the thread's uncaught-exception
     * handler, which logs and shows it. It is not thrown: Swing runs the completions of several workers in one
     * batch, and an exception escaping one of them would skip the others. A cancelled worker delivers nothing.
     */
    private static <T> void deliver(SwingWorker<T, Void> worker, Consumer<T> onSuccess, Consumer<Throwable> onError) {
        T result;
        try {
            result = worker.get();
        } catch (CancellationException cancelled) {
            return;
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            return;
        } catch (ExecutionException ee) {
            fail(ee.getCause() != null ? ee.getCause() : ee, onError);
            return;
        }
        if (onSuccess == null) {
            return;
        }
        try {
            onSuccess.accept(result);
        } catch (RuntimeException successFailure) {
            fail(successFailure, onError);
        }
    }

    private static void fail(Throwable error, Consumer<Throwable> onError) {
        if (onError != null) {
            try {
                onError.accept(error);
                return;
            } catch (RuntimeException errorHandlerFailure) {
                error = errorHandlerFailure;
            }
        }
        Thread current = Thread.currentThread();
        current.getUncaughtExceptionHandler().uncaughtException(current, error);
    }

    private static void setWaitCursor(Component owner, boolean waiting) {
        if (owner == null) {
            return;
        }
        Runnable task = () -> {
            AtomicInteger depth;
            synchronized (WAIT_DEPTH) {
                depth = WAIT_DEPTH.computeIfAbsent(owner, k -> new AtomicInteger(0));
            }
            if (waiting) {
                if (depth.incrementAndGet() == 1) {
                    owner.setCursor(Cursor.getPredefinedCursor(Cursor.WAIT_CURSOR));
                }
            } else {
                int remaining = depth.updateAndGet(v -> Math.max(0, v - 1));
                if (remaining == 0) {
                    owner.setCursor(Cursor.getPredefinedCursor(Cursor.DEFAULT_CURSOR));
                }
            }
        };
        if (SwingUtilities.isEventDispatchThread()) {
            task.run();
        } else {
            SwingUtilities.invokeLater(task);
        }
    }
}
