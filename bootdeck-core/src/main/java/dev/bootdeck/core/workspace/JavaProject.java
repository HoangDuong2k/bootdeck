package dev.bootdeck.core.workspace;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * Một dự án Java tìm thấy trong workspace (thư mục có pom.xml hoặc build.gradle).
 *
 * @param dir                thư mục dự án
 * @param name               tên thư mục, trùng với tên service trong compose theo quy ước
 * @param buildTool          Maven hay Gradle
 * @param javaRelease        phiên bản Java dự án yêu cầu, {@code null} nếu không khai báo
 * @param springBootVersion  phiên bản Spring Boot, {@code null} nếu không dùng
 * @param testcontainers     có dùng Testcontainers (test cần Docker)
 * @param actuator           có spring-boot-starter-actuator (có /actuator/health)
 * @param web                là ứng dụng web (có cổng HTTP)
 * @param serverPort         cổng HTTP theo application.yml/properties, {@code null} nếu không xác định
 * @param gradleWrapperVersion phiên bản Gradle của wrapper, {@code null} nếu không có
 * @param features           thư viện đáng chú ý: {@link #TRACING}, {@link #SPRINGDOC}, {@link #FLYWAY},
 *                           {@link #LIQUIBASE}, {@link #KAFKA}
 * @param config             vài thuộc tính Spring đọc từ application.yml/properties (không có mật khẩu)
 */
public record JavaProject(Path dir, String name, BuildTool buildTool, Integer javaRelease, String springBootVersion,
                          boolean testcontainers, boolean actuator, boolean web, Integer serverPort,
                          String gradleWrapperVersion, Set<String> features, Map<String, String> config) {

    public static final String TRACING = "tracing";
    public static final String SPRINGDOC = "springdoc";
    public static final String FLYWAY = "flyway";
    public static final String LIQUIBASE = "liquibase";
    public static final String KAFKA = "kafka";

    public JavaProject {
        features = Set.copyOf(features);
        config = Map.copyOf(config);
    }

    /** Nhận ra thư viện đáng chú ý từ danh sách artifactId (bỏ qua thư viện chỉ dùng cho test). */
    static Set<String> features(Collection<String> artifactIds) {
        Set<String> f = new TreeSet<>();
        for (String a : artifactIds) {
            if (a.endsWith("-test")) {
                continue;
            }
            if (a.startsWith("micrometer-tracing-bridge") || a.equals("spring-boot-starter-opentelemetry")
                    || a.startsWith("spring-boot-micrometer-tracing-") || a.equals("spring-boot-starter-zipkin")
                    || a.contains("sleuth")) {
                f.add(TRACING);
            }
            if (a.startsWith("springdoc-openapi") && a.contains("ui")) {
                f.add(SPRINGDOC);
            }
            if (a.contains("flyway")) {
                f.add(FLYWAY);
            }
            if (a.contains("liquibase")) {
                f.add(LIQUIBASE);
            }
            if (a.equals("spring-kafka") || a.equals("spring-boot-starter-kafka") || a.equals("spring-cloud-starter-stream-kafka")) {
                f.add(KAFKA);
            }
        }
        return f;
    }

    public boolean has(String feature) {
        return features.contains(feature);
    }

    /** Giá trị cấu hình, với {@code ${X:mặc-định}} đổi thành mặc định; {@code null} nếu không có hoặc chỉ là biến. */
    public String config(String key) {
        return SpringConfigReader.resolve(config.get(key));
    }

    public boolean windowsWrapper() {
        return Files.isRegularFile(dir.resolve(buildTool == BuildTool.MAVEN ? "mvnw.cmd" : "gradlew.bat"));
    }

    public Path unixWrapper() {
        return dir.resolve(buildTool == BuildTool.MAVEN ? "mvnw" : "gradlew");
    }

    public Path wrapperProperties() {
        return buildTool == BuildTool.MAVEN
                ? dir.resolve(".mvn/wrapper/maven-wrapper.properties")
                : dir.resolve("gradle/wrapper/gradle-wrapper.properties");
    }

    public boolean hasWrapper() {
        return windowsWrapper() || Files.isRegularFile(unixWrapper());
    }

    public Map<String, Object> toMap() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", name);
        m.put("dir", dir.toString());
        m.put("buildTool", buildTool);
        m.put("javaRelease", javaRelease);
        m.put("springBootVersion", springBootVersion);
        m.put("actuator", actuator);
        m.put("serverPort", serverPort);
        m.put("features", features);
        return m;
    }
}
