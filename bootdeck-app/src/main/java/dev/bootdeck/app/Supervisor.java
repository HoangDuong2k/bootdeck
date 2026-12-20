package dev.bootdeck.app;

import dev.bootdeck.core.logs.LogHub;
import dev.bootdeck.core.machine.LocalMachine;
import dev.bootdeck.core.machine.Machine;
import dev.bootdeck.core.services.DependencyAnalyzer;
import dev.bootdeck.core.services.RunMode;
import dev.bootdeck.core.services.ServiceCatalog;
import dev.bootdeck.core.services.ServiceDef;
import dev.bootdeck.core.services.ServiceLinks;
import dev.bootdeck.core.workspace.BuildTool;
import dev.bootdeck.core.workspace.ComposeFile;
import dev.bootdeck.core.workspace.JavaProject;
import dev.bootdeck.core.workspace.WorkspaceScanner;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Điều phối service: đọc trạng thái (container, tiến trình mvnw, cổng), đổi chế độ chạy image ↔ code, áp preset và
 * gom log. Trạng thái được đo khi giao diện hỏi và nhớ 1,5 giây. Khi có service đang chạy, một luồng nền đo lại mỗi
 * {@link #MONITOR} để gửi thông báo khi service sẵn sàng, hỏng hoặc dừng bất ngờ.
 */
final class Supervisor implements AutoCloseable {

    private static final Duration CACHE = Duration.ofMillis(1500);
    private static final Duration COMPOSE_TIMEOUT = Duration.ofMinutes(15);
    private static final DateTimeFormatter HM = DateTimeFormatter.ofPattern("HH:mm:ss");
    private static final Executor VIRTUAL = Thread.ofVirtual()::start;
    private static final Duration MONITOR = Duration.ofSeconds(10);

    private final Path root;
    private final LogHub hub;
    private final LocalMachine machine = new LocalMachine(true);
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofMillis(600)).executor(VIRTUAL).build();
    private final Map<String, CodeRun> code = new ConcurrentHashMap<>();
    private final Map<String, Process> followers = new ConcurrentHashMap<>();
    private final Map<String, Instant> followedUntil = new ConcurrentHashMap<>();
    private final Map<String, String> pending = new ConcurrentHashMap<>();
    private final Map<String, String> errors = new ConcurrentHashMap<>();
    private final ReentrantLock snapshotLock = new ReentrantLock();
    private final ReentrantLock actionLock = new ReentrantLock();
    private final Notifier notifier;
    /** Service vừa được bật từ code, chờ lần đầu báo UP để thông báo "đã sẵn sàng". */
    private final Set<String> awaitingReady = ConcurrentHashMap.newKeySet();
    /** Service đã được báo hỏng, để báo lại khi khoẻ. */
    private final Set<String> reportedDown = ConcurrentHashMap.newKeySet();
    /** Thời điểm dòng log cuối của mỗi service ở phiên trước, để theo dõi container tiếp từ đó (không lặp dòng). */
    private final Map<String, Instant> restoredUntil = new ConcurrentHashMap<>();
    private final Thread monitor;

    private volatile ServiceCatalog catalog;
    private volatile Snapshot cached;

    /** Một tiến trình chạy từ code; {@code stopRequested} phân biệt tự tắt với bị lỗi thoát. */
    record CodeRun(Process process, Instant started, AtomicBoolean stopRequested) {
    }

    record ServiceState(ServiceDef def, RunMode mode, String health, String detail) {
        Map<String, Object> toMap(String pending, String error) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("name", def.name());
            m.put("infra", def.infra());
            m.put("canImage", def.canImage());
            m.put("canCode", def.canCode());
            m.put("mode", mode.name());
            m.put("health", health);
            m.put("port", def.port().orElse(null));
            m.put("detail", detail);
            m.put("profile", def.springProfile().orElse(null));
            m.put("image", def.service() == null ? null : def.service().image());
            m.put("pending", pending);
            m.put("error", error);
            m.put("links", ServiceLinks.of(def).stream().map(ServiceLinks.Link::toMap).toList());
            m.put("loggers", def.project() != null && def.project().actuator() && mode != RunMode.OFF);
            return m;
        }
    }

    record Snapshot(List<ServiceState> services, Map<String, RunMode> modes, List<DependencyAnalyzer.Warning> warnings,
                    boolean dockerRunning, Instant at, Map<Integer, Long> listening,
                    List<Machine.DockerContainer> containers) {
        Optional<ServiceState> state(String name) {
            return services.stream().filter(s -> s.def().name().equals(name)).findFirst();
        }
    }

    Supervisor(Path root, LogHub hub, Notifier notifier) throws IOException {
        this.root = root;
        this.hub = hub;
        this.notifier = notifier;
        reload();
        monitor = Thread.ofVirtual().name("bootdeck-monitor").start(this::monitorLoop);
    }

    /** Đo lại định kỳ khi có service đang chạy; việc phát hiện thay đổi nằm trong {@link #measure()}. */
    private void monitorLoop() {
        while (!Thread.currentThread().isInterrupted()) {
            try {
                Thread.sleep(MONITOR.toMillis());
            } catch (InterruptedException e) {
                return;
            }
            Snapshot s = cached;
            boolean anything = !code.isEmpty() || s == null || s.modes().values().stream().anyMatch(m -> m != RunMode.OFF);
            if (anything) {
                try {
                    snapshot(false);
                } catch (RuntimeException e) {
                    // đo lỗi: lần sau thử lại
                }
            }
        }
    }

    /** Theo dõi log container tiếp từ thời điểm này (log của phiên trước đã được nạp lại từ đĩa). */
    void resumeLogsFrom(Map<String, Instant> lastByService) {
        restoredUntil.putAll(lastByService);
    }

    Path dockerCli() {
        return machine.docker().cli().orElseThrow(() -> new IllegalStateException("Chưa cài Docker"));
    }

    /** PID tiến trình Java đang giữ cổng của service (chạy từ code hoặc từ IDE). */
    Optional<Long> javaPid(ServiceDef def) {
        Snapshot s = snapshot(false);
        RunMode mode = s.modes().getOrDefault(def.name(), RunMode.OFF);
        if ((mode != RunMode.CODE && mode != RunMode.EXTERNAL) || def.port().isEmpty()) {
            return Optional.empty();
        }
        return Optional.ofNullable(s.listening().get(def.port().get())).filter(this::isJava);
    }

    /** Tên container đang chạy của service, nếu có. */
    Optional<String> runningContainer(ServiceDef def) {
        String project = catalog.compose().map(ComposeFile::projectName).orElse("");
        return snapshot(false).containers().stream().filter(c -> c.running() && c.composeProject().equals(project)
                && c.composeService().equals(def.name())).map(Machine.DockerContainer::name).findFirst();
    }

    String composeProject() {
        return catalog.compose().map(ComposeFile::projectName).orElse("");
    }

    void reload() throws IOException {
        catalog = ServiceCatalog.of(new WorkspaceScanner().scan(root));
        cached = null;
    }

    ServiceCatalog catalog() {
        return catalog;
    }

    // ---- trạng thái ----

    Snapshot snapshot(boolean force) {
        Snapshot s = cached;
        if (!force && s != null && Duration.between(s.at(), Instant.now()).compareTo(CACHE) < 0) {
            return s;
        }
        snapshotLock.lock();
        try {
            s = cached;
            if (!force && s != null && Duration.between(s.at(), Instant.now()).compareTo(CACHE) < 0) {
                return s;
            }
            s = measure();
            cached = s;
            return s;
        } finally {
            snapshotLock.unlock();
        }
    }

    private Snapshot measure() {
        machine.refresh();
        ServiceCatalog cat = catalog;
        var dockerF = CompletableFuture.supplyAsync(machine::docker, VIRTUAL);
        var listeningF = CompletableFuture.supplyAsync(machine::listeningPorts, VIRTUAL);
        boolean dockerRunning = dockerF.join().running();
        List<Machine.DockerContainer> containers = dockerRunning ? machine.containers() : List.of();
        Map<Integer, Long> listening = listeningF.join();
        String project = cat.compose().map(ComposeFile::projectName).orElse("");

        Map<String, RunMode> modes = new LinkedHashMap<>();
        Map<String, String> details = new LinkedHashMap<>();
        Map<String, String> containerHealth = new LinkedHashMap<>();
        for (ServiceDef def : cat.all()) {
            Optional<Machine.DockerContainer> container = containers.stream()
                    .filter(c -> c.composeProject().equals(project) && c.composeService().equals(def.name()))
                    .sorted((a, b) -> Boolean.compare(b.running(), a.running())).findFirst();
            CodeRun run = code.get(def.name());
            if (run != null && run.process().isAlive()) {
                modes.put(def.name(), RunMode.CODE);
                details.put(def.name(), "PID " + run.process().pid() + " · chạy từ "
                        + LocalTime.ofInstant(run.started(), ZoneId.systemDefault()).format(HM));
            } else if (container.isPresent() && container.get().running()) {
                modes.put(def.name(), RunMode.IMAGE);
                details.put(def.name(), container.get().name() + " · " + container.get().status());
                containerHealth.put(def.name(), healthFromStatus(container.get().status()));
            } else if (def.canCode() && def.port().isPresent() && listening.containsKey(def.port().get())
                    && isJava(listening.get(def.port().get()))) {
                long pid = listening.get(def.port().get());
                modes.put(def.name(), RunMode.EXTERNAL);
                details.put(def.name(), "Đang chạy ngoài Bootdeck (PID " + pid + ", có thể từ IntelliJ)");
            } else {
                modes.put(def.name(), RunMode.OFF);
                details.put(def.name(), container.map(c -> c.name() + " · " + c.status()).orElse(""));
            }
        }

        // Kiểm tra sức khoẻ song song: Actuator cho ứng dụng, healthcheck của Docker cho hạ tầng
        Map<String, CompletableFuture<String>> health = new LinkedHashMap<>();
        for (ServiceDef def : cat.all()) {
            RunMode mode = modes.get(def.name());
            if (mode == RunMode.OFF) {
                health.put(def.name(), CompletableFuture.completedFuture(""));
            } else if (!def.infra() && def.actuator() && def.port().isPresent()) {
                health.put(def.name(), CompletableFuture.supplyAsync(() -> actuatorHealth(def, mode), VIRTUAL));
            } else {
                health.put(def.name(), CompletableFuture.completedFuture(containerHealth.getOrDefault(def.name(), "RUNNING")));
            }
        }
        List<ServiceState> states = new ArrayList<>();
        for (ServiceDef def : cat.all()) {
            states.add(new ServiceState(def, modes.get(def.name()), health.get(def.name()).join(), details.get(def.name())));
        }
        if (dockerRunning) {
            followContainers(containers, project);
        }
        Snapshot next = new Snapshot(List.copyOf(states), Map.copyOf(modes), DependencyAnalyzer.analyze(cat, modes),
                dockerRunning, Instant.now(), Map.copyOf(listening), List.copyOf(containers));
        detectChanges(cached, next);
        return next;
    }

    /** So hai lần đo liên tiếp và gửi thông báo khi service sẵn sàng, hỏng, khoẻ lại hoặc dừng bất ngờ. */
    private void detectChanges(Snapshot prev, Snapshot next) {
        for (ServiceState now : next.services()) {
            String name = now.def().name();
            if (now.mode() == RunMode.OFF) {
                awaitingReady.remove(name);
                reportedDown.remove(name);
            }
            if ("UP".equals(now.health()) && awaitingReady.remove(name)) {
                notifier.notify(name + ":ready", name + " đã sẵn sàng", "Chạy từ code"
                        + now.def().port().map(p -> ", cổng " + p).orElse("") + ".");
            }
            if (prev == null || pending.containsKey(name)) {
                continue;
            }
            ServiceState before = prev.state(name).orElse(null);
            if (before == null) {
                continue;
            }
            if ("DOWN".equals(now.health()) && "UP".equals(before.health())) {
                reportedDown.add(name);
                notifier.notify(name + ":down", name + " không khoẻ", "Health check báo lỗi. Xem tab Logs của Bootdeck.");
            } else if ("UP".equals(now.health()) && reportedDown.remove(name)) {
                notifier.notify(name + ":up", name + " đã hoạt động lại", "Health check báo UP.");
            }
            if (before.mode() == RunMode.IMAGE && now.mode() == RunMode.OFF) {
                notifier.notify(name + ":stopped", name + " đã dừng", "Container dừng ngoài ý muốn: " + now.detail());
            }
        }
    }

    private boolean isJava(long pid) {
        return machine.processName(pid).map(n -> n.toLowerCase().startsWith("java")).orElse(false);
    }

    private static String healthFromStatus(String status) {
        if (status.contains("(healthy)")) {
            return "UP";
        }
        if (status.contains("(unhealthy)")) {
            return "DOWN";
        }
        if (status.contains("health: starting")) {
            return "STARTING";
        }
        return "RUNNING";
    }

    private String actuatorHealth(ServiceDef def, RunMode mode) {
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + def.port().get() + "/actuator/health"))
                    .timeout(Duration.ofMillis(1200)).GET().build();
            HttpResponse<String> r = http.send(req, HttpResponse.BodyHandlers.ofString());
            if (r.body().contains("\"UP\"")) {
                return "UP";
            }
            return r.statusCode() == 404 ? "RUNNING" : "DOWN";
        } catch (IOException e) {
            CodeRun run = code.get(def.name());
            boolean young = run != null && Duration.between(run.started(), Instant.now()).toMinutes() < 5;
            return mode == RunMode.CODE && young ? "STARTING" : "DOWN";
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "";
        }
    }

    Map<String, Object> servicesJson() {
        Snapshot s = snapshot(false);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("dockerRunning", s.dockerRunning());
        m.put("compose", catalog.compose().map(c -> catalog.workspace().rel(c.file())).orElse(null));
        m.put("services", s.services().stream().map(st -> st.toMap(pending.get(st.def().name()), errors.get(st.def().name()))).toList());
        m.put("presets", catalog.presets().stream().map(p -> {
            Map<String, Object> pm = new LinkedHashMap<>();
            pm.put("id", p.id());
            pm.put("label", p.label());
            pm.put("active", matches(p, s.modes()));
            return pm;
        }).toList());
        m.put("warnings", s.warnings().stream().map(DependencyAnalyzer.Warning::toMap).toList());
        m.put("busy", !pending.isEmpty());
        return m;
    }

    private boolean matches(ServiceCatalog.Preset p, Map<String, RunMode> modes) {
        for (ServiceDef def : catalog.all()) {
            RunMode want = p.modes().getOrDefault(def.name(), RunMode.OFF);
            RunMode have = modes.getOrDefault(def.name(), RunMode.OFF);
            if (want != have && !(want == RunMode.CODE && have == RunMode.EXTERNAL)) {
                return false;
            }
        }
        return true;
    }

    // ---- hành động ----

    /** Đổi chế độ một service; chạy nền, trả lời ngay. */
    String setMode(String name, RunMode target) {
        ServiceDef def = catalog.get(name).orElseThrow(() -> new IllegalArgumentException("Không có service " + name));
        if (target == RunMode.EXTERNAL || (target == RunMode.IMAGE && !def.canImage()) || (target == RunMode.CODE && !def.canCode())) {
            throw new IllegalArgumentException(name + " không chạy được ở chế độ " + target);
        }
        if (pending.putIfAbsent(name, label(target)) != null) {
            throw new IllegalStateException(name + " đang có thao tác chưa xong");
        }
        errors.remove(name);
        Thread.ofVirtual().start(() -> {
            actionLock.lock();
            try {
                apply(Map.of(name, target), List.of(def));
            } catch (Exception e) {
                errors.put(name, e.getMessage());
                note("Lỗi khi đổi " + name + ": " + e.getMessage());
            } finally {
                actionLock.unlock();
                pending.remove(name);
                cached = null;
            }
        });
        return "Đang " + label(target).toLowerCase() + " " + name;
    }

    /** Áp một preset: mọi service đổi sang chế độ trong preset, service không có trong preset thì tắt. */
    String applyPreset(String id) {
        ServiceCatalog.Preset preset = catalog.presets().stream().filter(p -> p.id().equals(id)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Không có preset " + id));
        List<ServiceDef> all = catalog.all();
        for (ServiceDef def : all) {
            if (pending.containsKey(def.name())) {
                throw new IllegalStateException(def.name() + " đang có thao tác chưa xong");
            }
        }
        all.forEach(d -> pending.put(d.name(), "Áp preset"));
        all.forEach(d -> errors.remove(d.name()));
        Thread.ofVirtual().start(() -> {
            actionLock.lock();
            try {
                note("Áp preset \"" + preset.label() + "\"");
                Map<String, RunMode> targets = new LinkedHashMap<>();
                all.forEach(d -> targets.put(d.name(), preset.modes().getOrDefault(d.name(), RunMode.OFF)));
                apply(targets, all);
                note("Xong preset \"" + preset.label() + "\"");
            } catch (Exception e) {
                note("Lỗi khi áp preset: " + e.getMessage());
            } finally {
                actionLock.unlock();
                all.forEach(d -> pending.remove(d.name()));
                cached = null;
            }
        });
        return "Đang áp preset " + preset.label();
    }

    private void apply(Map<String, RunMode> targets, List<ServiceDef> defs) throws Exception {
        Snapshot now = snapshot(true);
        List<ServiceDef> stopImage = new ArrayList<>();
        List<ServiceDef> stopCode = new ArrayList<>();
        List<ServiceDef> startInfra = new ArrayList<>();
        List<ServiceDef> startImage = new ArrayList<>();
        List<ServiceDef> startCode = new ArrayList<>();
        for (ServiceDef def : defs) {
            RunMode have = now.modes().getOrDefault(def.name(), RunMode.OFF);
            RunMode want = targets.getOrDefault(def.name(), RunMode.OFF);
            if (have == want || (have == RunMode.EXTERNAL && want == RunMode.CODE)) {
                continue;
            }
            if (have == RunMode.EXTERNAL) {
                throw new IllegalStateException(def.name() + " đang chạy ngoài Bootdeck (có thể từ IntelliJ). Tắt nó ở đó trước.");
            }
            if (have == RunMode.IMAGE) {
                stopImage.add(def);
            } else if (have == RunMode.CODE) {
                stopCode.add(def);
            }
            if (want == RunMode.IMAGE) {
                (def.infra() ? startInfra : startImage).add(def);
            } else if (want == RunMode.CODE) {
                startCode.add(def);
            }
        }
        if (!stopImage.isEmpty()) {
            compose(stopImage, "stop");
        }
        for (ServiceDef def : stopCode) {
            stopCode(def.name());
        }
        // Ứng dụng nào cũng cần hạ tầng: bật hạ tầng còn tắt trước (trừ khi preset muốn tắt nó)
        List<ServiceDef> infraUp = new ArrayList<>(startInfra);
        if (!startImage.isEmpty() || !startCode.isEmpty()) {
            for (ServiceDef d : catalog.infra()) {
                boolean off = now.modes().getOrDefault(d.name(), RunMode.OFF) != RunMode.IMAGE;
                if (off && targets.getOrDefault(d.name(), RunMode.IMAGE) == RunMode.IMAGE && !infraUp.contains(d)) {
                    infraUp.add(d);
                }
            }
        }
        compose(infraUp, "up");
        if (!startImage.isEmpty()) {
            compose(startImage, "up");
        }
        for (ServiceDef def : startCode) {
            waitPortFree(def, Duration.ofSeconds(30));
            startCode(def);
        }
    }

    private static String label(RunMode m) {
        return switch (m) {
            case OFF -> "Tắt";
            case IMAGE -> "Chuyển sang image";
            case CODE -> "Chuyển sang code";
            case EXTERNAL -> "Theo dõi";
        };
    }

    private void compose(List<ServiceDef> defs, String verb) throws Exception {
        if (defs.isEmpty()) {
            return;
        }
        ComposeFile cf = catalog.compose().orElseThrow(() -> new IllegalStateException("Workspace không có docker-compose"));
        Path docker = machine.docker().cli().orElseThrow(() -> new IllegalStateException("Chưa cài Docker"));
        List<String> cmd = new ArrayList<>(List.of(docker.toString(), "compose", "-f", cf.file().toString(),
                "--project-directory", cf.dir().toString()));
        Set<String> profiles = new LinkedHashSet<>();
        defs.forEach(d -> profiles.addAll(d.profiles()));
        for (String p : profiles) {
            cmd.add("--profile");
            cmd.add(p);
        }
        if (verb.equals("up")) {
            cmd.addAll(List.of("up", "-d", "--no-deps"));
            // Hạ tầng: đợi healthcheck xanh để ứng dụng bật sau không bị lỗi kết nối database lúc khởi động
            if (defs.stream().allMatch(ServiceDef::infra)) {
                cmd.addAll(List.of("--wait", "--wait-timeout", "120"));
            }
        } else {
            cmd.add("stop");
        }
        defs.forEach(d -> cmd.add(d.name()));
        note("$ docker compose " + String.join(" ", cmd.subList(6, cmd.size())));
        Process p = new ProcessBuilder(cmd).directory(cf.dir().toFile()).redirectErrorStream(true).start();
        String last = pipe(p, "bootdeck", "bootdeck");
        if (!p.waitFor(COMPOSE_TIMEOUT.toMinutes(), TimeUnit.MINUTES)) {
            p.destroyForcibly();
            throw new IllegalStateException("docker compose " + verb + " quá " + COMPOSE_TIMEOUT.toMinutes() + " phút");
        }
        if (p.exitValue() != 0) {
            throw new IllegalStateException("docker compose " + verb + " lỗi: " + last);
        }
    }

    private void startCode(ServiceDef def) throws IOException {
        JavaProject project = def.project();
        boolean windows = machine.windows();
        List<String> cmd = new ArrayList<>();
        if (project.buildTool() == BuildTool.MAVEN) {
            // ".\" tường minh: cmd không tìm trong thư mục hiện tại khi NoDefaultCurrentDirectoryInExePath được bật
            if (windows && Files.isRegularFile(project.dir().resolve("mvnw.cmd"))) {
                cmd.addAll(List.of("cmd.exe", "/c", ".\\mvnw.cmd"));
            } else if (!windows && Files.isRegularFile(project.dir().resolve("mvnw"))) {
                cmd.addAll(List.of("sh", "mvnw"));
            } else {
                cmd.add(machine.findOnPath("mvn").map(Path::toString).orElse("mvn"));
            }
            cmd.addAll(List.of("-B", "-Dstyle.color=never", "spring-boot:run"));
        } else {
            if (windows && Files.isRegularFile(project.dir().resolve("gradlew.bat"))) {
                cmd.addAll(List.of("cmd.exe", "/c", ".\\gradlew.bat"));
            } else if (!windows && Files.isRegularFile(project.dir().resolve("gradlew"))) {
                cmd.addAll(List.of("sh", "gradlew"));
            } else {
                cmd.add(machine.findOnPath("gradle").map(Path::toString).orElse("gradle"));
            }
            cmd.addAll(List.of("bootRun", "--console=plain"));
        }
        ProcessBuilder pb = new ProcessBuilder(cmd).directory(project.dir().toFile()).redirectErrorStream(true);
        Machine.JavaHome jh = machine.javaHome();
        if (jh.isSet() && jh.jdk().isPresent()) {
            pb.environment().put("JAVA_HOME", jh.raw());
        }
        def.springProfile().ifPresent(p -> pb.environment().put("SPRING_PROFILES_ACTIVE", p));
        pb.environment().put("SPRING_OUTPUT_ANSI_ENABLED", "never");
        // Bật MBean Loggers qua JMX để đổi mức log khi đang chạy mà không phải mở endpoint HTTP (không sửa dự án)
        pb.environment().put("SPRING_JMX_ENABLED", "true");
        pb.environment().put("MANAGEMENT_ENDPOINTS_JMX_EXPOSURE_INCLUDE", "health,info,loggers");
        note("Chạy " + def.name() + " từ code: " + String.join(" ", cmd)
                + def.springProfile().map(p -> " (SPRING_PROFILES_ACTIVE=" + p + ")").orElse(""));
        Process p = pb.start();
        CodeRun run = new CodeRun(p, Instant.now(), new AtomicBoolean());
        code.put(def.name(), run);
        awaitingReady.add(def.name());
        Thread.ofVirtual().start(() -> {
            pipe(p, def.name(), "code");
            try {
                int exit = p.waitFor();
                hub.append(def.name(), "bootdeck", "[Bootdeck] Tiến trình kết thúc, mã thoát " + exit);
                awaitingReady.remove(def.name());
                if (!run.stopRequested().get()) {
                    errors.put(def.name(), "Tiến trình chạy từ code đã thoát (mã " + exit + "). Xem tab Logs.");
                    notifier.notify(def.name() + ":exit", def.name() + " đã thoát", "Tiến trình chạy từ code kết thúc với mã "
                            + exit + ". Xem tab Logs của Bootdeck.");
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                code.remove(def.name(), run);
                cached = null;
            }
        });
    }

    private void stopCode(String name) throws InterruptedException {
        CodeRun run = code.get(name);
        if (run == null) {
            return;
        }
        note("Dừng " + name + " (PID " + run.process().pid() + ")");
        run.stopRequested().set(true);
        killTree(run.process());
        run.process().waitFor(15, TimeUnit.SECONDS);
        code.remove(name, run);
    }

    private static void killTree(Process p) {
        p.descendants().forEach(ProcessHandle::destroy);
        p.destroy();
        try {
            if (!p.waitFor(10, TimeUnit.SECONDS)) {
                p.descendants().forEach(ProcessHandle::destroyForcibly);
                p.destroyForcibly();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void waitPortFree(ServiceDef def, Duration timeout) throws InterruptedException {
        if (def.port().isEmpty()) {
            return;
        }
        int port = def.port().get();
        long deadline = System.nanoTime() + timeout.toNanos();
        while (portOpen(port)) {
            if (System.nanoTime() > deadline) {
                throw new IllegalStateException("Cổng " + port + " vẫn đang bận sau " + timeout.toSeconds() + " giây");
            }
            Thread.sleep(500);
        }
    }

    private static boolean portOpen(int port) {
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress("127.0.0.1", port), 250);
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    // ---- log ----

    /** Theo dõi log của các container đang chạy thuộc workspace (mỗi container một tiến trình docker logs -f). */
    private void followContainers(List<Machine.DockerContainer> containers, String project) {
        Path docker = machine.docker().cli().orElse(null);
        if (docker == null) {
            return;
        }
        for (Machine.DockerContainer c : containers) {
            if (!c.running() || !c.composeProject().equals(project) || catalog.get(c.composeService()).isEmpty()) {
                continue;
            }
            Process existing = followers.get(c.name());
            if (existing != null && existing.isAlive()) {
                continue;
            }
            List<String> cmd = new ArrayList<>(List.of(docker.toString(), "logs", "-f"));
            Instant since = followedUntil.get(c.name());
            if (since == null) {
                since = restoredUntil.remove(c.composeService());
            }
            if (since == null) {
                cmd.addAll(List.of("--tail", "100"));
            } else {
                cmd.addAll(List.of("--since", since.toString()));
            }
            cmd.add(c.name());
            try {
                Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
                followers.put(c.name(), p);
                Thread.ofVirtual().start(() -> {
                    pipe(p, c.composeService(), "image");
                    followedUntil.put(c.name(), Instant.now());
                });
            } catch (IOException e) {
                // docker không chạy được: lần đo sau thử lại
            }
        }
    }

    /** Đọc từng dòng đầu ra của tiến trình vào LogHub; trả về dòng cuối (để báo lỗi). */
    private String pipe(Process p, String service, String source) {
        String last = "";
        try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = r.readLine()) != null) {
                if (!line.isBlank()) {
                    hub.append(service, source, line);
                    last = line;
                }
            }
        } catch (IOException e) {
            // tiến trình bị dừng
        }
        return last;
    }

    private void note(String message) {
        hub.append("bootdeck", "bootdeck", message);
    }

    @Override
    public void close() {
        monitor.interrupt();
        for (CodeRun run : code.values()) {
            killTree(run.process());
        }
        code.clear();
        followers.values().forEach(Process::destroy);
        followers.clear();
    }
}
