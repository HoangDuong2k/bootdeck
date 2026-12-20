package dev.bootdeck.app;

import dev.bootdeck.core.machine.JdkInfo;
import dev.bootdeck.core.machine.Machine;
import dev.bootdeck.core.model.Fix;
import dev.bootdeck.core.util.ProcessRunner;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

/**
 * Thực hiện nút "Sửa". Chỉ có các hành động trong {@link Fix.Type}; mọi tham số được kiểm tra lại với trạng thái máy
 * thật, không tin dữ liệu gửi lên.
 */
final class FixExecutor {

    record Result(boolean ok, String message) {
    }

    private final Path workspaceRoot;
    private final Machine machine;

    FixExecutor(Path workspaceRoot, Machine machine) {
        this.workspaceRoot = workspaceRoot;
        this.machine = machine;
    }

    Result execute(Fix.Action action) {
        return switch (action.type()) {
            case SET_JAVA_HOME -> setJavaHome(action.params().get("path"));
            case DOCKER_STOP -> dockerStop(action.params().get("container"));
            case START_DOCKER_DESKTOP -> startDockerDesktop();
            case COPY_ENV_EXAMPLE -> copyEnv(action.params().get("example"));
        };
    }

    private Result setJavaHome(String path) {
        boolean known = machine.installedJdks().stream().map(JdkInfo::home).anyMatch(h -> h.toString().equals(path));
        if (!known) {
            return new Result(false, "Thư mục không phải một JDK đã cài: " + path);
        }
        if (!machine.windows()) {
            return new Result(false, "Trên hệ điều hành này, hãy thêm dòng export JAVA_HOME=\"" + path + "\" vào ~/.bashrc hoặc ~/.zshrc.");
        }
        ProcessRunner.Result r = ProcessRunner.run(Duration.ofSeconds(15), List.of("setx", "JAVA_HOME", path));
        return r.ok()
                ? new Result(true, "Đã đặt JAVA_HOME=" + path + ". Terminal và IDE mở sau thời điểm này sẽ nhận giá trị mới.")
                : new Result(false, "setx lỗi: " + r.output().strip());
    }

    private Result dockerStop(String container) {
        boolean exists = machine.containers().stream().anyMatch(c -> c.name().equals(container));
        if (!exists || machine.docker().cli().isEmpty()) {
            return new Result(false, "Không thấy container " + container);
        }
        ProcessRunner.Result r = ProcessRunner.run(Duration.ofSeconds(60),
                List.of(machine.docker().cli().get().toString(), "stop", container));
        return r.ok() ? new Result(true, "Đã dừng " + container) : new Result(false, "docker stop lỗi: " + r.output().strip());
    }

    private Result startDockerDesktop() {
        var app = machine.dockerDesktopApp();
        if (app.isEmpty()) {
            return new Result(false, "Không tìm thấy Docker Desktop");
        }
        try {
            if (machine.windows()) {
                // Mở qua explorer để Docker Desktop không là tiến trình con của Bootdeck (tắt Bootdeck không kéo theo Docker)
                new ProcessBuilder("explorer.exe", app.get().toString()).start();
            } else {
                new ProcessBuilder("open", "-a", "Docker").start();
            }
            return new Result(true, "Đang mở Docker Desktop. Đợi khoảng 30 giây rồi quét lại.");
        } catch (IOException e) {
            return new Result(false, "Không mở được Docker Desktop: " + e.getMessage());
        }
    }

    private Result copyEnv(String example) {
        Path src;
        try {
            src = Path.of(example).toAbsolutePath().normalize();
        } catch (RuntimeException e) {
            return new Result(false, "Đường dẫn không hợp lệ");
        }
        if (!src.startsWith(workspaceRoot) || !src.getFileName().toString().equals(".env.example") || !Files.isRegularFile(src)) {
            return new Result(false, "Chỉ chép được file .env.example nằm trong workspace");
        }
        Path target = src.resolveSibling(".env");
        if (Files.exists(target)) {
            return new Result(false, ".env đã có, không ghi đè");
        }
        try {
            Files.copy(src, target);
            return new Result(true, "Đã tạo " + workspaceRoot.relativize(target) + ". Nhớ điền giá trị cho các biến.");
        } catch (IOException e) {
            return new Result(false, "Không chép được: " + e.getMessage());
        }
    }
}
