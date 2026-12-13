package sk.innovaite.orbit.agents;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LlmTestJobServiceTest {

    private final LlmTestJobService service = new LlmTestJobService();

    @AfterEach
    void tearDown() {
        service.shutdown();
    }

    private Map<String, Object> awaitFinished(String id) throws InterruptedException {
        for (int i = 0; i < 100; i++) {
            Map<String, Object> snap = service.snapshot(id).orElseThrow();
            if (!"RUNNING".equals(snap.get("status"))) {
                return snap;
            }
            Thread.sleep(20);
        }
        throw new AssertionError("job did not finish");
    }

    @Test
    void successfulCallEndsDoneWithResult() throws Exception {
        String id = service.submit(() -> Map.of("verifierModelOutput", "hi", "modelUsed", "m"));
        Map<String, Object> snap = awaitFinished(id);
        assertEquals("DONE", snap.get("status"));
        assertEquals(Map.of("verifierModelOutput", "hi", "modelUsed", "m"), snap.get("result"));
    }

    @Test
    void errorMapEndsFailed() throws Exception {
        String id = service.submit(() -> Map.of("error", "boom"));
        Map<String, Object> snap = awaitFinished(id);
        assertEquals("FAILED", snap.get("status"));
        assertEquals("boom", snap.get("error"));
    }

    @Test
    void thrownExceptionEndsFailed() throws Exception {
        String id = service.submit(() -> { throw new IllegalStateException("bad"); });
        Map<String, Object> snap = awaitFinished(id);
        assertEquals("FAILED", snap.get("status"));
        assertEquals("bad", snap.get("error"));
    }

    @Test
    void runningJobReportsRunningAndCanBeCancelled() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        String id = service.submit(() -> {
            started.countDown();
            try {
                Thread.sleep(60_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return Map.of("ok", true);
        });
        assertTrue(started.await(2, TimeUnit.SECONDS));
        assertEquals("RUNNING", service.snapshot(id).orElseThrow().get("status"));

        assertTrue(service.cancel(id));
        Thread.sleep(100);
        assertEquals("CANCELLED", service.snapshot(id).orElseThrow().get("status"));
    }

    @Test
    void unknownJobIsEmptyAndNotCancellable() {
        assertTrue(service.snapshot("nope").isEmpty());
        assertFalse(service.cancel("nope"));
    }
}
