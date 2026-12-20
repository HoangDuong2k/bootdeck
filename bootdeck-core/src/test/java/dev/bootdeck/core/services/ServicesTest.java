package dev.bootdeck.core.services;

import dev.bootdeck.core.TestWorkspace;
import dev.bootdeck.core.logs.LogHub;
import dev.bootdeck.core.logs.LogLine;
import dev.bootdeck.core.logs.LogParser;
import dev.bootdeck.core.workspace.WorkspaceScanner;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ServicesTest {

    static final String COMPOSE = """
            name: shop
            x-app: &app
              profiles: [apps]
            services:
              postgres: { image: p, ports: ["5432:5432"] }
              core-service:
                <<: *app
                image: core
                ports: ["8080:8080"]
                networks: { default: { aliases: [core] } }
                environment:
                  SPRING_PROFILES_ACTIVE: dev
                  DB: jdbc:postgresql://postgres:5432/core
                  ID: http://identity-service:8082
              core-service-2:
                image: core
                profiles: [scale]
                ports: ["8083:8080"]
              identity-service:
                <<: *app
                image: id
                ports: ["8082:8082"]
                depends_on: [postgres]
              notifier:
                <<: *app
                image: n
                environment:
                  CORE: http://core:8080
                  PROFILE: dev
            """;

    private ServiceCatalog catalog(Path dir) throws Exception {
        new TestWorkspace(dir).mavenService("core-service", 25, 8080).file("infra/docker-compose.yml", COMPOSE);
        return ServiceCatalog.of(new WorkspaceScanner().scan(dir));
    }

    @Test
    void catalogSplitsInfraAndAppsAndBuildsPresets(@TempDir Path dir) throws Exception {
        ServiceCatalog c = catalog(dir);
        assertEquals(List.of("postgres"), c.infra().stream().map(ServiceDef::name).toList());
        assertEquals(List.of("core-service", "identity-service", "notifier"), c.apps().stream().map(ServiceDef::name).toList());
        ServiceDef core = c.get("core-service").orElseThrow();
        assertTrue(core.canCode() && core.canImage());
        assertEquals("dev", core.springProfile().orElseThrow());
        assertFalse(c.get("notifier").orElseThrow().canCode());

        List<String> presets = c.presets().stream().map(ServiceCatalog.Preset::id).toList();
        assertEquals(List.of("infra", "images", "code:core-service", "off"), presets);
        ServiceCatalog.Preset dev = c.presets().get(2);
        assertEquals(RunMode.CODE, dev.modes().get("core-service"));
        assertEquals(RunMode.IMAGE, dev.modes().get("notifier"));
        assertFalse(dev.modes().containsKey("core-service-2"));
    }

    @Test
    void warnsWhenImageCallsServiceRunningOutsideDocker(@TempDir Path dir) throws Exception {
        ServiceCatalog c = catalog(dir);
        Map<String, RunMode> modes = new HashMap<>();
        modes.put("postgres", RunMode.IMAGE);
        modes.put("core-service", RunMode.CODE);
        modes.put("identity-service", RunMode.IMAGE);
        modes.put("notifier", RunMode.IMAGE);

        List<DependencyAnalyzer.Warning> w = DependencyAnalyzer.analyze(c, modes);

        assertEquals(1, w.size(), w.toString());
        assertEquals("notifier", w.getFirst().from());
        assertEquals("core-service", w.getFirst().to());
        assertTrue(w.getFirst().via().contains("http://core:8080"));
    }

    @Test
    void warnsWhenDependencyIsOff(@TempDir Path dir) throws Exception {
        ServiceCatalog c = catalog(dir);
        Map<String, RunMode> modes = Map.of("identity-service", RunMode.IMAGE);
        List<DependencyAnalyzer.Warning> w = DependencyAnalyzer.analyze(c, modes);
        assertEquals(List.of("postgres"), w.stream().map(DependencyAnalyzer.Warning::to).toList());
        assertEquals("off", w.getFirst().problem());
    }

    @Test
    void allImagesHasNoWarnings(@TempDir Path dir) throws Exception {
        ServiceCatalog c = catalog(dir);
        ServiceCatalog.Preset images = c.presets().get(1);
        assertTrue(DependencyAnalyzer.analyze(c, images.modes()).isEmpty());
    }

    @Test
    void logParsing() {
        String spring = "2026-12-19T10:00:00.123+07:00  WARN 1234 --- [core-service] [nio-8080-exec-1] "
                + "[core-service,4bf92f3577b34da6a3ce929d0e0e4736,00f067aa0ba902b7] c.t.OrderService : slow";
        assertEquals("WARN", LogParser.level(spring));
        assertEquals("4bf92f3577b34da6a3ce929d0e0e4736", LogParser.traceId(spring));
        assertEquals("ERROR", LogParser.level("{\"@timestamp\":\"x\",\"level\":\"error\",\"traceId\":\"abcdefabcdefabcd\"}"));
        assertEquals("abcdefabcdefabcd", LogParser.traceId("{\"traceId\":\"abcdefabcdefabcd\"}"));
        assertEquals("", LogParser.traceId("no trace here"));
        assertEquals("hello", LogParser.stripAnsi("\u001b[32mhello\u001b[0m"));
    }

    @Test
    void logHubKeepsOnlyCapacityAndServesSince() {
        LogHub hub = new LogHub(3);
        for (int i = 1; i <= 5; i++) {
            hub.append("s", "code", "line " + i);
        }
        List<LogLine> all = hub.since(0, 100);
        assertEquals(List.of("line 3", "line 4", "line 5"), all.stream().map(LogLine::text).toList());
        assertEquals(List.of("line 5"), hub.since(4, 100).stream().map(LogLine::text).toList());
        assertEquals(List.of("line 4", "line 5"), hub.since(0, 2).stream().map(LogLine::text).toList());
        assertEquals(5, hub.lastSeq());
    }
}
