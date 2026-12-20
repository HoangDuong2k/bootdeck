package dev.bootdeck.core.workspace;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

/**
 * @param file        đường dẫn file compose
 * @param projectName tên project của compose ({@code name:} hoặc tên thư mục), là tiền tố tên container
 * @param services    các service
 */
public record ComposeFile(Path file, String projectName, List<ComposeService> services) {

    public Path dir() {
        return file.getParent();
    }

    public Optional<ComposeService> service(String name) {
        return services.stream().filter(s -> s.name().equals(name)).findFirst();
    }
}
