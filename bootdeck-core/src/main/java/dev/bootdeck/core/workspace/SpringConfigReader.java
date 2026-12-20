package dev.bootdeck.core.workspace;

import dev.bootdeck.core.util.Yaml;

import java.io.IOException;
import java.io.StringReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Đọc vài thuộc tính cấu hình của ứng dụng Spring Boot từ application.yml / application.properties (profile mặc định).
 *
 * <p>Chỉ giữ những khoá trong danh sách {@link #KEYS}: cấu hình thường có mật khẩu, nên không giữ lại thứ không cần.
 */
final class SpringConfigReader {

    private static final Pattern PLACEHOLDER = Pattern.compile("^\\$\\{[^:}]+:([^}]*)}$");

    /** Các khoá được giữ lại. URL datasource được bỏ phần query (có thể chứa mật khẩu). */
    static final Set<String> KEYS = Set.of(
            "server.port", "server.servlet.context-path",
            "spring.application.name",
            "spring.datasource.url",
            "spring.flyway.enabled", "spring.flyway.locations", "spring.flyway.default-schema", "spring.flyway.schemas",
            "spring.flyway.table",
            "spring.liquibase.enabled", "spring.liquibase.change-log", "spring.liquibase.default-schema",
            "spring.kafka.template.observation-enabled", "spring.kafka.listener.observation-enabled",
            "springdoc.swagger-ui.path", "springdoc.swagger-ui.enabled",
            "management.server.port", "management.endpoints.web.base-path", "management.endpoints.web.exposure.include");

    private SpringConfigReader() {
    }

    /** Các khoá trong {@link #KEYS} tìm thấy ở cấu hình mặc định (không theo profile). */
    static Map<String, String> read(Path projectDir) {
        Path res = projectDir.resolve("src/main/resources");
        Map<String, String> out = new LinkedHashMap<>();
        try {
            Path props = res.resolve("application.properties");
            if (Files.isRegularFile(props)) {
                Properties p = new Properties();
                p.load(new StringReader(Files.readString(props)));
                for (String k : p.stringPropertyNames()) {
                    if (KEYS.contains(k)) {
                        out.put(k, p.getProperty(k).strip());
                    }
                }
            }
            // YAML được ưu tiên hơn properties khi trùng (giống thứ tự Spring Boot nạp trong cùng thư mục là không xác
            // định rõ với người dùng; chọn YAML vì phổ biến hơn)
            for (String name : List.of("application.yaml", "application.yml")) {
                Path f = res.resolve(name);
                if (!Files.isRegularFile(f)) {
                    continue;
                }
                for (Object doc : Yaml.loadAll(Files.readString(f))) {
                    // Bỏ qua các phần chỉ áp dụng cho một profile cụ thể
                    if (Yaml.get(doc, "spring.config.activate.on-profile") != null) {
                        continue;
                    }
                    flatten("", doc, out);
                }
            }
        } catch (IOException | RuntimeException e) {
            // cấu hình hỏng: dùng những gì đọc được
        }
        out.computeIfPresent("spring.datasource.url", (k, v) -> stripQuery(v));
        return out;
    }

    private static void flatten(String prefix, Object node, Map<String, String> out) {
        if (node instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> e : map.entrySet()) {
                String key = prefix.isEmpty() ? String.valueOf(e.getKey()) : prefix + "." + e.getKey();
                flatten(key, e.getValue(), out);
            }
        } else if (node instanceof List<?> list) {
            if (KEYS.contains(prefix)) {
                out.put(prefix, String.join(",", list.stream().map(String::valueOf).toList()));
            }
        } else if (node != null && KEYS.contains(prefix)) {
            out.put(prefix, String.valueOf(node).strip());
        }
    }

    /** Bỏ phần {@code ?...} của URL JDBC, chỉ giữ currentSchema nếu có. */
    static String stripQuery(String url) {
        int q = url.indexOf('?');
        if (q < 0) {
            return url;
        }
        Matcher m = Pattern.compile("(?i)[?&]currentSchema=([\\w,]+)").matcher(url);
        return url.substring(0, q) + (m.find() ? "?currentSchema=" + m.group(1) : "");
    }

    static Integer serverPort(Map<String, String> config, boolean web) {
        String value = config.get("server.port");
        if (value == null) {
            return web ? 8080 : null;
        }
        Integer port = parsePort(value);
        return port == null && web && !value.startsWith("${") ? 8080 : port;
    }

    static Integer parsePort(String value) {
        Matcher m = PLACEHOLDER.matcher(value.strip());
        String v = m.matches() ? m.group(1) : value;
        try {
            int port = Integer.parseInt(v.strip());
            return port > 0 && port < 65536 ? port : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** Giá trị, với {@code ${X:mặc-định}} thay bằng giá trị mặc định; {@code null} nếu là biến không có mặc định. */
    static String resolve(String value) {
        if (value == null) {
            return null;
        }
        Matcher m = PLACEHOLDER.matcher(value.strip());
        if (m.matches()) {
            return m.group(1);
        }
        return value.contains("${") ? null : value;
    }
}
