package sk.innovaite.orbit.agents;

import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import sk.innovaite.orbit.config.AgentFlowProperties;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * Stores the UI-owned runtime agent configuration in a Kubernetes ConfigMap,
 * accessed through the in-cluster Kubernetes API using the pod's ServiceAccount.
 *
 * <p>Used by {@link AgentConfigService} when the persistence mode is
 * {@code CONFIGMAP}. This removes the need for a writable volume entirely:
 * the pod is stateless, so deployments need no PVC, no node pinning and no
 * NFS client on the workers.
 *
 * <p>In-cluster credentials are read from the standard ServiceAccount mount
 * ({@code /var/run/secrets/kubernetes.io/serviceaccount}): the API server host
 * and port from the {@code KUBERNETES_SERVICE_HOST}/{@code KUBERNETES_SERVICE_PORT}
 * environment variables, the CA certificate for TLS and the namespace from files.
 * The bearer token is re-read on every request because the kubelet rotates it.
 *
 * <p>Writes use optimistic concurrency: the ConfigMap is fetched, the YAML key
 * is replaced in the response body (preserving all other fields including
 * {@code resourceVersion}) and the object is PUT back. On a 409 conflict the
 * fetch-and-put is retried once, then the failure is surfaced to the caller.
 */
@Slf4j
final class AgentConfigMapStore {

    /** Standard in-cluster ServiceAccount mount point. */
    private static final String SA_DIR = "/var/run/secrets/kubernetes.io/serviceaccount";

    /** Key under which the runtime agents YAML is stored in the ConfigMap. */
    private static final String DATA_KEY = "runtime-agents.yml";

    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(30);

    /** Number of attempts for a save when the API server answers 409 Conflict. */
    private static final int SAVE_ATTEMPTS = 2;

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final String configMapName;

    /** Null when not running inside a Kubernetes pod (local development). */
    private final HttpClient httpClient;
    private final String baseUrl;
    private final String namespace;

    /**
     * Create the store from the agent flow properties.
     * Never throws — when not running in a Kubernetes pod the store is simply
     * unavailable ({@link #isAvailable()} returns false), so application startup
     * stays resilient; saves then fail with a clear error instead.
     *
     * @param properties agent flow configuration (persistence mode, ConfigMap name)
     */
    AgentConfigMapStore(AgentFlowProperties properties) {
        this.configMapName = properties.getRuntimeConfigMapName();
        String host = System.getenv("KUBERNETES_SERVICE_HOST");
        String port = System.getenv("KUBERNETES_SERVICE_PORT");
        if (host == null || port == null) {
            log.warn("Not running inside a Kubernetes pod (KUBERNETES_SERVICE_HOST unset) — "
                    + "ConfigMap persistence for '{}' is unavailable", configMapName);
            this.httpClient = null;
            this.baseUrl = null;
            this.namespace = null;
            return;
        }
        this.baseUrl = "https://" + host + ":" + port;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(CONNECT_TIMEOUT)
                .sslContext(buildSslContext())
                .build();
        this.namespace = readServiceAccountFile("namespace");
        log.info("ConfigMap persistence initialised: {} in namespace {}", configMapName, namespace);
    }

    /** True when the store can talk to the in-cluster Kubernetes API. */
    boolean isAvailable() {
        return httpClient != null;
    }

    /** Human-readable reference for logs and the status endpoint, e.g. {@code configmap://orbit/orbit-agents-runtime}. */
    String getConfigMapRef() {
        return namespace != null
                ? "configmap://" + namespace + "/" + configMapName
                : "configmap://" + configMapName;
    }

    /**
     * Load the runtime agents YAML from the ConfigMap.
     *
     * @return the YAML content, or empty when the ConfigMap (or its data key) does not
     *         exist yet — the caller falls back to the Git-sourced seed
     * @throws IOException when the Kubernetes API answers with an unexpected error
     */
    Optional<String> load() throws IOException {
        if (!isAvailable()) {
            return Optional.empty();
        }
        HttpResponse<String> response = exchange(baseBuilder(objectUri()).GET().build());
        if (response.statusCode() == 404) {
            return Optional.empty();
        }
        if (response.statusCode() != 200) {
            throw new IOException("Kubernetes API GET " + objectUri() + " failed: HTTP "
                    + response.statusCode() + " " + truncate(response.body()));
        }
        Map<String, Object> configMap = parseBody(response.body());
        Object content = dataMap(configMap).get(DATA_KEY);
        if (content == null) {
            log.warn("ConfigMap {} exists but has no '{}' key — treating as first boot", configMapName, DATA_KEY);
            return Optional.empty();
        }
        return Optional.of(String.valueOf(content));
    }

