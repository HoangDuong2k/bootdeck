package dev.bootdeck.app;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.bootdeck.core.check.Doctor;
import dev.bootdeck.core.check.DoctorReport;
import dev.bootdeck.core.logs.ErrorTracker;
import dev.bootdeck.core.logs.LogHub;
import dev.bootdeck.core.logs.LogLine;
import dev.bootdeck.core.logs.LogStore;
import dev.bootdeck.core.services.ServiceDef;
import dev.bootdeck.core.machine.LocalMachine;
import dev.bootdeck.core.model.Finding;
import dev.bootdeck.core.services.RunMode;
import dev.bootdeck.core.util.Json;
import dev.bootdeck.core.workspace.WorkspaceScanner;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Máy chủ giao diện: chỉ nghe ở 127.0.0.1, dùng máy chủ HTTP có sẵn trong JDK chạy trên virtual thread.
 *
 * <p>Bảo vệ: kiểm tra header Host (chống DNS rebinding), cookie phiên lấy từ đường dẫn có mã bí mật in trong terminal,
 * và yêu cầu POST phải có header riêng (trang web khác không gửi được nếu không qua preflight CORS, mà máy chủ không
 * trả lời preflight).
 */
public final class AppServer implements AutoCloseable {

    private static final String COOKIE = "bootdeck";
    private static final Map<String, String> TYPES = Map.of("html", "text/html; charset=utf-8", "js",
            "text/javascript; charset=utf-8", "css", "text/css; charset=utf-8", "svg", "image/svg+xml");

    private final Path root;
    private final int port;
    private final String token;
    private final HttpServer server;
    private final LogHub hub = new LogHub(20_000);
    private final ErrorTracker errors = new ErrorTracker();
    private final Settings settings = Settings.load();
    private final LogStore store;
    private final Supervisor supervisor;
    private final java.net.http.HttpClient http = java.net.http.HttpClient.newBuilder()
            .connectTimeout(java.time.Duration.ofSeconds(1)).executor(Thread.ofVirtual()::start).build();
    private final LoggerControl loggers = new LoggerControl(http);
    private final KafkaInspector kafka = new KafkaInspector();
    private final MigrationInspector migrations = new MigrationInspector();
    private final ReentrantLock doctorLock = new ReentrantLock();
    private final LocalMachine doctorMachine = new LocalMachine(true);
    private volatile DoctorReport lastReport;

