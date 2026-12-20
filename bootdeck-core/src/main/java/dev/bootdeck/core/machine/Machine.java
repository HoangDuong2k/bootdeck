package dev.bootdeck.core.machine;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Những gì Doctor cần biết về máy. Tách thành interface để test bằng máy giả, và để mỗi thông tin chỉ được đo một lần
 * trong một lần quét.
 */
public interface Machine {

    boolean windows();

    /** JAVA_HOME và JDK nó trỏ tới. */
    JavaHome javaHome();

    /** JDK của lệnh {@code java} trong PATH. */
    Optional<JdkInfo> pathJava();

    /** Các JDK tìm thấy ở những thư mục cài phổ biến. */
    List<JdkInfo> installedJdks();

    Optional<Path> findOnPath(String command);

    DockerState docker();

    /** Mọi container (kể cả đã dừng). Rỗng nếu Docker không chạy. */
    List<DockerContainer> containers();

    /** Các cổng TCP đang được nghe trên máy, theo số cổng. */
    Map<Integer, Long> listeningPorts();

    /** Tên tiến trình theo PID, ví dụ "java.exe". */
    Optional<String> processName(long pid);

    /** Ứng dụng Docker Desktop, nếu có. */
    Optional<Path> dockerDesktopApp();

    /** RAM, CPU và dung lượng đĩa Docker đang dùng; rỗng nếu Engine không chạy. */
    Optional<DockerResources> dockerResources();

    /** Ổ đĩa chứa dữ liệu Docker (Windows: ổ chứa file .vhdx của Docker Desktop); rỗng nếu không xác định. */
    Optional<Disk> dockerDisk();

    /** Tổng RAM của máy (byte), 0 nếu không đọc được. */
    long hostMemoryBytes();

    /** Xóa kết quả đã đo, để lần quét sau đo lại. */
    void refresh();

    /**
     * @param raw       giá trị JAVA_HOME, {@code null} nếu chưa đặt
     * @param jdk       JDK nó trỏ tới, rỗng nếu thư mục không phải JDK
     * @param staleNote ghi chú khi giá trị trong cấu hình Windows khác với giá trị terminal hiện tại đang thấy
     */
    record JavaHome(String raw, Optional<JdkInfo> jdk, String staleNote) {
        public boolean isSet() {
            return raw != null && !raw.isBlank();
        }
    }

    /**
     * @param cli           đường dẫn lệnh docker, rỗng nếu chưa cài
     * @param serverVersion phiên bản Docker Engine, {@code null} nếu Engine không chạy
     * @param error         lỗi khi hỏi Engine
     */
    record DockerState(Optional<Path> cli, String serverVersion, String error) {
        public boolean installed() {
            return cli.isPresent();
        }

        public boolean running() {
            return serverVersion != null;
        }
    }

    /**
     * @param name           tên container
     * @param composeProject nhãn com.docker.compose.project, có thể rỗng
     * @param composeService nhãn com.docker.compose.service, có thể rỗng
     * @param image          image
     * @param state          running, exited...
     * @param status         mô tả trạng thái của Docker, ví dụ "Up 5 minutes (healthy)"
     * @param publishedPorts cổng máy được publish
     */
    record DockerContainer(String name, String composeProject, String composeService, String image, String state,
                           String status, List<Integer> publishedPorts) {
        public boolean running() {
            return "running".equalsIgnoreCase(state);
        }
    }

    /**
     * @param memoryBytes      RAM cấp cho Docker Engine (với Docker Desktop là RAM của máy ảo WSL/VM)
     * @param cpus             số CPU của Engine
     * @param usedBytes        tổng dung lượng image, container, volume, cache build
     * @param reclaimableBytes phần có thể dọn (theo {@code docker system df})
     */
    record DockerResources(long memoryBytes, int cpus, long usedBytes, long reclaimableBytes) {
    }

    /**
     * @param path       file hoặc thư mục chứa dữ liệu Docker
     * @param freeBytes  dung lượng trống của ổ
     * @param totalBytes dung lượng ổ
     */
    record Disk(Path path, long freeBytes, long totalBytes) {
    }
}
