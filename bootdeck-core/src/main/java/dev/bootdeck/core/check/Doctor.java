package dev.bootdeck.core.check;

import dev.bootdeck.core.machine.Machine;
import dev.bootdeck.core.model.Finding;
import dev.bootdeck.core.model.Severity;
import dev.bootdeck.core.workspace.Workspace;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/** Chạy mọi nhóm luật song song và gom kết quả. */
public final class Doctor {

    private static final Duration CHECK_TIMEOUT = Duration.ofSeconds(30);

    private final List<Check> checks;

    public Doctor(List<Check> checks) {
        this.checks = List.copyOf(checks);
    }

    public static Doctor standard() {
        return new Doctor(List.of(new JdkCheck(), new IdeaSdkCheck(), new BuildToolCheck(), new DockerCheck(),
                new PortCheck(), new EnvCheck(), new TraceCheck(), new ResourceCheck()));
    }

    public DoctorReport run(Workspace workspace, Machine machine) {
        long start = System.nanoTime();
        CheckContext ctx = new CheckContext(workspace, machine);
        List<Finding> findings = new ArrayList<>();
        for (String problem : workspace.problems()) {
            findings.add(Finding.of("SCAN-001", Severity.WARN, problem, problem, List.of()));
        }
        try (ExecutorService ex = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<List<Finding>>> futures = checks.stream().map(c -> ex.submit(() -> c.run(ctx))).toList();
            for (int i = 0; i < futures.size(); i++) {
                Check check = checks.get(i);
                try {
                    findings.addAll(futures.get(i).get(CHECK_TIMEOUT.toSeconds(), TimeUnit.SECONDS));
                } catch (Exception e) {
                    Throwable cause = e.getCause() == null ? e : e.getCause();
                    findings.add(Finding.of("CHECK-ERR", Severity.INFO, check.name(),
                            "Không chạy được nhóm luật \"" + check.name() + "\"",
                            List.of(cause.getClass().getSimpleName() + ": " + cause.getMessage())));
                    futures.get(i).cancel(true);
                }
            }
        }
        findings.sort(Comparator.comparing(Finding::severity).thenComparing(Finding::code).thenComparing(Finding::subject));
        return new DoctorReport(workspace, List.copyOf(findings), Duration.ofNanos(System.nanoTime() - start));
    }
}
