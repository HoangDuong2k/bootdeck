package dev.bootdeck.core.check;

import dev.bootdeck.core.util.Versions;

import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

/**
 * Phiên bản Gradle tối thiểu để chạy trên từng phiên bản Java, theo bảng tương thích của Gradle
 * (docs.gradle.org/current/userguide/compatibility.html).
 */
final class GradleCompat {

    private static final TreeMap<Integer, String> MIN_GRADLE = new TreeMap<>(Map.ofEntries(
            Map.entry(8, "2.0"), Map.entry(9, "4.3"), Map.entry(10, "4.7"), Map.entry(11, "5.0"),
            Map.entry(12, "5.4"), Map.entry(13, "6.0"), Map.entry(14, "6.3"), Map.entry(15, "6.7"),
            Map.entry(16, "7.0"), Map.entry(17, "7.3"), Map.entry(18, "7.5"), Map.entry(19, "7.6"),
            Map.entry(20, "8.3"), Map.entry(21, "8.5"), Map.entry(22, "8.8"), Map.entry(23, "8.10"),
            Map.entry(24, "8.14"), Map.entry(25, "9.1.0")));

    private GradleCompat() {
    }

    /** Gradle tối thiểu cho Java {@code javaMajor}; rỗng nếu Java mới hơn bảng (chưa biết). */
    static Optional<String> minimumGradle(int javaMajor) {
        return Optional.ofNullable(MIN_GRADLE.get(javaMajor));
    }

    static boolean newestKnown(int javaMajor) {
        return javaMajor <= MIN_GRADLE.lastKey();
    }

    /** {@code true} nếu chắc chắn không chạy được; {@code false} nếu chạy được hoặc chưa biết. */
    static boolean incompatible(String gradleVersion, int javaMajor) {
        if (Versions.compare(gradleVersion, "9.0") >= 0 && javaMajor < 17) {
            return true; // Gradle 9 cần Java 17 trở lên để chạy
        }
        return minimumGradle(javaMajor).map(min -> Versions.compare(gradleVersion, min) < 0).orElse(false);
    }
}
