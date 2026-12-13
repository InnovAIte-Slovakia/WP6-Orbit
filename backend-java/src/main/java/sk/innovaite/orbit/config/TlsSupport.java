package sk.innovaite.orbit.config;

import lombok.extern.slf4j.Slf4j;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;

/**
 * Optional, configurable extension of the JVM trust store for outbound HTTPS calls
 * (LLM API, Loki, Prometheus, Tempo, Grafana).
 *
 * <p>Additional CA certificates are read from the location given by the system property
 * {@value #PROPERTY} or, if unset, the environment variable {@value #ENV_VARIABLE}.
 * The value is a list of files and/or directories separated by the platform path separator
 * ({@code :} on Linux) or by a comma. Directories are scanned (non-recursively) for
 * {@code *.crt}, {@code *.pem} and {@code *.cer} files. Each file may contain one or more
 * PEM/DER encoded X.509 certificates.
 *
 * <p>The configured certificates are <em>added</em> to the JVM default trust store; they never
 * replace it. When nothing is configured, the JVM defaults are used unchanged.
 */
@Slf4j
public final class TlsSupport {

    /** System property holding the extra CA certificate location(s). */
    public static final String PROPERTY = "orbit.tls.ca-cert-path";
    /** Environment variable holding the extra CA certificate location(s). */
    public static final String ENV_VARIABLE = "ORBIT_TLS_CA_CERT_PATH";

    private static final List<String> CERT_EXTENSIONS = List.of(".crt", ".pem", ".cer");

    private TlsSupport() {}

    /** Configured location(s), or {@code null} when none is set. */
    public static String configuredPath() {
        String value = System.getProperty(PROPERTY);
        if (value == null || value.isBlank()) {
            value = System.getenv(ENV_VARIABLE);
        }
        return value == null || value.isBlank() ? null : value.trim();
    }

    /** Load the extra CA certificates from the configured location(s). Never throws. */
    public static List<X509Certificate> loadConfiguredCertificates() {
        return loadCertificates(configuredPath());
    }

    /** Load CA certificates from the given location list (see class Javadoc). Never throws. */
    public static List<X509Certificate> loadCertificates(String locations) {
        List<X509Certificate> result = new ArrayList<>();
        if (locations == null || locations.isBlank()) {
            return result;
        }
        for (String location : locations.split("[," + java.util.regex.Pattern.quote(java.io.File.pathSeparator) + "]")) {
            if (location.isBlank()) {
                continue;
            }
            Path path = Path.of(location.trim());
            if (Files.isDirectory(path)) {
                try (Stream<Path> files = Files.list(path)) {
                    files.filter(Files::isRegularFile)
                         .filter(TlsSupport::hasCertificateExtension)
                         .sorted()
                         .forEach(f -> readFile(f, result));
                } catch (IOException e) {
                    log.warn("TLS: cannot list CA certificate directory {}: {}", path, e.getMessage());
                }
            } else if (Files.isRegularFile(path)) {
                readFile(path, result);
            } else {
                log.warn("TLS: CA certificate location {} does not exist, ignoring", path);
            }
        }
        return result;
    }

    /**
     * Trust manager trusting the JVM default CAs plus the configured extra certificates.
     * Returns the plain JVM default trust manager when no extra certificate is configured.
     */
    public static X509TrustManager trustManager() {
        return trustManager(loadConfiguredCertificates());
    }

    /** Trust manager trusting the JVM default CAs plus the given extra certificates. */
    public static X509TrustManager trustManager(List<X509Certificate> extra) {
        try {
            X509TrustManager defaultTm = findX509TrustManager(null);
            if (extra.isEmpty()) {
                return defaultTm;
            }
            KeyStore ks = KeyStore.getInstance(KeyStore.getDefaultType());
            ks.load(null, null);
            int i = 0;
            for (X509Certificate cert : extra) {
                ks.setCertificateEntry("orbit-extra-ca-" + i++, cert);
            }
            return mergeTrustManagers(findX509TrustManager(ks), defaultTm);
        } catch (Exception e) {
            throw new IllegalStateException("Failed to build trust manager", e);
        }
    }

    /** SSL context based on {@link #trustManager()}. */
    public static SSLContext sslContext() {
        return sslContext(trustManager());
    }

    /** SSL context using the given trust manager. */
    public static SSLContext sslContext(X509TrustManager trustManager) {
        try {
            SSLContext ctx = SSLContext.getInstance("TLS");
            ctx.init(null, new TrustManager[]{trustManager}, new SecureRandom());
            return ctx;
        } catch (Exception e) {
            throw new IllegalStateException("Failed to build SSL context", e);
        }
    }

    // ── internals ─────────────────────────────────────────────────────────────

    private static boolean hasCertificateExtension(Path p) {
        Path fileName = p.getFileName();
        if (fileName == null) {
            return false;
        }
        String name = fileName.toString().toLowerCase(Locale.ROOT);
        return CERT_EXTENSIONS.stream().anyMatch(name::endsWith);
    }

    private static void readFile(Path file, List<X509Certificate> sink) {
        try (InputStream in = Files.newInputStream(file)) {
            CertificateFactory cf = CertificateFactory.getInstance("X.509");
            int before = sink.size();
            for (var c : cf.generateCertificates(in)) {
                if (c instanceof X509Certificate x509) {
                    sink.add(x509);
                }
            }
            log.info("TLS: loaded {} extra CA certificate(s) from {}", sink.size() - before, file);
        } catch (Exception e) {
            log.warn("TLS: failed to load CA certificate file {}: {}", file, e.getMessage());
        }
    }

    private static X509TrustManager findX509TrustManager(KeyStore keyStore) throws Exception {
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(keyStore); // null -> JVM default trust store
        for (TrustManager tm : tmf.getTrustManagers()) {
            if (tm instanceof X509TrustManager x509) {
                return x509;
            }
        }
        throw new IllegalStateException("No X509TrustManager found");
    }

    private static X509TrustManager mergeTrustManagers(X509TrustManager custom, X509TrustManager system) {
        return new X509TrustManager() {
            @Override
            public X509Certificate[] getAcceptedIssuers() {
                X509Certificate[] c = custom.getAcceptedIssuers();
                X509Certificate[] s = system.getAcceptedIssuers();
                X509Certificate[] all = new X509Certificate[c.length + s.length];
                System.arraycopy(c, 0, all, 0, c.length);
                System.arraycopy(s, 0, all, c.length, s.length);
                return all;
            }

            @Override
            public void checkClientTrusted(X509Certificate[] chain, String authType)
                    throws java.security.cert.CertificateException {
                try {
                    custom.checkClientTrusted(chain, authType);
                } catch (java.security.cert.CertificateException e) {
                    system.checkClientTrusted(chain, authType);
                }
            }

            @Override
            public void checkServerTrusted(X509Certificate[] chain, String authType)
                    throws java.security.cert.CertificateException {
                try {
                    custom.checkServerTrusted(chain, authType);
                } catch (java.security.cert.CertificateException e) {
                    system.checkServerTrusted(chain, authType);
                }
            }
        };
    }
}
