package dev.bootdeck.core.workspace;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

/**
 * Kết quả quét một thư mục làm việc.
 *
 * @param root          thư mục gốc
 * @param projects      các dự án Java
 * @param composeFiles  các file docker-compose
 * @param envTemplates  các cặp .env.example / .env
 * @param ideaDirs      các thư mục .idea (cấu hình IntelliJ)
 * @param problems      lỗi đọc file (file hỏng, YAML sai cú pháp...)
 */
public record Workspace(Path root, List<JavaProject> projects, List<ComposeFile> composeFiles,
                        List<EnvTemplate> envTemplates, List<Path> ideaDirs, List<String> problems) {

    public Optional<JavaProject> project(String name) {
        return projects.stream().filter(p -> p.name().equals(name)).findFirst();
    }

    /** Đường dẫn ngắn gọn để hiển thị, tính từ thư mục gốc. */
    public String rel(Path p) {
        try {
            Path r = root.relativize(p);
            String s = r.toString().replace('\\', '/');
            return s.isEmpty() ? "." : s;
        } catch (IllegalArgumentException e) {
            return p.toString();
        }
    }
}