    /**
     * Save the runtime agents YAML to the ConfigMap.
     * Creates the ConfigMap when it does not exist yet; otherwise replaces the
     * YAML key via PUT with the fetched resourceVersion (optimistic locking).
     * A 409 Conflict is retried once with a fresh fetch.
     *
     * @param yaml the new YAML content
     * @throws IOException when the save fails — the caller must treat this as
     *                     "the change was NOT saved and will be lost on restart"
     */
    void save(String yaml) throws IOException {
        if (!isAvailable()) {
            throw new IOException("ConfigMap persistence is unavailable (not running inside a Kubernetes pod) "
                    + "— your change was NOT saved and will be lost on restart.");
        }
        IOException lastFailure = null;
        for (int attempt = 1; attempt <= SAVE_ATTEMPTS; attempt++) {
            HttpResponse<String> current = exchange(baseBuilder(objectUri()).GET().build());

            HttpResponse<String> write;
            if (current.statusCode() == 404) {
                write = writeJson(collectionUri(), "POST", objectMapper.writeValueAsString(newConfigMap(yaml)));
            } else if (current.statusCode() == 200) {
                Map<String, Object> configMap = parseBody(current.body());
                dataMap(configMap).put(DATA_KEY, yaml);
                write = writeJson(objectUri(), "PUT", objectMapper.writeValueAsString(configMap));
            } else {
                throw new IOException("Kubernetes API GET " + objectUri() + " failed: HTTP "
                        + current.statusCode() + " " + truncate(current.body()));
            }

            int status = write.statusCode();
            if (status == 200 || status == 201) {
                log.info("Agent config persisted to ConfigMap {} (HTTP {})", configMapName, status);
                return;
            }
            lastFailure = new IOException("Kubernetes API write to " + objectUri()
                    + " failed: HTTP " + status + " " + truncate(write.body()));
            if (status == 409 && attempt < SAVE_ATTEMPTS) {
                log.warn("Conflict (409) writing ConfigMap {} — refetching and retrying", configMapName);
            } else {
                break;
            }
        }
        throw new IOException(lastFailure.getMessage()
                + " — your change was NOT saved and will be lost on restart.", lastFailure);
    }

    // ── Kubernetes API plumbing ────────────────────────────────────────────────

    private URI objectUri() {
        return URI.create(baseUrl + "/api/v1/namespaces/" + namespace + "/configmaps/" + configMapName);
    }

    private URI collectionUri() {
        return URI.create(baseUrl + "/api/v1/namespaces/" + namespace + "/configmaps");
    }

    /** Base for every request: timeout + bearer token (re-read because the kubelet rotates it). */
    private HttpRequest.Builder baseBuilder(URI uri) throws IOException {
        return HttpRequest.newBuilder(uri)
                .timeout(REQUEST_TIMEOUT)
                .header("Authorization", "Bearer " + readToken());
    }

    /** Send a JSON POST (create) or PUT (replace) request and return the raw response. */
    private HttpResponse<String> writeJson(URI uri, String method, String body) throws IOException {
        HttpRequest.Builder builder = baseBuilder(uri).header("Content-Type", "application/json");
        HttpRequest.BodyPublisher publisher = HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8);
        HttpRequest request = "POST".equals(method) ? builder.POST(publisher).build() : builder.PUT(publisher).build();
        return exchange(request);
    }

    private HttpResponse<String> exchange(HttpRequest request) throws IOException {
        try {
            return httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while calling the Kubernetes API", e);
        } catch (IOException e) {
            throw new IOException("Kubernetes API call failed: " + e.getMessage(), e);
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> parseBody(String body) throws IOException {
        Map<String, Object> parsed = objectMapper.readValue(body, Map.class);
        return parsed != null ? parsed : new LinkedHashMap<>();
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> dataMap(Map<String, Object> configMap) {
        Object data = configMap.computeIfAbsent("data", k -> new LinkedHashMap<String, Object>());
        if (!(data instanceof Map)) {
            data = new LinkedHashMap<String, Object>();
            configMap.put("data", data);
        }
        return (Map<String, Object>) data;
    }

    private Map<String, Object> newConfigMap(String yaml) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("name", configMapName);
        metadata.put("namespace", namespace);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put(DATA_KEY, yaml);
        Map<String, Object> configMap = new LinkedHashMap<>();
        configMap.put("apiVersion", "v1");
        configMap.put("kind", "ConfigMap");
        configMap.put("metadata", metadata);
        configMap.put("data", data);
        return configMap;
    }

    // ── In-cluster credentials ─────────────────────────────────────────────────

    /** The kubelet rotates the projected token, so it is read for every request. */
    private String readToken() throws IOException {
        return readServiceAccountFile("token");
    }

    private String readServiceAccountFile(String fileName) {
        try {
            return Files.readString(Path.of(SA_DIR, fileName), StandardCharsets.UTF_8).trim();
        } catch (IOException e) {
            throw new IllegalStateException("Cannot read " + SA_DIR + "/" + fileName
                    + " — the ServiceAccount projection is missing. Is this really a pod?", e);
        }
    }

    /** Trust the cluster API server certificate (the ServiceAccount CA bundle). */
    private SSLContext buildSslContext() {
        try {
            X509Certificate caCert;
            try (var certStream = Files.newInputStream(Path.of(SA_DIR, "ca.crt"))) {
                CertificateFactory cf = CertificateFactory.getInstance("X.509");
                caCert = (X509Certificate) cf.generateCertificate(certStream);
            }
            KeyStore keyStore = KeyStore.getInstance(KeyStore.getDefaultType());
            keyStore.load(null, null);
            keyStore.setCertificateEntry("kubernetes-ca", caCert);
            TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            tmf.init(keyStore);
            SSLContext ctx = SSLContext.getInstance("TLS");
            ctx.init(null, tmf.getTrustManagers(), new SecureRandom());
            return ctx;
        } catch (Exception e) {
            throw new IllegalStateException("Failed to build SSL context from " + SA_DIR + "/ca.crt", e);
        }
    }

    private static String truncate(String body) {
        if (body == null) {
            return "";
        }
        return body.length() <= 300 ? body : body.substring(0, 300) + "…";
    }
}
