package dev.bootdeck.core.check;

import dev.bootdeck.core.model.Finding;
import dev.bootdeck.core.model.Severity;
import dev.bootdeck.core.workspace.ComposeFile;
import dev.bootdeck.core.workspace.Workspace;

import java.time.Duration;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

public record DoctorReport(Workspace workspace, List<Finding> findings, Duration elapsed) {

    public long count(Severity s) {
        return findings.stream().filter(f -> f.severity() == s).count();
    }

    public boolean hasAtLeast(Severity s) {
        return findings.stream().anyMatch(f -> f.severity().atLeast(s));
    }

    public Optional<Finding> find(String id) {
        return findings.stream().filter(f -> f.id().equals(id)).findFirst();
    }

    public Map<String, Object> toMap() {
        Map<String, Object> summary = new LinkedHashMap<>();
        Map<Severity, Long> counts = new EnumMap<>(Severity.class);
        for (Severity s : Severity.values()) {
            counts.put(s, count(s));
            summary.put(s.name(), count(s));
        }
        Map<String, Object> ws = new LinkedHashMap<>();
        ws.put("root", workspace.root().toString());
        ws.put("projects", workspace.projects().stream().map(p -> p.toMap()).toList());
        ws.put("composeFiles", workspace.composeFiles().stream().map(c -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("file", workspace.rel(c.file()));
            m.put("project", c.projectName());
            m.put("services", c.services().stream().map(s -> s.toMap()).toList());
            return m;
        }).toList());
        ws.put("envTemplates", workspace.envTemplates().stream().map(t -> workspace.rel(t.example())).toList());
        ws.put("problems", workspace.problems());

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("workspace", ws);
        m.put("elapsedMs", elapsed.toMillis());
        m.put("summary", summary);
        m.put("findings", findings.stream().map(Finding::toMap).toList());
        return m;
    }

    public List<ComposeFile> composeFiles() {
        return workspace.composeFiles();
    }
}
