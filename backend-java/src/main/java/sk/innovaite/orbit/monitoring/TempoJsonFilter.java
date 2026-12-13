package sk.innovaite.orbit.monitoring;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Filters a Tempo (or any) JSON tree by keeping only the nodes whose dot-notation
 * path matches at least one of the configured glob patterns.
 *
 * <h3>Path syntax</h3>
 * <ul>
 *   <li>Segments are separated by {@code .}</li>
 *   <li>{@code *}  matches any single path segment (object key or array index)</li>
 *   <li>{@code **} matches zero or more path segments (recursive wildcard)</li>
 *   <li>{@code ?}  matches any single character within a segment (no dot)</li>
 *   <li>Matching is case-insensitive</li>
 * </ul>
 *
 * <h3>Key-value filter syntax</h3>
 * <p>Array elements can be filtered by a sibling field value using bracket notation:
 * <pre>
 *   **.attributes[key=sydafa.*]
 *       → keep only attributes array elements where element.key matches "sydafa.*"
 *       → the whole element (both key and value) is included
 *
 *   **.attributes[key=sydafa.rules.*]
 *       → keep only attributes where key starts with "sydafa.rules."
 * </pre>
 *
 * <h3>Path examples</h3>
 * <pre>
 *   batches.*.scopeSpans.*.spans.*.name
 *       → keep only the "name" field of every span
 *
 *   batches.**.attributes
 *       → keep any "attributes" node at any depth under "batches"
 *
 *   x.**.y
 *       → keep "y" at any depth under "x"  (x.y, x.a.y, x.a.b.y, …)
 * </pre>
 *
 * <p>When the filter list is empty, the original JSON is returned unchanged.
 */
@Slf4j
public class TempoJsonFilter {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** Regex to detect bracket filter: fieldName=valueGlob inside [...] */
    private static final Pattern BRACKET_FILTER = Pattern.compile("^([^\\[]+)\\[([^=\\]]+)=([^\\]]+)\\]$");

    /**
     * A single segment in a compiled glob pattern.
     * May be a plain glob segment or a key=value filter segment.
     */
    sealed interface Seg permits Seg.Plain, Seg.DoubleStar, Seg.KeyValue {
        /** Plain glob segment: *, ?, or literal */
        record Plain(String glob) implements Seg {}
        /** ** wildcard: matches zero or more segments */
        record DoubleStar() implements Seg {}
        /**
         * Key-value filter: matches an array element where element[field] matches valueGlob.
         * The segment also carries the array field name (e.g. "attributes").
         */
        record KeyValue(String arrayField, String filterField, String valueGlob) implements Seg {}
    }

    /**
     * A compiled glob pattern stored as a list of segments.
     */
    public record GlobPattern(List<Seg> segments, String original) {}

    /**
     * Parse a comma-separated filter string into a list of compiled glob patterns.
     *
     * @param filterSpec comma-separated dot-path glob patterns; null/blank → empty list
     * @return list of compiled patterns (empty = no filtering)
     */
    public static List<GlobPattern> parsePatterns(String filterSpec) {
        List<GlobPattern> patterns = new ArrayList<>();
        if (filterSpec == null || filterSpec.isBlank()) return patterns;

        for (String raw : filterSpec.split(",")) {
            String trimmed = raw.trim();
            if (trimmed.isEmpty()) continue;
            try {
                patterns.add(compilePattern(trimmed));
            } catch (Exception e) {
                log.warn("Invalid JSON filter pattern '{}': {}", trimmed, e.getMessage());
            }
        }
        return patterns;
    }

    private static GlobPattern compilePattern(String spec) {
        // Split on dots, but be careful: bracket expressions may contain dots in value globs
        // We split on "." that are NOT inside brackets
        List<String> rawSegs = splitOnDots(spec);
        List<Seg> segs = new ArrayList<>();
        for (int i = 0; i < rawSegs.size(); i++) {
            String s = rawSegs.get(i);
            if (s.equals("**")) {
                segs.add(new Seg.DoubleStar());
            } else {
                // Check for bracket filter: e.g. "attributes[key=sydafa.*]"
                Matcher m = BRACKET_FILTER.matcher(s);
                if (m.matches()) {
                    String arrayField = m.group(1);  // e.g. "attributes"
                    String filterField = m.group(2); // e.g. "key"
                    String valueGlob = m.group(3);   // e.g. "sydafa.*"
                    segs.add(new Seg.Plain(arrayField));
                    segs.add(new Seg.KeyValue(arrayField, filterField, valueGlob));
                } else {
                    segs.add(new Seg.Plain(s));
                }
            }
        }
        return new GlobPattern(segs, spec);
    }

