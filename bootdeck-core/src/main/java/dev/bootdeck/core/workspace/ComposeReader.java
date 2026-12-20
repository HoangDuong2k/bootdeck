package dev.bootdeck.core.workspace;

import dev.bootdeck.core.util.Yaml;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Đọc docker-compose.yml: tên project, service, cổng, profile, tên mạng, biến môi trường, phụ thuộc. */
public final class ComposeReader {

    private static final Pattern VAR = Pattern.compile("\\$\\{([A-Za-z_][A-Za-z0-9_]*)(?:(:?[-?])([^}]*))?}");

    private ComposeReader() {
    }

    public static ComposeFile read(Path file) throws Exception {
        Map<String, Object> root = Yaml.asMap(Yaml.load(Files.readString(file)));
        String name = Yaml.asString(root.get("name"));
        if (name == null || name.isBlank()) {
            name = file.toAbsolutePath().getParent().getFileName().toString().toLowerCase(Locale.ROOT)
                    .replaceAll("[^a-z0-9_-]", "");
        } else {
            name = substitute(name);
        }
        List<ComposeService> services = new ArrayList<>();
        for (Map.Entry<String, Object> e : Yaml.asMap(root.get("services")).entrySet()) {
            services.add(service(e.getKey(), Yaml.asMap(e.getValue())));
        }
        return new ComposeFile(file, name, List.copyOf(services));
    }

    private static ComposeService service(String name, Map<String, Object> s) {
        String image = s.get("image") == null ? null : substitute(String.valueOf(s.get("image")));
        List<ComposeService.PortMapping> ports = new ArrayList<>();
        for (Object p : Yaml.asList(s.get("ports"))) {
            ports.addAll(parsePort(p));
        }
        List<String> profiles = Yaml.asList(s.get("profiles")).stream().map(String::valueOf).toList();

        List<String> aliases = new ArrayList<>();
        Object networks = s.get("networks");
        if (networks instanceof Map<?, ?> nets) {
            for (Object net : nets.values()) {
                for (Object a : Yaml.asList(Yaml.asMap(net).get("aliases"))) {
                    aliases.add(String.valueOf(a));
                }
            }
        }

        Map<String, String> env = new LinkedHashMap<>();
        Object environment = s.get("environment");
        if (environment instanceof Map<?, ?> m) {
            m.forEach((k, v) -> env.put(String.valueOf(k), v == null ? "" : String.valueOf(v)));
        } else {
            for (Object item : Yaml.asList(environment)) {
                String line = String.valueOf(item);
                int eq = line.indexOf('=');
                env.put(eq < 0 ? line : line.substring(0, eq), eq < 0 ? "" : line.substring(eq + 1));
            }
        }

        List<String> dependsOn = new ArrayList<>();
        Object deps = s.get("depends_on");
        if (deps instanceof Map<?, ?> m) {
            m.keySet().forEach(k -> dependsOn.add(String.valueOf(k)));
        } else {
            Yaml.asList(deps).forEach(d -> dependsOn.add(String.valueOf(d)));
        }
        return new ComposeService(name, image, List.copyOf(ports), profiles, List.copyOf(aliases), env, List.copyOf(dependsOn));
    }

    /** Các dạng: "5432:5432", "127.0.0.1:5432:5432", "8000-8002:8000-8002", 5432, {published: 5432, target: 5432}. */
    static List<ComposeService.PortMapping> parsePort(Object spec) {
        List<ComposeService.PortMapping> out = new ArrayList<>();
        if (spec instanceof Map<?, ?> m) {
            if ("udp".equals(String.valueOf(m.get("protocol")))) {
                return out;
            }
            Integer host = toInt(m.get("published"));
            Integer target = toInt(m.get("target"));
            if (host != null) {
                out.add(new ComposeService.PortMapping(host, target == null ? host : target));
            }
            return out;
        }
        String s = substitute(String.valueOf(spec)).strip();
        if (s.endsWith("/udp")) {
            return out;
        }
        s = s.replaceAll("/tcp$", "");
        // Bỏ địa chỉ IP phía trước (kể cả IPv6 trong ngoặc vuông)
        s = s.replaceFirst("^\\[[^]]+]:", "");
        String[] parts = s.split(":");
        if (parts.length == 3) {
            parts = new String[]{parts[1], parts[2]};
        }
        if (parts.length != 2) {
            return out; // chỉ có cổng container: Docker tự chọn cổng máy, không cần kiểm tra
        }
        int[] hostRange = range(parts[0]);
        int[] targetRange = range(parts[1]);
        if (hostRange == null || targetRange == null || hostRange[1] - hostRange[0] > 50) {
            return out;
        }
        for (int i = 0; i <= hostRange[1] - hostRange[0]; i++) {
            out.add(new ComposeService.PortMapping(hostRange[0] + i, Math.min(targetRange[0] + i, targetRange[1])));
        }
        return out;
    }

    private static int[] range(String s) {
        try {
            int dash = s.indexOf('-');
            if (dash < 0) {
                int v = Integer.parseInt(s.strip());
                return new int[]{v, v};
            }
            return new int[]{Integer.parseInt(s.substring(0, dash).strip()), Integer.parseInt(s.substring(dash + 1).strip())};
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static Integer toInt(Object o) {
        if (o == null) {
            return null;
        }
        try {
            return Integer.parseInt(substitute(String.valueOf(o)).strip());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /**
     * Thay {@code ${VAR:-mặc định}} bằng biến môi trường của tiến trình hoặc giá trị mặc định. Cố ý không đọc .env để
     * không chạm vào secret; các trường cần ở đây (image, cổng) gần như luôn có giá trị mặc định.
     */
    static String substitute(String s) {
        if (s == null || !s.contains("$")) {
            return s;
        }
        Matcher m = VAR.matcher(s);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            String value = System.getenv(m.group(1));
            String op = m.group(2);
            String def = m.group(3) == null ? "" : m.group(3);
            String r;
            if (op == null) {
                r = value == null ? "" : value;
            } else if (op.startsWith(":")) {
                r = value == null || value.isEmpty() ? (op.endsWith("-") ? def : "") : value;
            } else {
                r = value == null ? (op.equals("-") ? def : "") : value;
            }
            m.appendReplacement(sb, Matcher.quoteReplacement(r));
        }
        m.appendTail(sb);
        return sb.toString();
    }
}
