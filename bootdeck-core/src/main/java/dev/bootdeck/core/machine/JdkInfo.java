package dev.bootdeck.core.machine;

import dev.bootdeck.core.util.Versions;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import java.util.Properties;

/**
 * Một JDK trên máy, đọc từ file {@code release} trong thư mục cài, không cần chạy {@code java -version}.
 *
 * @param home     thư mục JDK
 * @param version  phiên bản đầy đủ, ví dụ "25.0.4.1"
 * @param major    phiên bản chính, ví dụ 25
 * @param vendor   nhà cung cấp, có thể rỗng
 * @param hasJavac có trình biên dịch (JDK) hay chỉ là JRE
 */
public record JdkInfo(Path home, String version, int major, String vendor, boolean hasJavac) {

    private static final boolean WINDOWS = System.getProperty("os.name", "").startsWith("Windows");

    public static Optional<JdkInfo> fromHome(Path home) {
        if (home == null) {
            return Optional.empty();
        }
        Path release = home.resolve("release");
        if (!Files.isRegularFile(release)) {
            return Optional.empty();
        }
        try (var in = Files.newBufferedReader(release)) {
            Properties p = new Properties();
            p.load(in);
            String version = unquote(p.getProperty("JAVA_VERSION"));
            if (version == null) {
                return Optional.empty();
            }
            String vendor = unquote(p.getProperty("IMPLEMENTOR"));
            boolean javac = Files.isRegularFile(home.resolve(WINDOWS ? "bin/javac.exe" : "bin/javac"));
            return Optional.of(new JdkInfo(home, version, Versions.javaMajor(version), vendor == null ? "" : vendor, javac));
        } catch (IOException | IllegalArgumentException e) {
            return Optional.empty();
        }
    }

    public String describe() {
        return "JDK " + version + (vendor.isEmpty() ? "" : " (" + vendor + ")");
    }

    private static String unquote(String s) {
        if (s == null) {
            return null;
        }
        s = s.strip();
        return s.length() >= 2 && s.startsWith("\"") && s.endsWith("\"") ? s.substring(1, s.length() - 1) : s;
    }
}
