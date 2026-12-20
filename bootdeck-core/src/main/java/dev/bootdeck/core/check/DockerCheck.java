package dev.bootdeck.core.check;

import dev.bootdeck.core.machine.Machine;
import dev.bootdeck.core.model.Finding;
import dev.bootdeck.core.model.Fix;
import dev.bootdeck.core.model.Severity;
import dev.bootdeck.core.workspace.JavaProject;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** DOCKER-001 chưa cài Docker · DOCKER-002 Docker Engine không chạy. Chỉ kiểm tra khi workspace cần Docker. */
public final class DockerCheck implements Check {

    @Override
    public String name() {
        return "Docker";
    }

    @Override
    public List<Finding> run(CheckContext ctx) {
        List<String> reasons = new ArrayList<>();
        ctx.workspace().composeFiles().forEach(c -> reasons.add(ctx.workspace().rel(c.file()) + ": chạy hạ tầng bằng docker compose"));
        List<String> tc = ctx.workspace().projects().stream().filter(JavaProject::testcontainers)
                .map(p -> ctx.workspace().rel(p.dir())).toList();
        if (!tc.isEmpty()) {
            reasons.add(String.join(", ", tc) + ": test dùng Testcontainers");
        }
        if (reasons.isEmpty()) {
            return List.of();
        }
        Machine.DockerState d = ctx.machine().docker();
        if (!d.installed()) {
            return List.of(new Finding("DOCKER-001", Severity.ERROR, "", "Chưa cài Docker, nhưng workspace cần", reasons,
                    Fix.manual("Cài Docker Desktop", "https://docs.docker.com/desktop/")));
        }
        if (!d.running()) {
            List<String> details = new ArrayList<>(reasons);
            if (d.error() != null && !d.error().isBlank()) {
                details.add("docker: " + d.error());
            }
            Fix fix = ctx.machine().dockerDesktopApp().isPresent()
                    ? new Fix("Mở Docker Desktop", "Mở Docker Desktop và đợi biểu tượng chuyển sang \"running\"",
                    new Fix.Action(Fix.Type.START_DOCKER_DESKTOP, Map.of()))
                    : Fix.manual("Bật Docker Engine", "sudo systemctl start docker");
            return List.of(new Finding("DOCKER-002", Severity.ERROR, "", "Docker Engine chưa chạy", details, fix));
        }
        return List.of(Finding.of("DOCKER-002", Severity.OK, "", "Docker Engine " + d.serverVersion() + " đang chạy", reasons));
    }
}
