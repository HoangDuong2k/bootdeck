package dev.bootdeck.core.services;

import dev.bootdeck.core.workspace.ComposeFile;
import dev.bootdeck.core.workspace.ComposeService;
import dev.bootdeck.core.workspace.JavaProject;

import java.util.List;
import java.util.Optional;

/**
 * Một service Bootdeck quản lý: ghép service trong compose với dự án cùng tên trong workspace (nếu có).
 *
 * @param name    tên (tên service compose, hoặc tên dự án nếu không có trong compose)
 * @param infra   hạ tầng (service compose không có profile: postgres, kafka...)
 * @param compose file compose chứa service, có thể {@code null}
 * @param service service trong compose, có thể {@code null}
 * @param project dự án mã nguồn cùng tên, có thể {@code null}
 */
public record ServiceDef(String name, boolean infra, ComposeFile compose, ComposeService service, JavaProject project) {

    public boolean canImage() {
        return service != null;
    }

    public boolean canCode() {
        return project != null;
    }

    /** Cổng chính để kiểm tra sức khoẻ: server.port của dự án, nếu không thì cổng publish đầu tiên. */
    public Optional<Integer> port() {
        if (project != null && project.serverPort() != null) {
            return Optional.of(project.serverPort());
        }
        if (service != null && !service.ports().isEmpty()) {
            return Optional.of(service.ports().getFirst().host());
        }
        return Optional.empty();
    }

    public List<String> profiles() {
        return service == null ? List.of() : service.profiles();
    }

    /** Profile Spring dùng khi chạy từ mã nguồn: lấy theo SPRING_PROFILES_ACTIVE khai báo trong compose. */
    public Optional<String> springProfile() {
        if (service == null) {
            return Optional.empty();
        }
        String p = service.environment().get("SPRING_PROFILES_ACTIVE");
        return p == null || p.isBlank() || p.contains("$") ? Optional.empty() : Optional.of(p.strip());
    }

    public boolean actuator() {
        return project != null ? project.actuator() : !infra;
    }
}
