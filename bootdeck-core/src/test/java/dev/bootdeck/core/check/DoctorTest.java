package dev.bootdeck.core.check;

import dev.bootdeck.core.FakeMachine;
import dev.bootdeck.core.TestWorkspace;
import dev.bootdeck.core.machine.Machine;
import dev.bootdeck.core.model.Finding;
import dev.bootdeck.core.model.Fix;
import dev.bootdeck.core.model.Severity;
import dev.bootdeck.core.workspace.WorkspaceScanner;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DoctorTest {

    @TempDir
    Path dir;

    private DoctorReport run(FakeMachine m) throws Exception {
        return Doctor.standard().run(new WorkspaceScanner().scan(dir), m);
    }

    private static Optional<Finding> find(DoctorReport r, String code, Severity s) {
        return r.findings().stream().filter(f -> f.code().equals(code) && f.severity() == s).findFirst();
    }

    @Test
    void javaHomeTooOldIsErrorWithFixToInstalledJdk() throws Exception {
        new TestWorkspace(dir).mavenService("core-service", 25, 8080);
        FakeMachine m = new FakeMachine().javaHome(FakeMachine.jdk(21)).dockerRunning();
        m.installed.addAll(List.of(FakeMachine.jdk(25), FakeMachine.jdk(21)));

        DoctorReport r = run(m);

        Finding f = find(r, "JDK-003", Severity.ERROR).orElseThrow();
        assertTrue(f.title().contains("JDK 21") && f.title().contains("JDK 25"), f.title());
        assertEquals(Fix.Type.SET_JAVA_HOME, f.fix().action().type());
        assertEquals(FakeMachine.jdk(25).home().toString(), f.fix().action().params().get("path"));
        assertTrue(r.hasAtLeast(Severity.ERROR));
    }

    @Test
    void javaHomeUnsetFallsBackToPathJava() throws Exception {
        new TestWorkspace(dir).mavenService("core-service", 21, 8080);
        FakeMachine m = new FakeMachine().dockerRunning();
        m.pathJava = Optional.of(FakeMachine.jdk(25));

        DoctorReport r = run(m);

        assertTrue(find(r, "JDK-001", Severity.INFO).isPresent());
        assertTrue(find(r, "JDK-003", Severity.OK).isPresent());
        assertFalse(r.hasAtLeast(Severity.WARN));
    }

    @Test
    void gradleTooOldForJdk() throws Exception {
        new TestWorkspace(dir)
                .file("app/build.gradle", "java { toolchain { languageVersion = JavaLanguageVersion.of(25) } }")
                .file("app/gradlew", "#!/bin/sh\n")
                .file("app/gradle/wrapper/gradle-wrapper.properties", "distributionUrl=gradle-8.11.1-bin.zip");
        FakeMachine m = new FakeMachine().javaHome(FakeMachine.jdk(25));

        Finding f = find(run(m), "BUILD-004", Severity.ERROR).orElseThrow();
        assertTrue(f.title().contains("8.11.1"), f.title());
        assertTrue(f.details().getFirst().contains("9.1.0"), f.details().toString());
    }

    @Test
    void dockerNeededButNotRunning() throws Exception {
        new TestWorkspace(dir).mavenService("core-service", 25, 8080);
        FakeMachine m = new FakeMachine().javaHome(FakeMachine.jdk(25));
        m.docker = new Machine.DockerState(Optional.of(Path.of("/bin/docker")), null, "cannot connect");

        Finding f = find(run(m), "DOCKER-002", Severity.ERROR).orElseThrow();
        assertTrue(f.details().stream().anyMatch(d -> d.contains("Testcontainers")));
    }

    @Test
    void portHeldByForeignContainerSuggestsStop() throws Exception {
        new TestWorkspace(dir).mavenService("core-service", 25, 8080)
                .file("infra/docker-compose.yml", "name: shop\nservices:\n  postgres:\n    image: p\n    ports: [\"5432:5432\"]\n");
        FakeMachine m = new FakeMachine().javaHome(FakeMachine.jdk(25)).dockerRunning();
        m.listening.put(5432, 100L);
        m.containers.add(new Machine.DockerContainer("oldshop-postgres-1", "oldshop", "postgres", "p", "running", "Up", List.of(5432)));

        Finding f = find(run(m), "PORT-002", Severity.WARN).orElseThrow();
        assertEquals("5432", f.subject());
        assertEquals(Fix.Type.DOCKER_STOP, f.fix().action().type());
    }

    @Test
    void portHeldByOwnComposeIsFine() throws Exception {
        new TestWorkspace(dir)
                .file("infra/docker-compose.yml", "name: shop\nservices:\n  postgres:\n    image: p\n    ports: [\"5432:5432\"]\n");
        FakeMachine m = new FakeMachine().dockerRunning();
        m.listening.put(5432, 100L);
        m.containers.add(new Machine.DockerContainer("shop-postgres-1", "shop", "postgres", "p", "running", "Up", List.of(5432)));

        DoctorReport r = run(m);
        assertFalse(r.hasAtLeast(Severity.WARN), r.findings().toString());
        assertTrue(r.findings().stream().anyMatch(f -> f.subject().equals("running")));
    }

    @Test
    void portHeldByJavaOfSameProjectIsInfoOnly() throws Exception {
        new TestWorkspace(dir).mavenService("core-service", 25, 8080);
        FakeMachine m = new FakeMachine().javaHome(FakeMachine.jdk(25)).dockerRunning();
        m.listening.put(8080, 42L);
        m.processes.put(42L, "java.exe");

        assertFalse(run(m).hasAtLeast(Severity.WARN));
    }

    @Test
    void duplicatePortBetweenDifferentServices() throws Exception {
        new TestWorkspace(dir).mavenService("a", 25, 8080).mavenService("b", 25, 8080);
        FakeMachine m = new FakeMachine().javaHome(FakeMachine.jdk(25)).dockerRunning();
        assertTrue(find(run(m), "PORT-001", Severity.WARN).isPresent());
    }

    @Test
    void envMissingKeysListedByNameOnly() throws Exception {
        new TestWorkspace(dir).file("infra/.env.example", "A=\nB=\nC=\n").file("infra/.env", "A=secret-value\nC=\n");
        DoctorReport r = run(new FakeMachine());

        Finding missing = find(r, "ENV-002", Severity.WARN).orElseThrow();
        assertEquals(List.of("B"), missing.details());
        Finding empty = find(r, "ENV-003", Severity.WARN).orElseThrow();
        assertEquals(List.of("C"), empty.details());
        assertFalse(r.toMap().toString().contains("secret-value"));
    }

    @Test
    void missingEnvWithoutSharedFileOffersCopy() throws Exception {
        new TestWorkspace(dir).file("svc/.env.example", "A=\n");
        Finding f = find(run(new FakeMachine()), "ENV-001", Severity.WARN).orElseThrow();
        assertEquals(Fix.Type.COPY_ENV_EXAMPLE, f.fix().action().type());
    }

    @Test
    void ideaSdkTooOld() throws Exception {
        new TestWorkspace(dir).mavenService("core-service", 25, 8080)
                .file(".idea/misc.xml", "<project><component name=\"ProjectRootManager\" version=\"2\" languageLevel=\"JDK_21\" project-jdk-name=\"21\" project-jdk-type=\"JavaSDK\" /></project>");
        FakeMachine m = new FakeMachine().javaHome(FakeMachine.jdk(25)).dockerRunning();
        assertTrue(find(run(m), "JDK-005", Severity.WARN).isPresent());
    }

    @Test
    void checkThatThrowsBecomesInfoFinding() throws Exception {
        Check broken = new Check() {
            public String name() {
                return "hỏng";
            }

            public List<Finding> run(CheckContext ctx) {
                throw new IllegalStateException("boom");
            }
        };
        DoctorReport r = new Doctor(List.of(broken)).run(new WorkspaceScanner().scan(dir), new FakeMachine());
        assertEquals("CHECK-ERR", r.findings().getFirst().code());
    }
}