    private AppServer(Path root, int port) throws IOException {
        this.root = root;
        byte[] b = new byte[24];
        new SecureRandom().nextBytes(b);
        this.token = Base64.getUrlEncoder().withoutPadding().encodeToString(b);
        this.store = openStore(root);
        java.util.Map<String, java.time.Instant> resume = restoreLogs();
        hub.addListener(errors);
        if (store != null) {
            hub.addListener(store);
        }
        this.supervisor = new Supervisor(root, hub, new Notifier(settings::notifications));
        supervisor.resumeLogsFrom(resume);
        this.server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), port), 64);
        this.port = server.getAddress().getPort();
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/", this::handle);
    }

    private LogStore openStore(Path root) {
        try {
            LogStore s = new LogStore(Settings.workspaceDir(root).resolve("logs"));
            s.setEnabled(settings.persistLogs());
            return s;
        } catch (IOException e) {
            return null; // không ghi được thư mục dữ liệu: vẫn chạy, chỉ không lưu log
        }
    }

    /** Nạp lại log của phiên trước; trả về thời điểm dòng cuối của mỗi service để theo dõi container tiếp từ đó. */
    private java.util.Map<String, java.time.Instant> restoreLogs() {
        java.util.Map<String, java.time.Instant> last = new java.util.HashMap<>();
        if (store == null || !store.enabled()) {
            return last;
        }
        List<LogLine> restored = hub.restore(store.recent(10_000));
        for (LogLine l : restored) {
            errors.accept(l);
            last.put(l.service(), java.time.Instant.ofEpochMilli(l.time() + 1));
        }
        if (!restored.isEmpty()) {
            hub.append("bootdeck", "bootdeck", "── Các dòng trên là log của phiên trước (" + restored.size() + " dòng, lưu ở "
                    + store.dir() + ") ──");
        }
        return last;
    }

    public static AppServer start(Path root, int port) throws IOException {
        AppServer s = new AppServer(root, port);
        s.server.start();
        s.hub.append("bootdeck", "bootdeck", "Bootdeck đang chạy cho " + root);
        return s;
    }

    /** Đường dẫn mở giao diện lần đầu, chứa mã bí mật. */
    public String url() {
        return "http://127.0.0.1:" + port + "/?t=" + token;
    }

    public int port() {
        return port;
    }

    @Override
    public void close() {
        server.stop(0);
        supervisor.close();
        loggers.close();
        if (store != null) {
            store.close();
        }
    }

    // ---- định tuyến ----

    private void handle(HttpExchange ex) throws IOException {
        // Không dùng try-with-resources: nó đóng exchange trước khi khối catch kịp gửi phản hồi lỗi
        try {
            serve(ex);
        } catch (IllegalArgumentException | IllegalStateException e) {
            json(ex, 400, Map.of("error", String.valueOf(e.getMessage())));
        } catch (IOException e) {
            // trình duyệt đã ngắt kết nối
        } catch (Exception e) {
            json(ex, 500, Map.of("error", e.getClass().getSimpleName() + ": " + e.getMessage()));
        } finally {
            ex.close();
        }
    }

    private void serve(HttpExchange ex) throws Exception {
        {
            if (!hostAllowed(ex.getRequestHeaders())) {
                send(ex, 403, "text/plain; charset=utf-8", "Host không hợp lệ");
                return;
            }
            String path = ex.getRequestURI().getPath();
            String method = ex.getRequestMethod();
            Map<String, String> q = query(ex.getRequestURI().getRawQuery());

            if (path.equals("/") && q.containsKey("t")) {
                if (!constantEquals(q.get("t"), token)) {
                    send(ex, 403, "text/plain; charset=utf-8", "Mã không đúng. Dùng đường dẫn in trong terminal.");
                    return;
                }
                ex.getResponseHeaders().add("Set-Cookie", COOKIE + "=" + token + "; Path=/; HttpOnly; SameSite=Strict");
                ex.getResponseHeaders().add("Location", "/");
                ex.sendResponseHeaders(302, -1);
                return;
            }
            if (!path.startsWith("/api/")) {
                staticFile(ex, path);
                return;
            }
            if (!authorized(ex.getRequestHeaders())) {
                json(ex, 401, Map.of("error", "Chưa đăng nhập. Mở lại đường dẫn in trong terminal."));
                return;
            }
            if (method.equals("POST") && !"1".equals(ex.getRequestHeaders().getFirst("X-Bootdeck"))) {
                json(ex, 403, Map.of("error", "Thiếu header X-Bootdeck"));
                return;
            }
            route(ex, method, path, q);
        }
    }

    private void route(HttpExchange ex, String method, String path, Map<String, String> q) throws Exception {
        switch (method + " " + path) {
            case "GET /api/info" -> {
                List<ServiceDef> all = supervisor.catalog().all();
                json(ex, 200, Map.of("root", root.toString(),
                        "version", String.valueOf(AppServer.class.getPackage().getImplementationVersion()),
                        "kafka", KafkaInspector.broker(all).isPresent(),
                        "migrations", all.stream().anyMatch(d -> d.project() != null && MigrationInspector.relevant(d.project()))));
            }
            case "GET /api/doctor" -> json(ex, 200, doctor().toMap());
            case "POST /api/fix" -> json(ex, 200, fix(q.get("id")));
            case "GET /api/services" -> {
                if (q.containsKey("rescan")) {
                    supervisor.reload();
                }
                json(ex, 200, supervisor.servicesJson());
            }
            case "POST /api/services/mode" -> json(ex, 202, Map.of("message",
                    supervisor.setMode(required(q, "name"), RunMode.valueOf(required(q, "mode").toUpperCase(Locale.ROOT)))));
            case "POST /api/presets/apply" -> json(ex, 202, Map.of("message", supervisor.applyPreset(required(q, "id"))));
            case "GET /api/logs" -> {
                long after = Long.parseLong(q.getOrDefault("after", "0"));
                List<LogLine> lines = hub.since(after, 5000);
                json(ex, 200, Map.of("lines", lines.stream().map(LogLine::toMap).toList(), "last", hub.lastSeq()));
            }
            case "GET /api/logs/stream" -> logStream(ex, Long.parseLong(q.getOrDefault("after", "0")));
            case "GET /api/logs/export" -> exportLogs(ex, q);
            case "GET /api/errors" -> json(ex, 200, Map.of("groups", errors.snapshot()));
            case "POST /api/errors/clear" -> {
                errors.clear();
                json(ex, 200, Map.of("message", "Đã xoá thống kê lỗi"));
            }
            case "GET /api/settings" -> json(ex, 200, settingsJson());
            case "POST /api/settings" -> {
                settings.update(bool(q.get("notifications")), bool(q.get("persistLogs")));
                if (store != null) {
                    store.setEnabled(settings.persistLogs());
                }
                if ("1".equals(q.get("test"))) {
                    new Notifier(() -> true).send("Bootdeck", "Thông báo đang hoạt động.");
                }
                json(ex, 200, settingsJson());
            }
            case "GET /api/loggers" -> {
                ServiceDef def = service(q);
                json(ex, 200, loggers.list(def, supervisor.javaPid(def).orElse(null)));
            }
            case "POST /api/loggers" -> {
                ServiceDef def = service(q);
                String msg = loggers.set(def, supervisor.javaPid(def).orElse(null), required(q, "logger"), q.get("level"));
                hub.append("bootdeck", "bootdeck", def.name() + ": " + msg);
                json(ex, 200, Map.of("message", msg));
            }
            case "GET /api/kafka" -> json(ex, 200, kafkaOverview());
            case "GET /api/kafka/messages" -> {
                KafkaTarget k = kafkaTarget();
                int limit = Math.clamp(Integer.parseInt(q.getOrDefault("limit", "30")), 1, 200);
                json(ex, 200, Map.of("messages", kafka.messages(k.docker(), k.container(), k.def(), required(q, "topic"), limit)));
            }
            case "GET /api/migrations" -> json(ex, 200, migrationsJson());
            default -> json(ex, 404, Map.of("error", "Không có " + method + " " + path));
        }
    }

    // ---- cài đặt, log, Kafka, migration ----

    private Map<String, Object> settingsJson() {
        Map<String, Object> m = new LinkedHashMap<>(settings.toMap());
        m.put("logDir", store == null ? null : store.dir().toString());
        return m;
    }

    private static Boolean bool(String v) {
        return v == null ? null : Boolean.valueOf(v);
    }

    private ServiceDef service(Map<String, String> q) {
        String name = required(q, "service");
        return supervisor.catalog().get(name).orElseThrow(() -> new IllegalArgumentException("Không có service " + name));
    }

    private void exportLogs(HttpExchange ex, Map<String, String> q) throws IOException {
        java.util.Set<String> services = q.getOrDefault("services", "").isBlank() ? java.util.Set.of()
                : java.util.Set.of(q.get("services").split(","));
        LogStore.Filter filter = new LogStore.Filter(services, q.get("level"), q.get("text"), q.get("trace"),
                Long.parseLong(q.getOrDefault("from", "0")), Long.parseLong(q.getOrDefault("to", "0")));
        String name = "bootdeck-" + root.getFileName() + "-" + java.time.LocalDateTime.now()
                .format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")) + ".log";
        ex.getResponseHeaders().add("Content-Type", "text/plain; charset=utf-8");
        ex.getResponseHeaders().add("Content-Disposition", "attachment; filename=\"" + name.replaceAll("[^\\w.-]", "_") + "\"");
        ex.getResponseHeaders().add("Cache-Control", "no-store");
        ex.sendResponseHeaders(200, 0);
        try (java.io.Writer w = new java.io.OutputStreamWriter(ex.getResponseBody(), StandardCharsets.UTF_8)) {
            if (store != null && store.enabled()) {
                store.export(filter, w);
            } else {
                for (LogLine l : hub.since(0, Integer.MAX_VALUE)) {
                    if (filter.matches(l)) {
                        w.write(LogStore.format(l));
                        w.write('\n');
                    }
                }
            }
        }
    }

    private record KafkaTarget(Path docker, String container, ServiceDef def) {
    }

    private KafkaTarget kafkaTarget() {
        ServiceDef def = KafkaInspector.broker(supervisor.catalog().all())
                .orElseThrow(() -> new IllegalStateException("Workspace không có Kafka trong docker-compose"));
        String container = supervisor.runningContainer(def)
                .orElseThrow(() -> new IllegalStateException("Kafka (" + def.name() + ") chưa chạy. Bật nó ở tab Services."));
        return new KafkaTarget(supervisor.dockerCli(), container, def);
    }

    private Map<String, Object> kafkaOverview() {
        Map<String, Object> m = new LinkedHashMap<>();
        var broker = KafkaInspector.broker(supervisor.catalog().all());
        m.put("present", broker.isPresent());
        if (broker.isEmpty()) {
            return m;
        }
        m.put("service", broker.get().name());
        var container = supervisor.runningContainer(broker.get());
        m.put("running", container.isPresent());
        if (container.isPresent()) {
            m.putAll(kafka.overview(supervisor.dockerCli(), container.get(), broker.get()));
        }
        return m;
    }

    private Map<String, Object> migrationsJson() {
        List<ServiceDef> all = supervisor.catalog().all();
        List<ServiceDef> relevant = all.stream().filter(d -> d.project() != null && MigrationInspector.relevant(d.project())).toList();
        Map<String, Object> m = new LinkedHashMap<>();
        if (relevant.isEmpty()) {
            m.put("projects", List.of());
            return m;
        }
        var snapshot = supervisor.snapshot(false);
        Path docker = snapshot.dockerRunning() ? supervisor.dockerCli() : null;
        String project = supervisor.composeProject();
        List<java.util.concurrent.CompletableFuture<Map<String, Object>>> futures = relevant.stream()
                .map(d -> java.util.concurrent.CompletableFuture.supplyAsync(() -> docker == null
                        ? Map.<String, Object>of("project", d.project().name(), "status", "off",
                        "message", "Docker Engine chưa chạy.")
                        : migrations.inspect(d, all, snapshot.containers(), project, docker), Thread.ofVirtual()::start))
                .toList();
        m.put("projects", futures.stream().map(java.util.concurrent.CompletableFuture::join).toList());
        return m;
    }

    // ---- Doctor ----

    private DoctorReport doctor() throws IOException {
        doctorLock.lock();
        try {
            doctorMachine.refresh();
            DoctorReport r = Doctor.standard().run(new WorkspaceScanner().scan(root), doctorMachine);
            lastReport = r;
            return r;
        } finally {
            doctorLock.unlock();
        }
    }

    private Map<String, Object> fix(String id) throws IOException {
        if (id == null) {
            throw new IllegalArgumentException("Thiếu id");
        }
        // Luôn quét lại để chắc phát hiện còn đó và hành động là của chính máy chủ tạo ra
        Finding f = doctor().find(id).orElseThrow(() -> new IllegalStateException("Phát hiện này không còn nữa, hãy quét lại"));
        if (f.fix() == null || f.fix().action() == null) {
            throw new IllegalStateException("Phát hiện này chỉ có hướng dẫn sửa tay");
        }
        FixExecutor.Result r = new FixExecutor(root, doctorMachine).execute(f.fix().action());
        hub.append("bootdeck", "bootdeck", (r.ok() ? "Đã sửa " : "Sửa thất bại ") + id + ": " + r.message());
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ok", r.ok());
        m.put("message", r.message());
        return m;
    }

    // ---- log trực tiếp (Server-Sent Events) ----

    private void logStream(HttpExchange ex, long after) throws IOException {
        ex.getResponseHeaders().add("Content-Type", "text/event-stream; charset=utf-8");
        ex.getResponseHeaders().add("Cache-Control", "no-store");
        ex.sendResponseHeaders(200, 0);
        OutputStream out = ex.getResponseBody();
        long seq = after;
        long lastPing = System.currentTimeMillis();
        try {
            while (true) {
                List<LogLine> lines = hub.since(seq, 2000);
                if (!lines.isEmpty()) {
                    seq = lines.getLast().seq();
                    String payload = "data: " + Json.write(lines.stream().map(LogLine::toMap).toList()) + "\n\n";
                    out.write(payload.getBytes(StandardCharsets.UTF_8));
                    out.flush();
                } else if (System.currentTimeMillis() - lastPing > 15_000) {
                    out.write(": ping\n\n".getBytes(StandardCharsets.UTF_8));
                    out.flush();
                    lastPing = System.currentTimeMillis();
                }
                // Gom dòng trong 200 ms để giảm số lần ghi khi log dồn dập
                hub.await(seq, 15_000);
                Thread.sleep(200);
            }
        } catch (IOException | InterruptedException e) {
            // trình duyệt đóng kết nối
        }
    }

    // ---- tiện ích ----

    private boolean hostAllowed(Headers h) {
        String host = h.getFirst("Host");
        return host != null && (host.equals("127.0.0.1:" + port) || host.equals("localhost:" + port));
    }

    private boolean authorized(Headers h) {
        List<String> cookies = h.get("Cookie");
        if (cookies == null) {
            return false;
        }
        for (String header : cookies) {
            for (String part : header.split(";")) {
                String p = part.strip();
                if (p.startsWith(COOKIE + "=") && constantEquals(p.substring(COOKIE.length() + 1), token)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean constantEquals(String a, String b) {
        return MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }

    private void staticFile(HttpExchange ex, String path) throws IOException {
        String name = path.equals("/") ? "index.html" : path.substring(1);
        if (name.contains("..") || name.contains("/") || name.contains("\\")) {
            send(ex, 404, "text/plain; charset=utf-8", "Không có");
            return;
        }
        try (InputStream in = AppServer.class.getResourceAsStream("/ui/" + name)) {
            if (in == null) {
                send(ex, 404, "text/plain; charset=utf-8", "Không có");
                return;
            }
            byte[] body = in.readAllBytes();
            String ext = name.substring(name.lastIndexOf('.') + 1);
            ex.getResponseHeaders().add("Content-Type", TYPES.getOrDefault(ext, "application/octet-stream"));
            ex.getResponseHeaders().add("Cache-Control", "no-cache");
            ex.getResponseHeaders().add("X-Content-Type-Options", "nosniff");
            ex.getResponseHeaders().add("Content-Security-Policy",
                    "default-src 'self'; style-src 'self'; script-src 'self'; connect-src 'self'; frame-ancestors 'none'");
            ex.sendResponseHeaders(200, body.length);
            ex.getResponseBody().write(body);
        }
    }

    private static void json(HttpExchange ex, int status, Object body) throws IOException {
        send(ex, status, "application/json; charset=utf-8", Json.write(body));
    }

    private static void send(HttpExchange ex, int status, String type, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", type);
        ex.getResponseHeaders().add("Cache-Control", "no-store");
        ex.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
        if (bytes.length > 0) {
            ex.getResponseBody().write(bytes);
        }
    }

    private static Map<String, String> query(String raw) {
        Map<String, String> m = new HashMap<>();
        if (raw == null || raw.isEmpty()) {
            return m;
        }
        for (String pair : raw.split("&")) {
            int eq = pair.indexOf('=');
            String k = URLDecoder.decode(eq < 0 ? pair : pair.substring(0, eq), StandardCharsets.UTF_8);
            String v = eq < 0 ? "" : URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8);
            m.put(k, v);
        }
        return m;
    }

    private static String required(Map<String, String> q, String name) {
        String v = q.get(name);
        if (v == null || v.isBlank()) {
            throw new IllegalArgumentException("Thiếu tham số " + name);
        }
        return v;
    }
}
