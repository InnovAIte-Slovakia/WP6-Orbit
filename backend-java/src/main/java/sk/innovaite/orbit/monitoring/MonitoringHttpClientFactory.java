package sk.innovaite.orbit.monitoring;

import lombok.extern.slf4j.Slf4j;
import sk.innovaite.orbit.config.TlsSupport;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import java.net.http.HttpClient;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.time.Duration;

/**
 * Factory for creating {@link HttpClient} instances for the monitoring backends.
 *
 * <p>TLS verification uses the JVM default trust store, optionally extended with extra CA
 * certificates configured via {@code orbit.tls.ca-cert-path} / {@code ORBIT_TLS_CA_CERT_PATH}
 * (see {@link TlsSupport}). Trust-all is only enabled by explicit opt-in
 * ({@code orbit.trustAllCerts=true}).
 */
@Slf4j
public final class MonitoringHttpClientFactory {

    private MonitoringHttpClientFactory() {}

    /**
     * Build an {@link HttpClient} using the default (optionally extended) trust store.
     *
     * @param timeoutSeconds connection timeout
     * @return configured HttpClient
     */
    public static HttpClient build(int timeoutSeconds) {
        return build(timeoutSeconds, false);
    }

    /**
     * Build an {@link HttpClient} with optional trust-all mode.
     *
     * @param timeoutSeconds connection timeout
     * @param trustAll if true, trust all certificates and skip hostname verification (use with caution)
     * @return configured HttpClient
     */
    public static HttpClient build(int timeoutSeconds, boolean trustAll) {
        SSLContext sslContext = trustAll || System.getProperty("orbit.trustAllCerts", "false").equals("true")
                ? buildTrustAllContext()
                : buildSslContext();

        HttpClient.Builder builder = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(timeoutSeconds))
                .sslContext(sslContext);

        if (trustAll || System.getProperty("orbit.trustAllCerts", "false").equals("true")) {
            SSLParameters params = new SSLParameters();
            params.setAlgorithmConstraints(null);
            builder.sslParameters(params);
        }

        return builder.build();
    }

    // ── SSL Context ───────────────────────────────────────────────────────────

    private static SSLContext buildSslContext() {
        return TlsSupport.sslContext();
    }

    @SuppressWarnings({"java:S4830", "java:S4424"})
    private static SSLContext buildTrustAllContext() {
        try {
            SSLContext ctx = SSLContext.getInstance("TLS");
            TrustManager[] trustManagers = new TrustManager[]{
                new X509TrustManager() {
                    public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
                    public void checkClientTrusted(X509Certificate[] c, String a) {
                        // Trust all – intentional no-op for the trust-all fallback context
                    }
                    public void checkServerTrusted(X509Certificate[] c, String a) {
                        // Trust all – intentional no-op for the trust-all fallback context
                    }
                }
            };
            ctx.init(null, trustManagers, new SecureRandom());
            return ctx;
        } catch (Exception e) {
            throw new RuntimeException("Failed to build trust-all SSL context", e);
        }
    }
}
