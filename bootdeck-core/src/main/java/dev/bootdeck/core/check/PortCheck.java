package dev.bootdeck.core.check;

import dev.bootdeck.core.machine.Machine;
import dev.bootdeck.core.model.Finding;
import dev.bootdeck.core.model.Fix;
import dev.bootdeck.core.model.Severity;
import dev.bootdeck.core.workspace.ComposeFile;
import dev.bootdeck.core.workspace.ComposeService;
import dev.bootdeck.core.workspace.JavaProject;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;

/** PORT-001 hai service khác nhau khai báo cùng cổng · PORT-002 cổng cần dùng đang bị chương trình khác giữ. */
public final class PortCheck implements Check {

    /** Ai cần một cổng: tên logic (service compose và dự án cùng tên là một), nhãn hiển thị, project compose. */
    record Need(String logical, String label, String composeProject) {
    }

    @Override
    public String name() {
        return "Cổng";
    }

    @Override
    public List<Finding> run(CheckContext ctx) {
        Map<Integer, List<Need>> wanted = new TreeMap<>();
        for (ComposeFile cf : ctx.workspace().composeFiles()) {
            for (ComposeService s : cf.services()) {
                String label = s.name() + " (compose" + (s.profiles().isEmpty() ? "" : ", profile " + String.join("/", s.profiles())) + ")";
                for (ComposeService.PortMapping p : s.ports()) {
                    wanted.computeIfAbsent(p.host(), k -> new ArrayList<>()).add(new Need(s.name(), label, cf.projectName()));
                }
            }
        }
        for (JavaProject p : ctx.workspace().projects()) {
            if (p.serverPort() != null) {
                wanted.computeIfAbsent(p.serverPort(), k -> new ArrayList<>())
                        .add(new Need(p.name(), p.name() + " (server.port)", null));
            }
        }
        if (wanted.isEmpty()) {
            return List.of();
        }

        List<Finding> out = new ArrayList<>();
        wanted.forEach((port, needs) -> {
            Set<String> logical = new LinkedHashSet<>(needs.stream().map(Need::logical).toList());
            if (logical.size() > 1) {
                out.add(Finding.of("PORT-001", Severity.WARN, String.valueOf(port),
                        "Cổng " + port + " được khai báo cho nhiều service khác nhau",
                        needs.stream().map(Need::label).toList()));
            }
        });

        Set<String> ourProjects = new LinkedHashSet<>(ctx.workspace().composeFiles().stream().map(ComposeFile::projectName).toList());
        Map<Integer, Long> listening = ctx.machine().listeningPorts();
        List<String> ours = new ArrayList<>();
        int conflicts = 0;
        for (Map.Entry<Integer, List<Need>> e : wanted.entrySet()) {
            int port = e.getKey();
            if (!listening.containsKey(port)) {
                continue;
            }
            List<String> neededBy = e.getValue().stream().map(n -> "Cần cho: " + n.label()).toList();
            Optional<Machine.DockerContainer> container = ctx.machine().docker().running()
                    ? ctx.machine().containers().stream().filter(c -> c.running() && c.publishedPorts().contains(port)).findFirst()
                    : Optional.empty();
            if (container.isPresent()) {
                Machine.DockerContainer c = container.get();
                if (ourProjects.contains(c.composeProject())) {
                    ours.add(port + " → " + c.name());
                    continue;
                }
                conflicts++;
                List<String> details = new ArrayList<>(neededBy);
                if (!c.composeProject().isEmpty()) {
                    details.add("Container thuộc compose project \"" + c.composeProject() + "\"");
                }
                out.add(new Finding("PORT-002", Severity.WARN, String.valueOf(port),
                        "Cổng " + port + " đang bị container " + c.name() + " dùng", details,
                        new Fix("Dừng " + c.name(), "docker stop " + c.name(),
                                new Fix.Action(Fix.Type.DOCKER_STOP, Map.of("container", c.name())))));
                continue;
            }
            long pid = listening.get(port);
            String proc = ctx.machine().processName(pid).orElse("không rõ");
            String procLower = proc.toLowerCase(Locale.ROOT);
            boolean java = procLower.equals("java.exe") || procLower.equals("javaw.exe") || procLower.equals("java");
            Optional<String> project = e.getValue().stream().filter(n -> n.composeProject() == null).map(Need::logical).findFirst();
            if (java && project.isPresent()) {
                ours.add(port + " → " + project.get() + " (có thể đang chạy từ IDE/mvnw, PID " + pid + ")");
                continue;
            }
            conflicts++;
            String hint = ctx.machine().windows() ? "Stop-Process -Id " + pid : "kill " + pid;
            out.add(new Finding("PORT-002", Severity.WARN, String.valueOf(port),
                    "Cổng " + port + " đang bị " + proc + " (PID " + pid + ") dùng", neededBy,
                    Fix.manual("Tắt chương trình đang giữ cổng", hint + "   (hoặc đổi cổng trong cấu hình)")));
        }
        if (!ours.isEmpty()) {
            out.add(Finding.of("PORT-002", Severity.OK, "running", "Các service của workspace đang chạy trên " + ours.size() + " cổng", ours));
        }
        if (conflicts == 0) {
            out.add(Finding.of("PORT-002", Severity.OK, "", "Không có xung đột ở " + wanted.size() + " cổng mà workspace cần",
                    List.of(String.join(", ", wanted.keySet().stream().map(String::valueOf).toList()))));
        }
        return out;
    }
}
