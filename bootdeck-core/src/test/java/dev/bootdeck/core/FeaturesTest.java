package dev.bootdeck.core;

import dev.bootdeck.core.check.Doctor;
import dev.bootdeck.core.check.DoctorReport;
import dev.bootdeck.core.kafka.KafkaOutput;
import dev.bootdeck.core.logs.ErrorTracker;
import dev.bootdeck.core.logs.LogHub;
import dev.bootdeck.core.logs.LogLine;
import dev.bootdeck.core.logs.LogStore;
import dev.bootdeck.core.machine.Machine;
import dev.bootdeck.core.migrations.Migrations;
import dev.bootdeck.core.model.Severity;
import dev.bootdeck.core.services.ServiceCatalog;
import dev.bootdeck.core.services.ServiceLinks;
import dev.bootdeck.core.workspace.JavaProject;
import dev.bootdeck.core.workspace.Workspace;
import dev.bootdeck.core.workspace.WorkspaceScanner;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Các tính năng bổ sung: tracing, tài nguyên Docker, gom lỗi, lưu log, Kafka, migration, đường tắt. */
class FeaturesTest {

    @TempDir
    Path dir;

    private static final String COMPOSE = """
            name: shop
            services:
              postgres:
                image: postgres:17
                ports: ["5432:5432"]
              kafka:
                image: apache/kafka:4.3.1
                ports: ["9092:9092"]
                environment:
                  KAFKA_ADVERTISED_LISTENERS: HOST://localhost:9092,DOCKER://kafka:19092
              mailpit:
                image: axllent/mailpit:v1.31
                ports: ["1025:1025", "8025:8025"]
              order-service:
                profiles: [apps]
                image: ghcr.io/x/order-service:latest
                ports: ["8080:8080"]
              web-app:
                profiles: [apps]
                image: ghcr.io/x/web-app:latest
                ports: ["3000:80"]
            """;

    private Workspace workspace(String extraDeps, String yml) throws Exception {
        TestWorkspace w = new TestWorkspace(dir).mavenService("order-service", 25, 8080).file("infra/docker-compose.yml", COMPOSE);
        String pom = Files.readString(dir.resolve("order-service/pom.xml"))
                .replace("</dependencies>", extraDeps + "</dependencies>");
        w.file("order-service/pom.xml", pom);
        if (yml != null) {
            w.file("order-service/src/main/resources/application.yml", yml);
        }
        return new WorkspaceScanner().scan(dir);
    }

    private static String dep(String artifact) {
        return "<dependency><groupId>x</groupId><artifactId>" + artifact + "</artifactId></dependency>";
    }

    @Test
    void featuresAndConfigAreReadWithoutSecrets() throws Exception {
        Workspace ws = workspace(dep("spring-boot-starter-flyway") + dep("springdoc-openapi-starter-webmvc-ui")
                + dep("spring-boot-starter-kafka") + dep("spring-boot-starter-kafka-test"), """
                server:
                  port: 8080
                spring:
                  datasource:
                    url: jdbc:postgresql://localhost:5432/orders?currentSchema=app&password=secret
                    password: secret
                springdoc:
                  swagger-ui:
                    path: /docs
                """);
        JavaProject p = ws.project("order-service").orElseThrow();
        assertEquals(Set.of(JavaProject.FLYWAY, JavaProject.SPRINGDOC, JavaProject.KAFKA), p.features());
        assertEquals("jdbc:postgresql://localhost:5432/orders?currentSchema=app", p.config("spring.datasource.url"));
        assertFalse(p.config().containsKey("spring.datasource.password"));
        assertFalse(p.config().toString().contains("secret"));

        ServiceCatalog c = ServiceCatalog.of(ws);
        assertEquals(List.of("Swagger", "Health"), ServiceLinks.of(c.get("order-service").orElseThrow()).stream().map(ServiceLinks.Link::label).toList());
        assertEquals("http://localhost:8080/docs", ServiceLinks.of(c.get("order-service").orElseThrow()).getFirst().url());
        assertEquals("http://localhost:8025/", ServiceLinks.of(c.get("mailpit").orElseThrow()).getFirst().url());
        assertEquals("http://localhost:3000/", ServiceLinks.of(c.get("web-app").orElseThrow()).getFirst().url());
        assertTrue(ServiceLinks.of(c.get("postgres").orElseThrow()).isEmpty());
    }