    /** Split a pattern string on '.' but not inside brackets [...] */
    private static List<String> splitOnDots(String s) {
        List<String> parts = new ArrayList<>();
        int depth = 0;
        int start = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '[') depth++;
            else if (c == ']') depth--;
            else if (c == '.' && depth == 0) {
                parts.add(s.substring(start, i));
                start = i + 1;
            }
        }
        parts.add(s.substring(start));
        return parts;
    }

    /**
     * Apply the filter patterns to a raw JSON string.
     *
     * @param json     raw JSON string (Tempo trace response)
     * @param patterns compiled patterns from {@link #parsePatterns(String)}
     * @return filtered JSON string; original JSON if patterns is empty; error message on parse failure
     */
    public static String applyFilter(String json, List<GlobPattern> patterns) {
        if (patterns == null || patterns.isEmpty()) return json;
        if (json == null || json.isBlank()) return json;

        try {
            JsonNode root = MAPPER.readTree(json);
            JsonNode filtered = filterNode(root, List.of(), patterns);
            JsonNode pruned = pruneEmpty(filtered);
            return MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(
                    pruned != null ? pruned : MAPPER.createObjectNode());
        } catch (Exception e) {
            log.warn("Failed to apply JSON filter: {}", e.getMessage());
            return json;
        }
    }

    /** Fields that are implicitly injected into every filtered object that has other content. */
    private static final java.util.Set<String> IMPLICIT_ID_FIELDS =
            java.util.Set.of("spanId", "traceId");

    /**
     * Recursively filter a JSON node, keeping only paths that match at least one pattern.
     *
     * @param node     current JSON node
     * @param pathSegs path segments to this node (empty list for root)
     * @param patterns compiled include patterns
     * @return filtered node (may be empty object/array if nothing matched)
     */

    private static JsonNode filterNode(JsonNode node, List<String> pathSegs, List<GlobPattern> patterns) {
        if (node == null || node.isNull() || node.isMissingNode()) return node;
        if (node.isObject()) return filterObjectNode((ObjectNode) node, pathSegs, patterns);
        if (node.isArray()) return filterArrayNode((ArrayNode) node, pathSegs, patterns);
        return filterScalarNode(node, pathSegs, patterns);
    }

    private static JsonNode filterObjectNode(ObjectNode node, List<String> pathSegs, List<GlobPattern> patterns) {
        ObjectNode result = MAPPER.createObjectNode();
        for (var entry : (Iterable<java.util.Map.Entry<String, JsonNode>>) node::fields) {
            String key = entry.getKey();
            if (IMPLICIT_ID_FIELDS.contains(key)) continue;
            List<String> childSegs = append(pathSegs, key);
            JsonNode child = entry.getValue();
            addFilteredChildToObject(result, key, child, childSegs, patterns);
        }
        if (result.size() > 0) {
            injectImplicitIdFields(result, node);
        }
        return result;
    }

    private static void addFilteredChildToObject(ObjectNode result, String key, JsonNode child,
                                                  List<String> childSegs, List<GlobPattern> patterns) {
        if (matchesAnyPattern(childSegs, patterns)) {
            result.set(key, child);
        } else if (isPrefixOfAnyPattern(childSegs, patterns)) {
            JsonNode filtered = filterNode(child, childSegs, patterns);
            if (filtered != null && !filtered.isMissingNode() && (!filtered.isObject() || filtered.size() > 0)) {
                result.set(key, filtered);
            }
        }
    }

    private static void injectImplicitIdFields(ObjectNode result, JsonNode source) {
        for (String idField : IMPLICIT_ID_FIELDS) {
            JsonNode idNode = source.get(idField);
            if (idNode != null && !idNode.isMissingNode()) {
                result.set(idField, idNode);
            }
        }
    }

    private static JsonNode filterArrayNode(ArrayNode node, List<String> pathSegs, List<GlobPattern> patterns) {
        ArrayNode result = MAPPER.createArrayNode();
        List<Seg.KeyValue> kvFilters = getKeyValueFilters(pathSegs, patterns);
        for (int i = 0; i < node.size(); i++) {
            JsonNode element = node.get(i);
            List<String> childSegs = append(pathSegs, "*");
            addFilteredElement(result, element, childSegs, kvFilters, patterns);
        }
        return result;
    }

    private static void addFilteredElement(ArrayNode result, JsonNode element,
                                           List<String> childSegs, List<Seg.KeyValue> kvFilters,
                                           List<GlobPattern> patterns) {
        if (!kvFilters.isEmpty()) {
            if (elementMatchesAnyKvFilter(element, kvFilters)) {
                result.add(element);
            }
        } else if (matchesAnyPattern(childSegs, patterns)) {
            result.add(element);
        } else if (isPrefixOfAnyPattern(childSegs, patterns)) {
            JsonNode filtered = filterNode(element, childSegs, patterns);
            if (filtered != null && !filtered.isMissingNode() && (!filtered.isObject() || filtered.size() > 0)) {
                result.add(filtered);
            }
        }
    }

    private static JsonNode filterScalarNode(JsonNode node, List<String> pathSegs, List<GlobPattern> patterns) {
        if (matchesAnyPattern(pathSegs, patterns)) {
            return node;
        }
        return MAPPER.missingNode();
    }

    /**
     * Returns KeyValue filter segments that apply to the current array path.
     * A KeyValue filter applies when the pattern's segments up to (but not including)
     * the KeyValue segment match the current path.
     */
    private static List<Seg.KeyValue> getKeyValueFilters(List<String> arrayPath, List<GlobPattern> patterns) {
        List<Seg.KeyValue> result = new ArrayList<>();
        for (GlobPattern p : patterns) {
            List<Seg> segs = p.segments();
            // Find KeyValue segments in the pattern
            for (int i = 0; i < segs.size(); i++) {
                if (segs.get(i) instanceof Seg.KeyValue kv) {
                    // The segments before this KeyValue should match the array path
                    // (the segment before KeyValue is a Plain segment for the array field name)
                    List<Seg> prefixSegs = segs.subList(0, i); // segments before the KeyValue
                    if (pathMatchesSegments(arrayPath, prefixSegs)) {
                        result.add(kv);
                    }
                }
            }
        }
        return result;
    }

    /**
     * Check if a path exactly matches a list of pattern segments (no prefix mode).
     */
    private static boolean pathMatchesSegments(List<String> path, List<Seg> segs) {
        return matchSegments(segs, 0, path, 0, false);
    }

    /**
     * Check if an array element matches any of the key-value filters.
     * The element must have a field matching filterField whose value (as text) matches valueGlob.
     */
    private static boolean elementMatchesAnyKvFilter(JsonNode element, List<Seg.KeyValue> kvFilters) {
        if (!element.isObject()) return false;
        for (Seg.KeyValue kv : kvFilters) {
            JsonNode fieldNode = element.get(kv.filterField());
            if (fieldNode != null) {
                String fieldValue = fieldNode.isTextual() ? fieldNode.asText() : fieldNode.toString();
                if (globMatches(kv.valueGlob(), fieldValue)) {
                    return true;
                }
            }
        }
        return false;
    }

    // ── Pattern matching ──────────────────────────────────────────────────────

    static boolean matchesAnyPattern(List<String> pathSegs, List<GlobPattern> patterns) {
        for (GlobPattern p : patterns) {
            if (matchSegments(p.segments(), 0, pathSegs, 0, false)) return true;
        }
        return false;
    }

    static boolean isPrefixOfAnyPattern(List<String> pathSegs, List<GlobPattern> patterns) {
        for (GlobPattern p : patterns) {
            if (matchSegments(p.segments(), 0, pathSegs, 0, true)) return true;
        }
        return false;
    }

    /**
     * Recursive segment-based glob matching with {@code **} and KeyValue support.
     *
     * @param segs      pattern segments
     * @param pi        current index in pattern segments
     * @param path      path segments
     * @param si        current index in path
     * @param prefixOk  if true, exhausted path counts as match (prefix check mode)
     */
    private enum GuardResult {
        MATCH, NO_MATCH, CONTINUE
    }

    private static boolean matchSegments(List<Seg> segs, int pi,
                                         List<String> path, int si,
                                         boolean prefixOk) {
        GuardResult guard = checkExhaustionGuards(segs, pi, path, si, prefixOk);
        if (guard != GuardResult.CONTINUE) return guard == GuardResult.MATCH;

        Seg seg = segs.get(pi);
        if (seg instanceof Seg.DoubleStar) return matchDoubleStarSegment(segs, pi, path, si, prefixOk);
        if (seg instanceof Seg.KeyValue) return matchKeyValueSegment(segs, pi, path, si, prefixOk);
        if (seg instanceof Seg.Plain plain) return matchPlainSegment(plain, segs, pi, path, si, prefixOk);
        return false;
    }

    private static GuardResult checkExhaustionGuards(List<Seg> segs, int pi,
                                                     List<String> path, int si,
                                                     boolean prefixOk) {
        if (pi == segs.size() && si == path.size()) return GuardResult.MATCH;
        if (pi == segs.size()) return GuardResult.NO_MATCH;
        if (si == path.size()) {
            if (prefixOk) return GuardResult.MATCH;
            for (int i = pi; i < segs.size(); i++) {
                if (!(segs.get(i) instanceof Seg.DoubleStar)) return GuardResult.NO_MATCH;
            }
            return GuardResult.MATCH;
        }
        return GuardResult.CONTINUE;
    }

    private static boolean matchDoubleStarSegment(List<Seg> segs, int pi,
                                                   List<String> path, int si,
                                                   boolean prefixOk) {
        if (matchSegments(segs, pi + 1, path, si, prefixOk)) return true;
        return matchSegments(segs, pi, path, si + 1, prefixOk);
    }

    private static boolean matchKeyValueSegment(List<Seg> segs, int pi,
                                                 List<String> path, int si,
                                                 boolean prefixOk) {
        if (path.get(si).equals("*")) {
            return matchSegments(segs, pi + 1, path, si + 1, prefixOk);
        }
        return false;
    }

    private static boolean matchPlainSegment(Seg.Plain plain, List<Seg> segs, int pi,
                                              List<String> path, int si,
                                              boolean prefixOk) {
        if (plainSegmentMatches(plain.glob(), path.get(si))) {
            return matchSegments(segs, pi + 1, path, si + 1, prefixOk);
        }
        return false;
    }

    /**
     * Returns true if a plain pattern glob matches a path segment.
     * Path segment "*" (array index) only matches the wildcard pattern "*",
     * NOT literal/glob patterns like "kind". This prevents array traversal
     * from incorrectly matching named field patterns.
     */
    private static boolean plainSegmentMatches(String patGlob, String pathSeg) {
        if (patGlob.equals("*")) return true;
        if (pathSeg.equals("*")) return false; // array index only matches "*" wildcard, not named fields
        return globMatches(patGlob, pathSeg);
    }

    /**
     * Simple glob match: supports {@code *} (any chars, no dot), {@code ?} (single char).
     * Case-insensitive.
     */
    private static boolean globMatches(String glob, String value) {
        if (!glob.contains("*") && !glob.contains("?")) {
            return glob.equalsIgnoreCase(value);
        }
        return globMatchRec(glob, 0, value, 0);
    }

    private static boolean globMatchRec(String glob, int gi, String value, int vi) {
        if (gi == glob.length() && vi == value.length()) return true;
        if (gi == glob.length()) return false;

        char gc = glob.charAt(gi);
        if (gc == '*') {
            // * matches zero or more chars (no dot restriction in value globs)
            if (globMatchRec(glob, gi + 1, value, vi)) return true;
            return vi < value.length() && globMatchRec(glob, gi, value, vi + 1);
        }
        if (vi == value.length()) return false;
        char vc = value.charAt(vi);
        if (gc == '?' || Character.toLowerCase(gc) == Character.toLowerCase(vc)) {
            return globMatchRec(glob, gi + 1, value, vi + 1);
        }
        return false;
    }

    // ── Post-filter cleanup ───────────────────────────────────────────────────

    /**
     * Recursively remove empty objects and empty arrays from a JSON node.
     * Returns null if the node itself becomes empty after pruning.
     * Objects that contain ONLY implicit identifier fields (spanId, traceId) are
     * also treated as empty and pruned — they carry no real filtered content.
     */
    private static JsonNode pruneEmpty(JsonNode node) {
        if (node == null || node.isNull() || node.isMissingNode()) return null;
        if (node.isObject()) return pruneObjectNode((ObjectNode) node);
        if (node.isArray()) return pruneArrayNode((ArrayNode) node);
        return node;
    }

    private static JsonNode pruneObjectNode(ObjectNode node) {
        ObjectNode result = MAPPER.createObjectNode();
        for (var entry : (Iterable<java.util.Map.Entry<String, JsonNode>>) node::fields) {
            JsonNode pruned = pruneEmpty(entry.getValue());
            if (pruned != null) {
                result.set(entry.getKey(), pruned);
            }
        }
        if (result.size() == 0) return null;
        return hasNonImplicitContent(result) ? result : null;
    }

    private static boolean hasNonImplicitContent(ObjectNode node) {
        var it = node.fieldNames();
        while (it.hasNext()) {
            if (!IMPLICIT_ID_FIELDS.contains(it.next())) {
                return true;
            }
        }
        return false;
    }

    private static JsonNode pruneArrayNode(ArrayNode node) {
        ArrayNode result = MAPPER.createArrayNode();
        for (JsonNode element : node) {
            JsonNode pruned = pruneEmpty(element);
            if (pruned != null) {
                result.add(pruned);
            }
        }
        return result.size() > 0 ? result : null;
    }

    // ── Utility ───────────────────────────────────────────────────────────────

    private static List<String> append(List<String> list, String item) {
        List<String> result = new ArrayList<>(list.size() + 1);
        result.addAll(list);
        result.add(item);
        return result;
    }
}
