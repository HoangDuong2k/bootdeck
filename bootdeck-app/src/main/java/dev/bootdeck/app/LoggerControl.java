package dev.bootdeck.app;

import com.sun.tools.attach.VirtualMachine;
import dev.bootdeck.core.services.ServiceDef;
import dev.bootdeck.core.util.Json;
import dev.bootdeck.core.workspace.JavaProject;

import javax.management.MBeanServerConnection;
import javax.management.ObjectName;
import javax.management.remote.JMXConnector;
import javax.management.remote.JMXConnectorFactory;
import javax.management.remote.JMXServiceURL;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Đổi mức log của service Spring Boot đang chạy, không cần khởi động lại, qua endpoint {@code loggers} của Actuator.
 *
 * <p>Thử HTTP trước ({@code /actuator/loggers}, cần mở endpoint này). Nếu không được và service là tiến trình Java trên
 * máy, nối JMX vào tiến trình đó (Attach API: chỉ tiến trình cùng người dùng, không mở cổng mạng nào). Bootdeck bật sẵn
 * MBean Loggers cho service nó chạy từ code.
 */
final class LoggerControl implements AutoCloseable {

    static final List<String> LEVELS = List.of("TRACE", "DEBUG", "INFO", "WARN", "ERROR", "OFF");
    private static final String MBEAN = "org.springframework.boot:type=Endpoint,name=Loggers,*";

    private final HttpClient http;
    private final Map<Long, JMXConnector> jmx = new ConcurrentHashMap<>();

    LoggerControl(HttpClient http) {
        this.http = http;
    }

    static String validLogger(String name) {
        if (name == null || !(name.equals("ROOT") || name.matches("[A-Za-z_$][\\w$.-]{0,250}"))) {
            throw new IllegalArgumentException("Tên logger không hợp lệ");
        }
        return name;
    }

