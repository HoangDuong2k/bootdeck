package dev.bootdeck.core.services;

import dev.bootdeck.core.workspace.ComposeService;
import dev.bootdeck.core.workspace.JavaProject;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Đường tắt mở nhanh của một service: Swagger, health, giao diện web của hạ tầng (Mailpit, RabbitMQ...). */
public final class ServiceLinks {

    /** Giao diện web của image hạ tầng phổ biến: phần tên image → (cổng trong container, nhãn). */
    private static final List<Ui> KNOWN = List.of(
            new Ui("mailpit", 8025, "Hộp thư"), new Ui("mailhog", 8025, "Hộp thư"),
            new Ui("rabbitmq", 15672, "RabbitMQ"), new Ui("kafka-ui", 8080, "Kafka UI"), new Ui("akhq", 8080, "AKHQ"),
            new Ui("redpanda", 8080, "Redpanda Console"), new Ui("pgadmin", 80, "pgAdmin"), new Ui("adminer", 8080, "Adminer"),
            new Ui("redisinsight", 5540, "RedisInsight"), new Ui("minio", 9001, "MinIO"), new Ui("keycloak", 8080, "Keycloak"),
            new Ui("grafana", 3000, "Grafana"), new Ui("prometheus", 9090, "Prometheus"), new Ui("jaeger", 16686, "Jaeger"),
            new Ui("zipkin", 9411, "Zipkin"));
    /** Cổng trong container thường là trang web (cho service không phải Spring, ví dụ frontend sau nginx). */
    private static final List<Integer> WEB_PORTS = List.of(80, 3000, 4200, 5173, 8080);

    private record Ui(String image, int containerPort, String label) {
    }

    public record Link(String label, String url) {
        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("label", label);
            m.put("url", url);
            return m;
        }
    }

    private ServiceLinks() {
    }

    public static List<Link> of(ServiceDef def) {
        List<Link> links = new ArrayList<>();
        JavaProject p = def.project();
        if (p != null && p.web() && def.port().isPresent()) {
            int port = def.port().get();
            String context = trimSlash(p.config("server.servlet.context-path"));
            String base = "http://localhost:" + port + context;
            if (p.has(JavaProject.SPRINGDOC) && !"false".equals(p.config("springdoc.swagger-ui.enabled"))) {
                String path = p.config("springdoc.swagger-ui.path");
                links.add(new Link("Swagger", base + (path == null ? "/swagger-ui.html" : "/" + trimSlash(path).replaceFirst("^/", ""))));
            }
            if (p.actuator()) {
                String mport = p.config("management.server.port");
                String mbase = mport != null && mport.matches("\\d+") ? "http://localhost:" + mport : base;
                String actuator = p.config("management.endpoints.web.base-path");
                links.add(new Link("Health", mbase + (actuator == null ? "/actuator" : trimSlash(actuator)) + "/health"));
            }
            return links;
        }
        ComposeService s = def.service();
        if (s == null || s.ports().isEmpty()) {
            return links;
        }
        String image = s.image() == null ? "" : s.image().toLowerCase(Locale.ROOT);
        for (Ui ui : KNOWN) {
            if (image.contains(ui.image())) {
                s.ports().stream().filter(pm -> pm.container() == ui.containerPort()).findFirst()
                        .ifPresent(pm -> links.add(new Link(ui.label(), "http://localhost:" + pm.host() + "/")));
                return links;
            }
        }
        if (!def.infra()) {
            s.ports().stream().filter(pm -> WEB_PORTS.contains(pm.container())).findFirst()
                    .ifPresent(pm -> links.add(new Link("Mở web", "http://localhost:" + pm.host() + "/")));
        }
        return links;
    }

    /** "/api/" → "/api", "" hoặc "/" → "". */
    private static String trimSlash(String path) {
        if (path == null || path.isBlank() || path.equals("/")) {
            return "";
        }
        String p = path.strip();
        if (!p.startsWith("/")) {
            p = "/" + p;
        }
        return p.endsWith("/") ? p.substring(0, p.length() - 1) : p;
    }
}
