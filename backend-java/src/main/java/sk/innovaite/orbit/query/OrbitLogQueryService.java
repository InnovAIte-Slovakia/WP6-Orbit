package sk.innovaite.orbit.query;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import sk.innovaite.orbit.repository.db.LlmLogRepository;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/** Validates an {@link OrbitLogQueryRequest} and runs the finite orbit_llm_logs query. */
@Service
public class OrbitLogQueryService {

    private static final Logger log = LoggerFactory.getLogger(OrbitLogQueryService.class);

    /** Safety bound for the time window (a constant, not configuration). */
    static final Duration MAX_WINDOW = Duration.ofDays(31);
    static final int DEFAULT_LIMIT = 100;
    static final int MIN_LIMIT = 1;
    static final int MAX_LIMIT = 1000;

    private final LlmLogRepository repository;

    public OrbitLogQueryService(LlmLogRepository repository) {
        this.repository = repository;
    }

    /**
     * @throws OrbitLogQueryException on invalid parameters (HTTP 400)
     * @throws org.springframework.dao.DataAccessException on database failure
     */
    public List<OrbitLogEntryView> query(OrbitLogQueryRequest request) {
        OrbitLogFilter filter = toFilter(request);
        long started = System.nanoTime();
        List<OrbitLogEntryView> rows = repository.findForQuery(filter);
        long ms = Duration.ofNanos(System.nanoTime() - started).toMillis();
        log.info("orbit-logs query: window=[{}, {}), filters={}, limit={}, includeContent={}, rows={}, durationMs={}",
                filter.from(), filter.to(), describeFilters(filter), filter.limit(), filter.includeContent(), rows.size(), ms);
        return rows;
    }

    static OrbitLogFilter toFilter(OrbitLogQueryRequest r) {
        if (r == null || r.from() == null || r.to() == null) {
            throw new OrbitLogQueryException("Both 'from' and 'to' are required");
        }
        if (!r.from().isBefore(r.to())) {
            throw new OrbitLogQueryException("'from' must be before 'to'");
        }
        if (Duration.between(r.from(), r.to()).compareTo(MAX_WINDOW) > 0) {
            throw new OrbitLogQueryException("Time window must not exceed " + MAX_WINDOW.toDays() + " days");
        }
        int limit = r.limit() != null ? r.limit() : DEFAULT_LIMIT;
        if (limit < MIN_LIMIT || limit > MAX_LIMIT) {
            throw new OrbitLogQueryException("'limit' must be between " + MIN_LIMIT + " and " + MAX_LIMIT);
        }
        return new OrbitLogFilter(r.from(), r.to(), blankToNull(r.agentId()), blankToNull(r.model()),
                blankToNull(r.status()), blankToNull(r.keyAlias()), limit, Boolean.TRUE.equals(r.includeContent()));
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    private static String describeFilters(OrbitLogFilter f) {
        List<String> parts = new ArrayList<>();
        addPart(parts, "agentId", f.agentId());
        addPart(parts, "model", f.model());
        addPart(parts, "status", f.status());
        addPart(parts, "keyAlias", f.keyAlias());
        return parts.isEmpty() ? "(none)" : String.join(",", parts);
    }

    private static void addPart(List<String> parts, String name, String value) {
        if (value != null) {
            // Strip control characters so a caller cannot forge log lines.
            parts.add(name + "='" + value.replaceAll("\\p{Cntrl}", "_") + "'");
        }
    }
}