    /** Danh sách logger: {via, levels, loggers: [{name, configured, effective}]}. */
    Map<String, Object> list(ServiceDef def, Long pid) throws Exception {
        String httpError;
        try {
            HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create(baseUrl(def)))
                    .timeout(Duration.ofSeconds(5)).GET().build(), HttpResponse.BodyHandlers.ofString());
            if (r.statusCode() == 200 && Json.parse(r.body()) instanceof Map<?, ?> m && m.containsKey("loggers")) {
                return describe("http", m);
            }
            httpError = "HTTP " + r.statusCode();
        } catch (IOException e) {
            httpError = "không kết nối được";
        }
        if (pid == null) {
            throw new IllegalStateException(unavailable(def, httpError));
        }
        Object result = withJmx(pid, def, (s, n) -> s.invoke(n, "loggers", new Object[0], new String[0]));
        if (!(result instanceof Map<?, ?> m)) {
            throw new IllegalStateException("MBean Loggers trả về dữ liệu lạ");
        }
        return describe("jmx", m);
    }

    /** Đặt mức cho một logger; {@code level} rỗng là bỏ mức đã đặt (theo logger cha). */
    String set(ServiceDef def, Long pid, String logger, String level) throws Exception {
        validLogger(logger);
        String lv = level == null || level.isBlank() ? null : level.toUpperCase(java.util.Locale.ROOT);
        if (lv != null && !LEVELS.contains(lv)) {
            throw new IllegalArgumentException("Mức log không hợp lệ: " + level);
        }
        String body = "{\"configuredLevel\":" + (lv == null ? "null" : "\"" + lv + "\"") + "}";
        String httpError;
        try {
            HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create(baseUrl(def) + "/"
                            + URLEncoder.encode(logger, StandardCharsets.UTF_8)))
                    .timeout(Duration.ofSeconds(5)).header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
            if (r.statusCode() == 204 || r.statusCode() == 200) {
                return done(logger, lv, "HTTP");
            }
            httpError = "HTTP " + r.statusCode();
        } catch (IOException e) {
            httpError = "không kết nối được";
        }
        if (pid == null) {
            throw new IllegalStateException(unavailable(def, httpError));
        }
        withJmx(pid, def, (s, n) -> s.invoke(n, "configureLogLevel", new Object[] {logger, lv},
                new String[] {String.class.getName(), String.class.getName()}));
        return done(logger, lv, "JMX");
    }

    private static String done(String logger, String level, String via) {
        return (level == null ? "Đã bỏ mức riêng của " + logger : "Đã đặt " + logger + " = " + level) + " (qua " + via
                + "). Mức này mất khi service khởi động lại.";
    }

    private static String unavailable(ServiceDef def, String httpError) {
        return "Không đổi được mức log của " + def.name() + ": endpoint /actuator/loggers không dùng được (" + httpError
                + "). Cách 1: chạy service từ code bằng Bootdeck (Bootdeck tự bật qua JMX, không sửa dự án). Cách 2: thêm "
                + "\"loggers\" vào management.endpoints.web.exposure.include và cho phép truy cập nó.";
    }

    static String baseUrl(ServiceDef def) {
        JavaProject p = def.project();
        int port = def.port().orElseThrow(() -> new IllegalStateException(def.name() + " không có cổng HTTP"));
        String context = "";
        String basePath = "/actuator";
        String mport = null;
        if (p != null) {
            mport = p.config("management.server.port");
            String ctx = p.config("server.servlet.context-path");
            context = ctx == null || ctx.equals("/") ? "" : "/" + ctx.replaceAll("^/+|/+$", "");
            String bp = p.config("management.endpoints.web.base-path");
            if (bp != null) {
                basePath = bp.equals("/") ? "" : "/" + bp.replaceAll("^/+|/+$", "");
            }
        }
        if (mport != null && mport.matches("\\d+")) {
            return "http://127.0.0.1:" + mport + basePath + "/loggers";
        }
        return "http://127.0.0.1:" + port + context + basePath + "/loggers";
    }

    private static Map<String, Object> describe(String via, Map<?, ?> m) {
        List<Map<String, Object>> loggers = new ArrayList<>();
        if (m.get("loggers") instanceof Map<?, ?> all) {
            for (Map.Entry<?, ?> e : all.entrySet()) {
                Map<String, Object> l = new LinkedHashMap<>();
                l.put("name", String.valueOf(e.getKey()));
                Object configured = null;
                Object effective = null;
                if (e.getValue() instanceof Map<?, ?> v) {
                    configured = v.get("configuredLevel");
                    effective = v.get("effectiveLevel");
                }
                l.put("configured", configured == null ? null : configured.toString());
                l.put("effective", effective == null ? null : effective.toString());
                loggers.add(l);
            }
        }
        loggers.sort(Comparator.comparing((Map<String, Object> l) -> l.get("configured") == null)
                .thenComparing(l -> !"ROOT".equals(l.get("name")))
                .thenComparing(l -> (String) l.get("name")));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("via", via);
        out.put("levels", LEVELS);
        out.put("loggers", loggers);
        return out;
    }

    @FunctionalInterface
    private interface JmxCall {
        Object apply(MBeanServerConnection s, ObjectName n) throws Exception;
    }

    private Object withJmx(long pid, ServiceDef def, JmxCall call) throws Exception {
        for (int attempt = 0; attempt < 2; attempt++) {
            JMXConnector c = jmx.get(pid);
            try {
                if (c == null) {
                    c = connect(pid);
                    jmx.put(pid, c);
                }
                MBeanServerConnection s = c.getMBeanServerConnection();
                Set<ObjectName> names = s.queryNames(new ObjectName(MBEAN), null);
                if (names.isEmpty()) {
                    throw new IllegalStateException(def.name() + " (PID " + pid + ") không có MBean Loggers của Spring Boot: "
                            + "cần spring.jmx.enabled=true và \"loggers\" trong management.endpoints.jmx.exposure.include. "
                            + "Chạy service từ code bằng Bootdeck thì hai thuộc tính này được bật sẵn.");
                }
                return call.apply(s, names.iterator().next());
            } catch (IOException e) {
                // Kết nối cũ đã chết (service khởi động lại): bỏ và thử lại một lần
                jmx.remove(pid);
                closeQuietly(c);
                if (attempt == 1) {
                    throw new IllegalStateException("Không nối JMX được tới PID " + pid + ": " + e.getMessage());
                }
            }
        }
        throw new IllegalStateException("Không nối JMX được tới PID " + pid);
    }

    private static JMXConnector connect(long pid) throws IOException {
        String address;
        try {
            VirtualMachine vm = VirtualMachine.attach(Long.toString(pid));
            try {
                address = vm.startLocalManagementAgent();
            } finally {
                vm.detach();
            }
        } catch (com.sun.tools.attach.AttachNotSupportedException e) {
            throw new IOException("tiến trình không cho phép attach (" + e.getMessage() + ")");
        }
        return JMXConnectorFactory.connect(new JMXServiceURL(address));
    }

    private static void closeQuietly(JMXConnector c) {
        if (c != null) {
            try {
                c.close();
            } catch (IOException e) {
                // bỏ qua
            }
        }
    }

    @Override
    public void close() {
        jmx.values().forEach(LoggerControl::closeQuietly);
        jmx.clear();
    }
}
