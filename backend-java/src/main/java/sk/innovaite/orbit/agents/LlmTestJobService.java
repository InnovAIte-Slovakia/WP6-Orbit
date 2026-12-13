package sk.innovaite.orbit.agents;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import jakarta.annotation.PreDestroy;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

/**
 * Runs the UI editor "Verifier Test" / "LLM Judgement Test" LLM calls in the background.
 *
 * <p>Those calls can take many minutes, which is longer than the idle timeout of reverse proxies
 * between the browser and the backend (a synchronous request gets a 504 after ~60 s). Instead the
 * controller submits the call here, returns a job id at once and the UI polls for the result, so no
 * HTTP request stays open for long.
 *
 * <p>Jobs are kept in memory only: they are lost on restart and are not shared between replicas.
 * That is acceptable for an interactive editor test; the UI shows an error when a job is unknown.
 */
@Service
@Slf4j
public class LlmTestJobService {

    /** How long a finished job stays available for polling. */
    static final Duration RESULT_TTL = Duration.ofMinutes(30);
    /** Hard cap on the number of retained jobs, protects memory if the UI misbehaves. */
    static final int MAX_JOBS = 200;

    public enum Status { RUNNING, DONE, FAILED, CANCELLED }

    /** Mutable job state; all fields are written from the worker thread and read by pollers. */
    private static final class Job {
        private final Instant createdAt = Instant.now();
        private volatile Status status = Status.RUNNING;
        private volatile Map<String, Object> result;
        private volatile String error;
        private volatile Instant finishedAt;
        private volatile Future<?> future;
    }

    private final Map<String, Job> jobs = new ConcurrentHashMap<>();
    private final AtomicInteger threadCounter = new AtomicInteger();
    private final ExecutorService executor = Executors.newCachedThreadPool(daemonThreadFactory());

    private ThreadFactory daemonThreadFactory() {
        return r -> {
            Thread t = new Thread(r, "llm-test-job-" + threadCounter.incrementAndGet());
            t.setDaemon(true);
            return t;
        };
    }

    /**
     * Submits a call. The supplier must return the same map shape as the synchronous service
     * methods: a result map, or a map containing an {@code error} key on failure.
     *
     * @return the job id to poll with {@link #snapshot(String)}
     */
    public String submit(Supplier<Map<String, Object>> call) {
        evictExpired();
        String id = UUID.randomUUID().toString();
        Job job = new Job();
        jobs.put(id, job);
        job.future = executor.submit(() -> run(id, job, call));
        return id;
    }

    private void run(String id, Job job, Supplier<Map<String, Object>> call) {
        try {
            Map<String, Object> result = call.get();
            if (job.status == Status.CANCELLED) {
                return;
            }
            Object error = result == null ? null : result.get("error");
            if (error != null) {
                job.error = String.valueOf(error);
                finish(job, Status.FAILED);
            } else {
                job.result = result == null ? Map.of() : result;
                finish(job, Status.DONE);
            }
        } catch (Exception e) {
            log.error("LLM test job {} failed", id, e);
            if (job.status != Status.CANCELLED) {
                job.error = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
                finish(job, Status.FAILED);
            }
        }
    }

    private void finish(Job job, Status status) {
        job.finishedAt = Instant.now();
        job.status = status;
    }

    /** Returns the current state of a job, or empty if it is unknown or already expired. */
    public Optional<Map<String, Object>> snapshot(String id) {
        Job job = jobs.get(id);
        if (job == null) {
            return Optional.empty();
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("jobId", id);
        out.put("status", job.status.name());
        if (job.status == Status.DONE) {
            out.put("result", job.result);
        } else if (job.status == Status.FAILED) {
            out.put("error", job.error);
        }
        return Optional.of(out);
    }

    /** Cancels a running job. Returns false if the job is unknown. */
    public boolean cancel(String id) {
        Job job = jobs.get(id);
        if (job == null) {
            return false;
        }
        if (job.status == Status.RUNNING) {
            finish(job, Status.CANCELLED);
            Future<?> f = job.future;
            if (f != null) {
                f.cancel(true);
            }
        }
        return true;
    }

    private void evictExpired() {
        Instant cutoff = Instant.now().minus(RESULT_TTL);
        jobs.entrySet().removeIf(e -> {
            Job j = e.getValue();
            Instant ref = j.finishedAt != null ? j.finishedAt : null;
            return ref != null && ref.isBefore(cutoff);
        });
        // Safety net: a job that never finished (hung LLM call) is dropped after a long grace period.
        Instant stuckCutoff = Instant.now().minus(Duration.ofHours(2));
        jobs.entrySet().removeIf(e -> e.getValue().finishedAt == null
                && e.getValue().createdAt.isBefore(stuckCutoff));
        if (jobs.size() >= MAX_JOBS) {
            jobs.entrySet().stream()
                    .filter(e -> e.getValue().finishedAt != null)
                    .min((a, b) -> a.getValue().finishedAt.compareTo(b.getValue().finishedAt))
                    .ifPresent(e -> jobs.remove(e.getKey()));
        }
    }

    @PreDestroy
    void shutdown() {
        executor.shutdownNow();
    }
}
