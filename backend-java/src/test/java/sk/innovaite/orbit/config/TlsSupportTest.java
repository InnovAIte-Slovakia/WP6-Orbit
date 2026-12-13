package sk.innovaite.orbit.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.net.ssl.X509TrustManager;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.cert.X509Certificate;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

class TlsSupportTest {

    @TempDir
    Path tmp;

    /** Generates a self-signed certificate with the JDK keytool and exports it as PEM. */
    private Path generatePem(String name, String cn) throws Exception {
        Path ks = tmp.resolve(name + ".p12");
        Path pem = tmp.resolve(name + ".crt");
        String keytool = Path.of(System.getProperty("java.home"), "bin", "keytool").toString();
        run(keytool, "-genkeypair", "-alias", name, "-keyalg", "RSA", "-keysize", "2048",
                "-dname", "CN=" + cn, "-validity", "30", "-storetype", "PKCS12",
                "-keystore", ks.toString(), "-storepass", "changeit");
        run(keytool, "-exportcert", "-rfc", "-alias", name, "-keystore", ks.toString(),
                "-storepass", "changeit", "-file", pem.toString());
        return pem;
    }

    private static void run(String... cmd) throws Exception {
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        p.getInputStream().readAllBytes();
        assertThat(p.waitFor(30, TimeUnit.SECONDS)).isTrue();
        assertThat(p.exitValue()).isZero();
    }

    @Test
    @DisplayName("null / blank location yields no certificates")
    void noLocation() {
        assertThat(TlsSupport.loadCertificates(null)).isEmpty();
        assertThat(TlsSupport.loadCertificates("  ")).isEmpty();
    }

    @Test
    @DisplayName("missing path is ignored without throwing")
    void missingPath() {
        assertThat(TlsSupport.loadCertificates(tmp.resolve("nope.crt").toString())).isEmpty();
    }

    @Test
    @DisplayName("loads a single PEM file")
    void singleFile() throws Exception {
        Path pem = generatePem("a", "test-ca-a");
        List<X509Certificate> certs = TlsSupport.loadCertificates(pem.toString());
        assertThat(certs).hasSize(1);
        assertThat(certs.get(0).getSubjectX500Principal().getName()).contains("test-ca-a");
    }

    @Test
    @DisplayName("scans a directory for .crt/.pem/.cer and ignores other files")
    void directory() throws Exception {
        Path dir = Files.createDirectory(tmp.resolve("certs"));
        Files.move(generatePem("a", "ca-a"), dir.resolve("a.crt"));
        Files.move(generatePem("b", "ca-b"), dir.resolve("b.pem"));
        Files.writeString(dir.resolve("readme.txt"), "not a certificate", StandardCharsets.UTF_8);
        assertThat(TlsSupport.loadCertificates(dir.toString())).hasSize(2);
    }

    @Test
    @DisplayName("supports comma and path-separator separated lists")
    void multipleLocations() throws Exception {
        Path a = generatePem("a", "ca-a");
        Path b = generatePem("b", "ca-b");
        assertThat(TlsSupport.loadCertificates(a + "," + b)).hasSize(2);
        assertThat(TlsSupport.loadCertificates(a + File.pathSeparator + b)).hasSize(2);
    }

    @Test
    @DisplayName("an invalid file is skipped, valid ones are still loaded")
    void invalidFileSkipped() throws Exception {
        Path bad = Files.writeString(tmp.resolve("bad.crt"), "garbage", StandardCharsets.UTF_8);
        Path good = generatePem("g", "ca-good");
        assertThat(TlsSupport.loadCertificates(bad + "," + good)).hasSize(1);
    }

    @Test
    @DisplayName("extra certificates extend, not replace, the JVM default trust store")
    void trustManagerExtendsDefaults() throws Exception {
        Path pem = generatePem("a", "ca-a");
        List<X509Certificate> extra = TlsSupport.loadCertificates(pem.toString());
        X509TrustManager defaults = TlsSupport.trustManager(List.of());
        X509TrustManager merged = TlsSupport.trustManager(extra);

        assertThat(merged.getAcceptedIssuers()).hasSize(defaults.getAcceptedIssuers().length + 1);
        assertThat(merged.getAcceptedIssuers()).contains(extra.get(0));
        // self-signed cert: trusted only through the merged manager
        assertThat(defaults.getAcceptedIssuers()).doesNotContain(extra.get(0));
        merged.checkServerTrusted(new X509Certificate[]{extra.get(0)}, "RSA");
    }

    @Test
    @DisplayName("sslContext can be created with and without extra certificates")
    void sslContext() throws Exception {
        assertThat(TlsSupport.sslContext(TlsSupport.trustManager(List.of()))).isNotNull();
        Path pem = generatePem("a", "ca-a");
        assertThat(TlsSupport.sslContext(TlsSupport.trustManager(TlsSupport.loadCertificates(pem.toString()))))
                .isNotNull();
    }
}
