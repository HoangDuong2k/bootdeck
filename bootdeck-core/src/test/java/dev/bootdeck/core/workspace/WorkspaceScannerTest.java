package dev.bootdeck.core.workspace;

import dev.bootdeck.core.TestWorkspace;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WorkspaceScannerTest {

    static final String COMPOSE = """
            name: shop
            x-app: &app
              profiles: [apps]
            services:
              postgres:
                image: postgres:17
                ports: ["5432:5432"]
              core-service: &core
                <<: *app
                image: ${REGISTRY_NOT_SET:-ghcr.io/shop}/core-service:latest
                ports: ["8080:8080"]
                networks:
                  default:
                    aliases: [core]
                environment: &core-env
                  DB_URL: jdbc:postgresql://postgres:5432/core
                  IDENTITY_URL: http://identity-service:8082
                depends_on:
                  postgres: { condition: service_healthy }
              core-service-2:
                <<: *core
                profiles: [scale]
                ports: ["8083:8080"]
                environment:
                  <<: *core-env
                  EXTRA: "1"
              notifier:
                image: n
                ports:
                  - "127.0.0.1:1025:1025"
                  - target: 8025
                    published: 8025
                  - "9000"
                environment:
                  - CORE_URL=http://core:8080
            """;

    @Test
    void readsProjectsComposeAndEnv(@TempDir Path dir) throws Exception {
        new TestWorkspace(dir)
                .mavenService("core-service", 25, 8080)
                .file("infra/docker-compose.yml", COMPOSE)
                .file("infra/.env.example", "A=\nB=\n")
                .file("infra/.env", "A=1\nB=2\n")
                .file("core-service/target/pom.xml", "<project/>")
                .file("web/node_modules/x/pom.xml", "<project/>");

        Workspace ws = new WorkspaceScanner().scan(dir);

        assertEquals(List.of("core-service"), ws.projects().stream().map(JavaProject::name).toList());
        JavaProject core = ws.projects().getFirst();
        assertEquals(25, core.javaRelease());
        assertEquals("4.1.1", core.springBootVersion());
        assertEquals(8080, core.serverPort());
        assertTrue(core.testcontainers());
        assertTrue(core.actuator());
        assertTrue(core.hasWrapper());

        ComposeFile cf = ws.composeFiles().getFirst();
        assertEquals("shop", cf.projectName());
        ComposeService coreSvc = cf.service("core-service").orElseThrow();
        assertEquals(List.of("apps"), coreSvc.profiles());
        assertEquals("ghcr.io/shop/core-service:latest", coreSvc.image());
        assertEquals(List.of("core"), coreSvc.aliases());
        assertEquals(List.of("postgres"), coreSvc.dependsOn());

        ComposeService second = cf.service("core-service-2").orElseThrow();
        assertEquals(List.of("scale"), second.profiles());
        assertEquals(8083, second.ports().getFirst().host());
        assertEquals("ghcr.io/shop/core-service:latest", second.image());
        assertEquals("http://identity-service:8082", second.environment().get("IDENTITY_URL"));
        assertEquals("1", second.environment().get("EXTRA"));

        ComposeService notifier = cf.service("notifier").orElseThrow();
        assertEquals(List.of(1025, 8025), notifier.ports().stream().map(ComposeService.PortMapping::host).toList());
        assertEquals("http://core:8080", notifier.environment().get("CORE_URL"));

        assertEquals(1, ws.envTemplates().size());
        assertTrue(ws.envTemplates().getFirst().envExists());
        assertTrue(ws.problems().isEmpty());
    }

    @Test
    void reportsBrokenFilesWithoutFailing(@TempDir Path dir) throws Exception {
        new TestWorkspace(dir).file("a/pom.xml", "<project><broken").file("docker-compose.yml", "services: [");
        Workspace ws = new WorkspaceScanner().scan(dir);
        assertTrue(ws.projects().isEmpty());
        assertEquals(2, ws.problems().size());
    }

    @Test
    void moduleOfMultiModuleProjectIsNotSeparateProject(@TempDir Path dir) throws Exception {
        new TestWorkspace(dir)
                .file("pom.xml", "<project><properties><maven.compiler.release>21</maven.compiler.release></properties></project>")
                .file("app/pom.xml", "<project/>");
        Workspace ws = new WorkspaceScanner().scan(dir);
        assertEquals(1, ws.projects().size());
        assertEquals(21, ws.projects().getFirst().javaRelease());
    }

    @Test
    void envFileKeysNeverExposeValues() {
        Map<String, Boolean> keys = EnvFile.parse(List.of(
                "# comment", "A=1", "export B=", "C=\"line1", "line2\"", "D='x' # note", "E=  # empty", "broken"));
        assertEquals(Map.of("A", true, "B", false, "C", true, "D", true, "E", false), keys);
    }

    @Test
    void portSpecs() {
        assertEquals(List.of(new ComposeService.PortMapping(5432, 5432)), ComposeReader.parsePort("5432:5432"));
        assertEquals(List.of(new ComposeService.PortMapping(5433, 5432)), ComposeReader.parsePort("127.0.0.1:5433:5432"));
        assertEquals(3, ComposeReader.parsePort("8000-8002:8000-8002").size());
        assertTrue(ComposeReader.parsePort("53:53/udp").isEmpty());
        assertTrue(ComposeReader.parsePort("9000").isEmpty());
        assertEquals(List.of(new ComposeService.PortMapping(7000, 80)), ComposeReader.parsePort("${NOPE_NOT_SET:-7000}:80"));
    }

    @Test
    void springPortPlaceholder() {
        assertEquals(8082, SpringConfigReader.parsePort("${SERVER_PORT:8082}"));
        assertEquals(9000, SpringConfigReader.parsePort("9000"));
        assertNull(SpringConfigReader.parsePort("${SERVER_PORT}"));
        assertFalse(SpringConfigReader.parsePort("80") == null);
    }

    @Test
    void gradleWrapperVersion() {
        assertEquals("8.11.1", GradleReader.wrapperVersion("distributionUrl=https\\://services.gradle.org/distributions/gradle-8.11.1-bin.zip"));
        assertEquals("9.1.0-rc-1", GradleReader.wrapperVersion("distributionUrl=gradle-9.1.0-rc-1-all.zip"));
    }
}
