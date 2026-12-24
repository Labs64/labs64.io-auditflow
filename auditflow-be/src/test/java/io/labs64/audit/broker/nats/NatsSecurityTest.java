package io.labs64.audit.broker.nats;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.ssl.DefaultSslBundleRegistry;
import org.springframework.boot.ssl.SslBundle;
import org.springframework.boot.ssl.SslStoreBundle;
import org.testcontainers.images.builder.Transferable;
import org.testcontainers.junit.jupiter.Testcontainers;

import io.labs64.audit.broker.BrokerMessage;
import io.labs64.audit.broker.Destination;
import io.labs64.audit.broker.IngestConsumer;
import io.labs64.audit.broker.MessageBroker;
import io.labs64.audit.delivery.DeliveryWorker;
import io.nats.client.Connection;
import io.nats.client.NKey;
import io.nats.client.Nats;

/** Authentication and TLS against real servers, accepted and refused. */
@Testcontainers(disabledWithoutDocker = true)
class NatsSecurityTest {

    private static final char[] STORE_PASSWORD = "changeit".toCharArray();

    @Test
    void userAndPassword() throws Exception {
        try (NatsServer server = new NatsServer("--user", "u", "--pass", "right")) {
            server.start();
            assertConnects(server.url(), Map.of("auth.username", "u", "auth.password", "right"));
            assertRefused(server.url(), Map.of("auth.username", "u", "auth.password", "wrong"));
        }
    }

    @Test
    void token() throws Exception {
        try (NatsServer server = new NatsServer("--auth", "t0ken")) {
            server.start();
            assertConnects(server.url(), Map.of("auth.token", "t0ken"));
            assertRefused(server.url(), Map.of("auth.token", "wrong"));
        }
    }

    /** The permissions the documentation tells an operator to give the user are enough for everything the adapter does. */
    @Test
    void theDocumentedPermissionsAreEnough() throws Exception {
        String config = """
                authorization { users = [ { user: u, password: p, permissions: {
                  publish: [ "labs64.audit.>", "$JS.API.>", "$JS.ACK.>" ]
                  subscribe: [ "_INBOX.>" ]
                } } ] }
                """;
        try (NatsServer server = new NatsServer("--config", "/nats.conf")
                .withCopyToContainer(Transferable.of(config), "/nats.conf")) {
            server.start();
            NatsBrokerProperties properties = NatsServer.properties(server.url(), Map.of("auth.username", "u", "auth.password", "p"));
            try (NatsConnector connector = NatsServer.connect(properties)) {
                NatsTopology topology = new NatsTopology(connector, properties);
                NatsMessageBroker broker = new NatsMessageBroker(connector, topology, Duration.ofSeconds(3));
                IngestConsumer ingest = mock(IngestConsumer.class);
                NatsConsumers consumers = new NatsConsumers(broker, topology, properties.consumers(), ingest,
                        mock(DeliveryWorker.class), 1,
                        new NatsConsumers.DeliverySettings(true, 1, 50, Duration.ZERO, Duration.ZERO));
                consumers.running = true;
                for (Destination d : List.of(Destination.ingest(), Destination.delivery(), Destination.ingestDlq(),
                        Destination.quarantine(), Destination.tenantDlq("a.b"), Destination.delay(Duration.ofSeconds(5)))) {
                    broker.publish(d, BrokerMessage.of("{}"));
                }
                consumers.pollIngest();
                verify(ingest).consume(any(), anyBoolean());
                NatsServer.await(() -> NatsTopology.call(() -> connector.connection().jetStreamManagement()
                        .getStreamInfo("labs64-audit-ingest").getStreamState().getMsgCount()) == 0); // the ack arrived
                assertThat(broker.scan(Destination.tenantDlq("a.b"), m -> MessageBroker.ScanAction.ACK_COUNTED)).isEqualTo(1);
            }
        }
    }

    @Test
    void nkeySeed() throws Exception {
        NKey known = NKey.createUser(null);
        NKey unknown = NKey.createUser(null);
        String config = "authorization { users = [ { nkey: " + new String(known.getPublicKey()) + " } ] }";
        try (NatsServer server = new NatsServer("--config", "/nats.conf")
                .withCopyToContainer(Transferable.of(config), "/nats.conf")) {
            server.start();
            assertConnects(server.url(), Map.of("auth.nkey-seed", new String(known.getSeed())));
            assertRefused(server.url(), Map.of("auth.nkey-seed", new String(unknown.getSeed())));
        }
    }

