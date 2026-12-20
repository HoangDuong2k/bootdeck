package dev.bootdeck.app;

import dev.bootdeck.core.util.Json;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Cài đặt của Bootdeck và thư mục dữ liệu: %LOCALAPPDATA%\Bootdeck trên Windows, ~/.bootdeck ở nơi khác.
 * Mỗi workspace có thư mục riêng (tên thư mục + mã băm đường dẫn) để log của các dự án không lẫn nhau.
 */
final class Settings {

    private final Path file;
    private volatile boolean notifications = true;
    private volatile boolean persistLogs = true;

    private Settings(Path file) {
        this.file = file;
    }

    static Path baseDir() {
        String override = System.getProperty("bootdeck.data");
        if (override != null && !override.isBlank()) {
            return Path.of(override);
        }
        String local = System.getenv("LOCALAPPDATA");
        if (System.getProperty("os.name", "").startsWith("Windows") && local != null) {
            return Path.of(local, "Bootdeck");
        }
        return Path.of(System.getProperty("user.home"), ".bootdeck");
    }

    static Path workspaceDir(Path root) {
        String abs = root.toAbsolutePath().normalize().toString().toLowerCase(java.util.Locale.ROOT);
        String hash;
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(abs.getBytes(StandardCharsets.UTF_8));
            hash = HexFormat.of().formatHex(d, 0, 4);
        } catch (NoSuchAlgorithmException e) {
            hash = Integer.toHexString(abs.hashCode());
        }
        String name = root.getFileName() == null ? "root" : root.getFileName().toString().replaceAll("[^\\w.-]", "_");
        return baseDir().resolve("workspaces").resolve(name + "-" + hash);
    }

    static Settings load() {
        Settings s = new Settings(baseDir().resolve("settings.json"));
        try {
            if (Files.isRegularFile(s.file) && Json.parse(Files.readString(s.file)) instanceof Map<?, ?> m) {
                if (m.get("notifications") instanceof Boolean b) {
                    s.notifications = b;
                }
                if (m.get("persistLogs") instanceof Boolean b) {
                    s.persistLogs = b;
                }
            }
        } catch (IOException | RuntimeException e) {
            // file hỏng: dùng mặc định
        }
        return s;
    }

    boolean notifications() {
        return notifications;
    }

    boolean persistLogs() {
        return persistLogs;
    }

    synchronized void update(Boolean notifications, Boolean persistLogs) throws IOException {
        if (notifications != null) {
            this.notifications = notifications;
        }
        if (persistLogs != null) {
            this.persistLogs = persistLogs;
        }
        Files.createDirectories(file.getParent());
        Files.writeString(file, Json.write(toMap()));
    }

    Map<String, Object> toMap() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("notifications", notifications);
        m.put("persistLogs", persistLogs);
        return m;
    }
}