    @Test
    void traceCheckSuggestsStarterForBoot4AndKafkaObservation() throws Exception {
        Workspace without = workspace(dep("spring-boot-starter-kafka"), null);
        DoctorReport r = Doctor.standard().run(without, new FakeMachine());
        var f = r.find("TRACE-001:order-service").orElseThrow();
        assertEquals(Severity.INFO, f.severity());
        assertTrue(f.fix().hint().contains("spring-boot-starter-opentelemetry"));
        assertTrue(String.join(" ", f.details()).contains("observation-enabled"));

        Workspace with = workspace(dep("spring-boot-starter-kafka") + dep("spring-boot-starter-opentelemetry"), null);
        r = Doctor.standard().run(with, new FakeMachine());
        assertEquals(Severity.INFO, r.find("TRACE-002:order-service").orElseThrow().severity());
    }

    @Test
    void resourceCheckWarnsOnLowDiskAndMemory() throws Exception {
        Workspace ws = workspace("", null);
        FakeMachine m = new FakeMachine().dockerRunning();
        m.resources = Optional.of(new Machine.DockerResources(2_000_000_000L, 4, 30_000_000_000L, 12_000_000_000L));
        m.disk = Optional.of(new Machine.Disk(Path.of("C:/docker.vhdx"), 5_000_000_000L, 500_000_000_000L));
        m.hostMemory = 16_000_000_000L;
        DoctorReport r = Doctor.standard().run(ws, m);
        assertEquals(Severity.WARN, r.find("RES-001").orElseThrow().severity());
        assertEquals(Severity.INFO, r.find("RES-002").orElseThrow().severity());
        var mem = r.find("RES-003").orElseThrow();
        assertEquals(Severity.WARN, mem.severity());
        assertTrue(mem.details().getFirst().contains("kafka ~1024 MB"));

        m.resources = Optional.of(new Machine.DockerResources(16_000_000_000L, 8, 1_000_000_000L, 0));
        m.disk = Optional.of(new Machine.Disk(Path.of("C:/docker.vhdx"), 200_000_000_000L, 500_000_000_000L));
        r = Doctor.standard().run(ws, m);
        assertEquals(Severity.OK, r.find("RES-001").orElseThrow().severity());
        assertEquals(Severity.OK, r.find("RES-003").orElseThrow().severity());
        assertTrue(r.find("RES-002").isEmpty());
    }

    @Test
    void errorTrackerGroupsExceptionsWithRootCause() {
        LogHub hub = new LogHub(100);
        ErrorTracker t = new ErrorTracker();
        hub.addListener(t);
        for (int i = 0; i < 2; i++) {
            hub.append("core", "code", "2026-12-19T01:00:00 ERROR 1 --- [core] [nio-1] o.a.c.c.C.[dispatcherServlet] : Servlet.service() threw exception");
            hub.append("core", "code", "org.springframework.dao.DataIntegrityViolationException: could not execute statement");
            hub.append("core", "code", "\tat org.hibernate.Foo.bar(Foo.java:1)");
            hub.append("core", "code", "Caused by: org.postgresql.util.PSQLException: ERROR: duplicate key value");
            hub.append("core", "code", "\t... 12 more");
        }
        hub.append("core", "code", "2026-12-19T01:00:01 ERROR 1 --- [core] [main] c.x.OutboxRelay : Kafka unavailable");
        List<Map<String, Object>> groups = t.snapshot();
        assertEquals(2, groups.size());
        Map<String, Object> ex = groups.stream().filter(g -> g.get("kind").equals("exception")).findFirst().orElseThrow();
        assertEquals("org.springframework.dao.DataIntegrityViolationException", ex.get("name"));
        assertEquals(2L, ex.get("count"));
        assertTrue(((String) ex.get("rootCause")).startsWith("org.postgresql.util.PSQLException"));
        Map<String, Object> log = groups.stream().filter(g -> g.get("kind").equals("log")).findFirst().orElseThrow();
        assertEquals("c.x.OutboxRelay", log.get("name"));
        assertEquals(1L, log.get("count"), "dòng ERROR ngay trước stack trace không bị đếm thành nhóm riêng");
    }

    @Test
    void logStoreKeepsLinesAcrossRestartsAndExports() throws Exception {
        Path logs = dir.resolve("logs");
        LogHub hub = new LogHub(100);
        try (LogStore store = new LogStore(logs)) {
            hub.addListener(store);
            for (int i = 0; i < 50; i++) {
                hub.append(i % 2 == 0 ? "core" : "identity", "code", (i == 7 ? "ERROR " : "INFO ") + "dòng " + i + " [" + "a".repeat(32) + "-" + "b".repeat(16) + "]");
            }
        }
        try (LogStore store = new LogStore(logs)) {
            List<LogLine> recent = store.recent(10);
            assertEquals(10, recent.size());
            assertTrue(recent.getLast().text().contains("dòng 49"));
            assertEquals("a".repeat(32), recent.getLast().traceId());

            StringWriter out = new StringWriter();
            long n = store.export(new LogStore.Filter(Set.of("identity"), "ERROR", "", "", 0, 0), out);
            assertEquals(1, n);
            assertTrue(out.toString().contains("identity  ERROR  ERROR dòng 7"));
        }
    }