    /** Decentralized authentication (operator, account, user), as Synadia Cloud and most shared clusters use it. */
    @Test
    void credentialsAsContentAndAsFile(@TempDir Path dir) throws Exception {
        NKey operator = NKey.createOperator(null);
        NKey account = NKey.createAccount(null);
        NKey system = NKey.createAccount(null);
        NKey user = NKey.createUser(null);
        String limits = "\"subs\":-1,\"data\":-1,\"payload\":-1";
        String accountClaims = "{\"type\":\"account\",\"version\":2,\"limits\":{" + limits
                + ",\"imports\":-1,\"exports\":-1,\"wildcards\":true,\"conn\":-1,\"leaf\":-1}}";
        String config = "operator: " + jwt(operator, operator, "{\"type\":\"operator\",\"version\":2}")
                + "\nsystem_account: " + new String(system.getPublicKey()) + "\nresolver: MEMORY\nresolver_preload: {\n"
                + new String(account.getPublicKey()) + ": " + jwt(operator, account, accountClaims) + "\n"
                + new String(system.getPublicKey()) + ": " + jwt(operator, system, accountClaims) + "\n}\n";
        String userJwt = jwt(account, user, "{\"type\":\"user\",\"version\":2," + limits + "}");
        String credentials = credentials(userJwt, user);
        Path file = Files.writeString(dir.resolve("user.creds"), credentials);
        try (NatsServer server = new NatsServer("--config", "/nats.conf")
                .withCopyToContainer(Transferable.of(config), "/nats.conf")) {
            server.start();
            assertConnects(server.url(), Map.of("auth.credentials", credentials));
            assertConnects(server.url(), Map.of("auth.credentials-file", file.toString()));
            assertRefused(server.url(), Map.of("auth.credentials", credentials(userJwt, NKey.createUser(null))));
        }
    }

    private static String jwt(NKey issuer, NKey subject, String nats) throws Exception {
        Base64.Encoder base64 = Base64.getUrlEncoder().withoutPadding();
        String name = new String(subject.getPublicKey());
        String claims = "{\"jti\":\"" + name + "\",\"iat\":" + System.currentTimeMillis() / 1000 + ",\"iss\":\""
                + new String(issuer.getPublicKey()) + "\",\"name\":\"test\",\"sub\":\"" + name + "\",\"nats\":" + nats + "}";
        String signed = base64.encodeToString("{\"typ\":\"JWT\",\"alg\":\"ed25519-nkey\"}".getBytes()) + "."
                + base64.encodeToString(claims.getBytes());
        return signed + "." + base64.encodeToString(issuer.sign(signed.getBytes()));
    }

    private static String credentials(String jwt, NKey user) throws Exception {
        return "-----BEGIN NATS USER JWT-----\n" + jwt + "\n------END NATS USER JWT------\n\n"
                + "-----BEGIN USER NKEY SEED-----\n" + new String(user.getSeed()) + "\n------END USER NKEY SEED------\n";
    }

