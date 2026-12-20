package dev.bootdeck.core.workspace;

import dev.bootdeck.core.util.Versions;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Đọc build.gradle(.kts) bằng biểu thức chính quy: đủ cho các khai báo phổ biến, không chạy Gradle. */
final class GradleReader {

    private static final Pattern[] RELEASE = {
            Pattern.compile("JavaLanguageVersion\\.of\\(\\s*(\\d+)\\s*\\)"),
            Pattern.compile("jvmToolchain\\(\\s*(\\d+)\\s*\\)"),
            Pattern.compile("(?:sourceCompatibility|targetCompatibility)\\s*=\\s*(?:JavaVersion\\.VERSION_)?['\"]?(\\d+(?:[._]\\d+)?)"),
            Pattern.compile("options\\.release(?:\\.set\\(|\\s*=\\s*)(\\d+)")
    };
    private static final Pattern BOOT_PLUGIN = Pattern.compile(
            "id\\s*\\(?\\s*['\"]org\\.springframework\\.boot['\"]\\s*\\)?\\s*version\\s*['\"]([^'\"]+)['\"]");
    private static final Pattern WRAPPER_VERSION = Pattern.compile("gradle-([\\d.]+(?:-[\\w.-]+?)?)-(?:bin|all)\\.zip");

    /** Toạ độ dependency dạng chuỗi: "nhóm:artifact" hoặc "nhóm:artifact:phiên-bản". */
    private static final Pattern COORDINATE = Pattern.compile("['\"][\\w.-]+:([\\w.-]+)(?::[^'\"]*)?['\"]");

    record GradleInfo(Integer javaRelease, String springBootVersion, boolean testcontainers, boolean actuator,
                      boolean web, String wrapperVersion, java.util.Set<String> features) {
    }

    private GradleReader() {
    }

    static GradleInfo read(Path buildFile) throws Exception {
        String text = Files.readString(buildFile);
        Integer release = null;
        for (Pattern p : RELEASE) {
            Matcher m = p.matcher(text);
            if (m.find()) {
                int major = Versions.javaMajor(m.group(1).replace('_', '.'));
                if (major > 0) {
                    release = major;
                    break;
                }
            }
        }
        Matcher boot = BOOT_PLUGIN.matcher(text);
        String bootVersion = boot.find() ? boot.group(1) : null;
        Path props = buildFile.getParent().resolve("gradle/wrapper/gradle-wrapper.properties");
        String wrapper = Files.isRegularFile(props) ? wrapperVersion(Files.readString(props)) : null;
        java.util.List<String> artifacts = new java.util.ArrayList<>();
        Matcher c = COORDINATE.matcher(text);
        while (c.find()) {
            artifacts.add(c.group(1));
        }
        return new GradleInfo(release, bootVersion, text.contains("testcontainers"),
                text.contains("spring-boot-starter-actuator"), text.contains("spring-boot-starter-web"), wrapper,
                JavaProject.features(artifacts));
    }

    static String wrapperVersion(String properties) {
        Matcher m = WRAPPER_VERSION.matcher(properties);
        return m.find() ? m.group(1) : null;
    }
}
