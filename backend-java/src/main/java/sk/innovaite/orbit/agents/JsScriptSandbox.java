// Generated/modified by AI opencode, used model google/claude-sonnet-5-5
package sk.innovaite.orbit.agents;

import org.mozilla.javascript.ClassShutter;
import org.mozilla.javascript.Context;
import org.mozilla.javascript.ContextFactory;
import org.mozilla.javascript.EvaluatorException;
import org.mozilla.javascript.Scriptable;
import org.mozilla.javascript.WrapFactory;

import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Runs user-provided JavaScript (Rhino) in a locked-down, time-limited environment.
 *
 * <p>Isolation (deny-by-default):
 * <ul>
 *   <li>Scope is created with {@link Context#initSafeStandardObjects()}, so {@code Packages},
 *       {@code java}, {@code JavaAdapter}, {@code JavaImporter}, {@code getClass} etc. do not exist.</li>
 *   <li>A {@link ClassShutter} rejects every Java class.</li>
 *   <li>A {@link WrapFactory} refuses to expose arbitrary Java objects to scripts.</li>
 * </ul>
 *
 * <p>Time limit:
 * <ul>
 *   <li>An instruction observer aborts the script once its deadline passes (CPU-bound loops).</li>
 *   <li>The script runs in a dedicated, bounded pool (separate from the LLM executor); the caller waits
 *       with {@code Future.get(timeout)} and cancels the task when it expires.</li>
 * </ul>
 *
 * <p>Scripts may only use variables that the caller injects into the scope
 * ({@code context}, {@code request}, {@code response}, {@code windowFrom}, {@code windowTo},
 * {@code origModelOutput}, {@code verifierModelOutput}).
 */
public class JsScriptSandbox {

    /** Default maximum wall-clock execution time of one script. */
    public static final long DEFAULT_TIMEOUT_MS = 5_000L;
    /** Default number of worker threads in the script pool. */
    public static final int DEFAULT_POOL_SIZE = 4;
    /** Default number of scripts that may wait for a free worker. */
    public static final int DEFAULT_QUEUE_SIZE = 8;

    /** Number of Rhino instructions between deadline checks. */
    private static final int INSTRUCTION_CHECK_INTERVAL = 10_000;
    /** Extra time the caller waits beyond the script deadline so the in-script abort reports first. */
    private static final long CALLER_GRACE_MS = 1_000L;

    /** Body of a script run; executes inside the sandboxed context on a worker thread. */
    @FunctionalInterface
    public interface ScriptBody<T> {
        T run(Context cx, Scriptable scope) throws Exception;
    }

    /** Raised when a script exceeds its time limit. */
    public static class ScriptTimeoutException extends Exception {
        private static final long serialVersionUID = 1L;

        public ScriptTimeoutException(long timeoutMs) {
            super("Script execution timed out after " + timeoutMs + " ms");
        }
    }

    /** Raised when the script pool is saturated. */
    public static class ScriptRejectedException extends Exception {
        private static final long serialVersionUID = 1L;

        public ScriptRejectedException() {
            super("Script executor is busy – too many scripts are running, try again later");
        }
    }

    /** Thrown from the instruction observer to abort a runaway script. */
    private static final class ScriptDeadlineError extends Error {
        private static final long serialVersionUID = 1L;

        ScriptDeadlineError() {
            super("Script deadline exceeded", null, false, false);
        }
    }

    private static final class SandboxContext extends Context {
        private volatile long deadlineNanos = Long.MAX_VALUE;

        SandboxContext(ContextFactory factory) {
            super(factory);
        }
    }

    private static final ClassShutter DENY_ALL_CLASSES = className -> false;

    private static final WrapFactory DENY_JAVA_WRAP_FACTORY = new WrapFactory() {
        {
            // Keep strings/numbers/booleans as JS primitives instead of wrapping as Java objects.
            setJavaPrimitiveWrap(false);
        }

        @Override
        public Scriptable wrapAsJavaObject(Context cx, Scriptable scope, Object javaObject, Class<?> staticType) {
            throw new EvaluatorException("Access to Java objects is not allowed in scripts");
        }

        @Override
        public Scriptable wrapNewObject(Context cx, Scriptable scope, Object obj) {
            throw new EvaluatorException("Access to Java objects is not allowed in scripts");
        }
    };

    private final long timeoutMs;
    private final ThreadPoolExecutor executor;
    private final ContextFactory factory;

    public JsScriptSandbox() {
        this(DEFAULT_TIMEOUT_MS, DEFAULT_POOL_SIZE, DEFAULT_QUEUE_SIZE);
    }

    public JsScriptSandbox(long timeoutMs, int poolSize, int queueSize) {
        this.timeoutMs = timeoutMs > 0 ? timeoutMs : DEFAULT_TIMEOUT_MS;
        int threads = Math.max(1, poolSize);
        this.executor = new ThreadPoolExecutor(
                threads, threads,
                60L, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(Math.max(1, queueSize)),
                r -> {
                    Thread t = new Thread(r, "agent-flow-js");
                    t.setDaemon(true);
                    return t;
                },
                new ThreadPoolExecutor.AbortPolicy());
        this.executor.allowCoreThreadTimeOut(true);
        this.factory = new ContextFactory() {
            @Override
            protected Context makeContext() {
                SandboxContext cx = new SandboxContext(this);
                cx.setOptimizationLevel(-1); // interpreted – required for instruction observer
                cx.setLanguageVersion(Context.VERSION_ES6);
                cx.setClassShutter(DENY_ALL_CLASSES);
                cx.setWrapFactory(DENY_JAVA_WRAP_FACTORY);
                cx.setInstructionObserverThreshold(INSTRUCTION_CHECK_INTERVAL);
                return cx;
            }

            @Override
            protected void observeInstructionCount(Context cx, int instructionCount) {
                if (System.nanoTime() - ((SandboxContext) cx).deadlineNanos > 0
                        || Thread.currentThread().isInterrupted()) {
                    throw new ScriptDeadlineError();
                }
            }
        };
    }

    public long getTimeoutMs() {
        return timeoutMs;
    }

    /** Stop the worker pool. */
    public void shutdown() {
        executor.shutdownNow();
    }

    /**
     * Execute {@code body} in a sandboxed context on the dedicated script pool.
     *
     * @throws ScriptTimeoutException  if the script exceeded the time limit
     * @throws ScriptRejectedException if the pool and its queue are full
     * @throws Exception               any exception thrown by the script or body
     */
    public <T> T execute(ScriptBody<T> body) throws Exception {
        Future<T> future;
        try {
            future = executor.submit(() -> runInSandbox(body));
        } catch (RejectedExecutionException e) {
            throw new ScriptRejectedException();
        }
        try {
            return future.get(timeoutMs + CALLER_GRACE_MS, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            future.cancel(true);
            throw new ScriptTimeoutException(timeoutMs);
        } catch (InterruptedException e) {
            future.cancel(true);
            Thread.currentThread().interrupt();
            throw e;
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof Exception ex) {
                throw ex;
            }
            throw new IllegalStateException(String.valueOf(cause), cause);
        }
    }

    private <T> T runInSandbox(ScriptBody<T> body) throws Exception {
        Context cx = factory.enterContext();
        try {
            ((SandboxContext) cx).deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
            Scriptable scope = cx.initSafeStandardObjects();
            return body.run(cx, scope);
        } catch (ScriptDeadlineError e) {
            throw new ScriptTimeoutException(timeoutMs);
        } finally {
            Context.exit();
        }
    }
}