    @Test
    void mutualTlsWithAPrivateCa(@TempDir Path dir) throws Exception {
        KeyStore server = selfSigned(dir.resolve("server.p12"), "SAN=dns:nats.test");
        KeyStore client = selfSigned(dir.resolve("client.p12"), "SAN=dns:client.test");
        String config = """
                tls {
                  cert_file: "/server.crt"
                  key_file: "/server.key"
                  ca_file: "/client.crt"
                  verify: true
                }
                """;
        try (NatsServer nats = new NatsServer("--config", "/nats.conf")
                .withCopyToContainer(Transferable.of(config), "/nats.conf")
                .withCopyToContainer(Transferable.of(certificate(server)), "/server.crt")
                .withCopyToContainer(Transferable.of(key(server)), "/server.key")
                .withCopyToContainer(Transferable.of(certificate(client)), "/client.crt")) {
            nats.start();
            DefaultSslBundleRegistry bundles = new DefaultSslBundleRegistry();
            bundles.registerBundle("good", SslBundle.of(SslStoreBundle.of(client, new String(STORE_PASSWORD), trusting(server))));
            bundles.registerBundle("no-client-certificate", SslBundle.of(SslStoreBundle.of(null, null, trusting(server))));
            bundles.registerBundle("untrusted-server", SslBundle.of(SslStoreBundle.of(client, new String(STORE_PASSWORD), trusting(client))));

            // The client certificate is authentication enough: anonymous access is not allowed here.
            try (Connection c = Nats.connect(NatsBrokerConfiguration.options(
                    NatsServer.properties(nats.url(), Map.of("tls.bundle", "good")), bundles, false)
                    .tlsServerName("nats.test").build())) {
                assertThat(c.getStatus()).isEqualTo(Connection.Status.CONNECTED);
            }
            for (String bad : List.of("no-client-certificate", "untrusted-server")) {
                assertThatThrownBy(() -> Nats.connect(NatsBrokerConfiguration.options(
                        NatsServer.properties(nats.url(), Map.of("tls.bundle", bad)), bundles, true)
                        .tlsServerName("nats.test").build())).as(bad).isInstanceOf(java.io.IOException.class);
            }
            // The certificate is for nats.test, not for the host of the URL.
            assertThatThrownBy(() -> Nats.connect(NatsBrokerConfiguration.options(
                    NatsServer.properties(nats.url(), Map.of("tls.bundle", "good")), bundles, false).build()))
                    .as("another host name").isInstanceOf(java.io.IOException.class);
            // A truststore alone authenticates nobody.
            assertThatThrownBy(() -> NatsBrokerConfiguration.options(NatsServer.properties(nats.url(),
                    Map.of("tls.bundle", "no-client-certificate")), bundles, false)).hasMessageContaining("no authentication");
        }
    }

    @Test
    void requiredTlsNeverFallsBackToPlainText() throws Exception {
        try (NatsServer server = new NatsServer()) {
            server.start();
            assertThatThrownBy(() -> connect(server.url(), Map.of("tls.enabled", "true"))).isInstanceOf(java.io.IOException.class);
        }
    }

    private static Connection connect(String url, Map<String, String> settings) throws Exception {
        return Nats.connect(NatsBrokerConfiguration.options(NatsServer.properties(url, settings),
                new DefaultSslBundleRegistry(), !settings.keySet().stream().anyMatch(k -> k.startsWith("auth."))).build());
    }

    private static void assertConnects(String url, Map<String, String> settings) throws Exception {
        try (Connection c = connect(url, settings)) {
            assertThat(c.getStatus()).isEqualTo(Connection.Status.CONNECTED);
        }
    }

    private static void assertRefused(String url, Map<String, String> settings) {
        assertThatThrownBy(() -> connect(url, settings)).hasMessageContaining("uthenti")
                .hasMessageNotContaining("wrong");
    }

    private static KeyStore selfSigned(Path file, String extension) throws Exception {
        Process p = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "keytool").toString(), "-genkeypair",
                "-alias", "k", "-keyalg", "EC", "-groupname", "secp256r1", "-dname", "CN=test", "-validity", "2",
                "-ext", extension, "-storetype", "PKCS12", "-keystore", file.toString(),
                "-storepass", new String(STORE_PASSWORD)).redirectErrorStream(true).start();
        assertThat(p.waitFor(30, TimeUnit.SECONDS)).isTrue();
        assertThat(p.exitValue()).as(new String(p.getInputStream().readAllBytes())).isZero();
        KeyStore store = KeyStore.getInstance("PKCS12");
        try (var in = Files.newInputStream(file)) {
            store.load(in, STORE_PASSWORD);
        }
        return store;
    }

    private static KeyStore trusting(KeyStore other) throws Exception {
        KeyStore store = KeyStore.getInstance("PKCS12");
        store.load(null, null);
        store.setCertificateEntry("ca", other.getCertificate("k"));
        return store;
    }

    private static String certificate(KeyStore store) throws Exception {
        return pem("CERTIFICATE", store.getCertificate("k").getEncoded());
    }

    private static String key(KeyStore store) throws Exception {
        return pem("PRIVATE KEY", store.getKey("k", STORE_PASSWORD).getEncoded());
    }

    private static String pem(String type, byte[] der) {
        return "-----BEGIN " + type + "-----\n" + Base64.getMimeEncoder(64, "\n".getBytes()).encodeToString(der)
                + "\n-----END " + type + "-----\n";
    }
}