    @Test
    void kafkaToolOutputIsParsed() {
        var offsets = KafkaOutput.offsets("orders:0:15\norders:1:7\n__consumer_offsets:0:3\nWARN something\n");
        assertEquals(15L, offsets.get(new KafkaOutput.TopicPartition("orders", 0)));
        assertEquals(3, offsets.size());

        var groups = KafkaOutput.groups("""

                Consumer group 'idle' has no active members.

                GROUP           TOPIC           PARTITION  CURRENT-OFFSET  LOG-END-OFFSET  LAG             CONSUMER-ID                                   HOST            CLIENT-ID
                notification    orders          0          10              15              5               consumer-1-abc                                /172.18.0.5     consumer-1
                notification    orders          1          -               7               -               -                                             -               -
                """);
        assertEquals(2, groups.size());
        assertEquals(5, groups.get(0).lag());
        assertEquals("consumer-1-abc", groups.get(0).consumer());
        assertEquals(7, groups.get(1).lag());

        String sep = KafkaOutput.FIELD_SEP;
        String rec = KafkaOutput.RECORD_SEP;
        var msgs = KafkaOutput.messages("CreateTime:1700000000000" + sep + "Partition:1" + sep + "Offset:6" + sep + "k1" + sep
                + "{\"a\":1,\n\"b\":\"x\ty\"}" + rec + "CreateTime:1700000000001" + sep + "Partition:1" + sep + "Offset:7" + sep
                + "null" + sep + "plain" + rec + "Processed a total of 2 messages\n", 100);
        assertEquals(2, msgs.size());
        assertEquals("{\"a\":1,\n\"b\":\"x\ty\"}", msgs.get(0).value());
        assertNull(msgs.get(1).key());

        assertEquals("localhost:9092", KafkaOutput.bootstrapInside("HOST://localhost:9092,DOCKER://kafka:19092", List.of("kafka")));
        assertEquals("localhost:19092", KafkaOutput.bootstrapInside("PLAINTEXT://kafka:19092", List.of("kafka")));
    }

    @Test
    void flywayComparisonFindsPendingModifiedAndMissing() throws Exception {
        Workspace ws = workspace(dep("spring-boot-starter-flyway"), null);
        JavaProject p = ws.project("order-service").orElseThrow();
        Path mig = p.dir().resolve("src/main/resources/db/migration");
        Files.createDirectories(mig);
        Files.writeString(mig.resolve("V1__init.sql"), "\uFEFFcreate table a(id int);\r\n");
        Files.writeString(mig.resolve("V2__add_b.sql"), "create table b(id int);\n");
        Files.writeString(mig.resolve("V10__add_c.sql"), "create table c(id int);\n");
        Files.writeString(mig.resolve("R__view.sql"), "create view v as select 1;\n");
        List<Migrations.LocalMigration> local = Migrations.flywayLocal(p);
        assertEquals(List.of("1", "2", "10", ""), local.stream().map(Migrations.LocalMigration::version).toList());
        int v1 = local.getFirst().checksum();
        // Cùng nội dung, khác BOM và kiểu xuống dòng: checksum của Flyway bằng nhau
        Files.writeString(mig.resolve("V1__init.sql"), "create table a(id int);\n");
        assertEquals(v1, Migrations.flywayLocal(p).getFirst().checksum());

        String out = String.join("\n",
                "1|1|init|SQL|V1__init.sql|" + v1 + "|t|2026-12-01 10:00:00",
                "2|2|add b|SQL|V2__add_b.sql|12345|t|2026-12-01 10:00:01",
                "3|3|from other branch|SQL|V3__x.sql|1|t|2026-12-01 10:00:02");
        var applied = Migrations.parseFlywayHistory(out, "|");
        var g = Migrations.compareFlyway(local, applied);
        assertEquals(List.of("10"), g.get("pending").stream().map(m -> m.get("version")).toList());
        assertEquals(List.of("2"), g.get("modified").stream().map(m -> m.get("version")).toList());
        assertEquals(List.of("3"), g.get("missing").stream().map(m -> m.get("version")).toList());
        assertEquals(1, g.get("repeatablePending").size());

        var ds = Migrations.parseUrl("jdbc:postgresql://localhost:5432/orders?currentSchema=app").orElseThrow();
        assertEquals("orders", ds.database());
        assertEquals("app", ds.schema());
        assertTrue(Migrations.parseUrl("jdbc:postgresql://localhost/a;drop").isEmpty());
        assertTrue(Migrations.compareVersions("1.10", "1.9") > 0);
    }
}
