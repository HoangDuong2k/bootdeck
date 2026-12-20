package dev.bootdeck.core.machine;

import dev.bootdeck.core.util.Json;
import dev.bootdeck.core.util.Memo;
import dev.bootdeck.core.util.ProcessRunner;

import java.io.File;
import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Máy thật. Mỗi thông tin được đo lười (chỉ khi có luật cần) và nhớ lại, nên một lần quét chỉ chạy mỗi lệnh ngoài
 * nhiều nhất một lần.
 */
public final class LocalMachine implements Machine {

    private static final Duration SHORT = Duration.ofSeconds(5);
    private static final Duration DOCKER = Duration.ofSeconds(10);
    private static final Pattern PUBLISHED = Pattern.compile("(?:[\\d.]+|\\[[0-9a-fA-F:]*]|::):(\\d+)->");
    private static final Pattern JAVA_HOME_PROP = Pattern.compile("java\\.home = (.+)");
    private static final Pattern REG_VALUE = Pattern.compile("^\\s+\\S+\\s+REG_(?:EXPAND_)?SZ\\s+(.*)$", Pattern.MULTILINE);
    private static final Pattern WIN_VAR = Pattern.compile("%([^%]+)%");
    private static final Executor VIRTUAL = Thread.ofVirtual()::start;

    private final boolean windows = System.getProperty("os.name", "").startsWith("Windows");
    private final boolean preferSavedEnvironment;

    private final Memo<Map<String, String>> savedEnv = new Memo<>(this::readSavedEnvironment);
    private final Memo<JavaHome> javaHome = new Memo<>(this::detectJavaHome);
    private final Memo<Optional<JdkInfo>> pathJava = new Memo<>(this::detectPathJava);
    private final Memo<List<JdkInfo>> installed = new Memo<>(this::detectInstalledJdks);
    private final Memo<DockerState> docker = new Memo<>(this::detectDocker);
    private final Memo<List<DockerContainer>> containers = new Memo<>(this::detectContainers);
    private final Memo<Map<Integer, Long>> listening = new Memo<>(this::detectListening);
    private final Memo<Optional<DockerResources>> dockerResources = new Memo<>(this::detectDockerResources);
    private final Map<Long, Optional<String>> processNames = new ConcurrentHashMap<>();

    /**
     * @param preferSavedEnvironment trên Windows, đọc JAVA_HOME và PATH từ cấu hình đã lưu (registry) thay vì từ tiến
     *                               trình hiện tại. Dùng cho ứng dụng chạy lâu, để thấy ngay thay đổi vừa làm.
     */
    public LocalMachine(boolean preferSavedEnvironment) {
        this.preferSavedEnvironment = preferSavedEnvironment;
    }

    public LocalMachine() {
        this(false);
    }

    @Override
    public boolean windows() {
        return windows;
    }

    @Override
    public JavaHome javaHome() {
        return javaHome.get();
    }

    @Override
    public Optional<JdkInfo> pathJava() {
        return pathJava.get();
    }

    @Override
    public List<JdkInfo> installedJdks() {
        return installed.get();
    }

    @Override
    public DockerState docker() {
        return docker.get();
    }

    @Override
    public List<DockerContainer> containers() {
        return containers.get();
    }

    @Override
    public Map<Integer, Long> listeningPorts() {
        return listening.get();
    }

    @Override
    public void refresh() {
        savedEnv.reset();
        javaHome.reset();
        pathJava.reset();
        installed.reset();
        docker.reset();
        containers.reset();
        listening.reset();
        dockerResources.reset();
        processNames.clear();
    }

    // ---- môi trường ----

    private String env(String name) {
        if (windows && preferSavedEnvironment) {
            String saved = savedEnv.get().get(name.toUpperCase(Locale.ROOT));
            if (saved != null) {
                return saved;
            }
        }
        return System.getenv(name);
    }

    private String pathVariable() {
        if (windows && preferSavedEnvironment) {
            Map<String, String> saved = savedEnv.get();
            String machine = saved.get("MACHINE:PATH");
            String user = saved.get("USER:PATH");
            if (machine != null || user != null) {
                return (machine == null ? "" : machine) + File.pathSeparator + (user == null ? "" : user);
            }
        }
        String p = System.getenv("PATH");
        return p == null ? System.getenv("Path") : p;
    }

    /** Đọc JAVA_HOME và Path đã lưu cho người dùng và cho máy trong registry Windows. */
    private Map<String, String> readSavedEnvironment() {
        Map<String, String> out = new HashMap<>();
        if (!windows) {
            return out;
        }
        String user = "HKCU\\Environment";
        String system = "HKLM\\SYSTEM\\CurrentControlSet\\Control\\Session Manager\\Environment";
        // Các lần đọc registry chạy song song; PATH chỉ cần khi ứng dụng chạy lâu muốn thấy cấu hình mới
        var userJavaHome = CompletableFuture.supplyAsync(() -> regValue(user, "JAVA_HOME"), VIRTUAL);
        var machineJavaHome = CompletableFuture.supplyAsync(() -> regValue(system, "JAVA_HOME"), VIRTUAL);
        CompletableFuture<String> userPath = preferSavedEnvironment
                ? CompletableFuture.supplyAsync(() -> regValue(user, "Path"), VIRTUAL) : CompletableFuture.completedFuture(null);
        CompletableFuture<String> machinePath = preferSavedEnvironment
                ? CompletableFuture.supplyAsync(() -> regValue(system, "Path"), VIRTUAL) : CompletableFuture.completedFuture(null);
        String javaHomeValue = userJavaHome.join() != null ? userJavaHome.join() : machineJavaHome.join();
        if (javaHomeValue != null) {
            out.put("JAVA_HOME", expand(javaHomeValue));
        }
        if (userPath.join() != null) {
            out.put("USER:PATH", expand(userPath.join()));
        }
        if (machinePath.join() != null) {
            out.put("MACHINE:PATH", expand(machinePath.join()));
        }
        return out;
    }

    private static String regValue(String key, String name) {
        ProcessRunner.Result r = ProcessRunner.run(SHORT, List.of("reg", "query", key, "/v", name));
        if (!r.ok()) {
            return null;
        }
        Matcher m = REG_VALUE.matcher(r.output());
        return m.find() ? m.group(1).strip() : null;
    }

    private static String expand(String value) {
        Matcher m = WIN_VAR.matcher(value);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            String v = System.getenv(m.group(1));
            m.appendReplacement(sb, Matcher.quoteReplacement(v == null ? m.group() : v));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    @Override
    public Optional<Path> findOnPath(String command) {
        String path = pathVariable();
        if (path == null) {
            return Optional.empty();
        }
        List<String> exts = windows ? List.of(".exe", ".cmd", ".bat", ".com") : List.of("");
        for (String dir : path.split(File.pathSeparator)) {
            if (dir.isBlank()) {
                continue;
            }
            for (String ext : exts) {
                try {
                    Path candidate = Path.of(dir.strip().replace("\"", ""), command + ext);
                    if (Files.isRegularFile(candidate) && (windows || Files.isExecutable(candidate))) {
                        return Optional.of(candidate);
                    }
                } catch (RuntimeException e) {
                    // phần PATH không hợp lệ: bỏ qua
                }
            }
        }
        return Optional.empty();
    }

    // ---- Java ----

    private JavaHome detectJavaHome() {
        String raw = env("JAVA_HOME");
        String stale = null;
        if (windows && !preferSavedEnvironment) {
            String saved = savedEnv.get().get("JAVA_HOME");
            String current = System.getenv("JAVA_HOME");
            if (saved != null && !saved.equalsIgnoreCase(current == null ? "" : current)) {
                stale = "Cấu hình Windows đã đặt JAVA_HOME=" + saved + " nhưng terminal này vẫn thấy "
                        + (current == null ? "(trống)" : current) + ". Mở terminal mới để nhận giá trị mới.";
            }
        }
        if (raw == null || raw.isBlank()) {
            return new JavaHome(null, Optional.empty(), stale);
        }
        Optional<JdkInfo> jdk;
        try {
            jdk = JdkInfo.fromHome(Path.of(raw.strip().replace("\"", "")));
        } catch (RuntimeException e) {
            jdk = Optional.empty();
        }
        return new JavaHome(raw.strip(), jdk, stale);
    }

    private Optional<JdkInfo> detectPathJava() {
        Optional<Path> exe = findOnPath("java");
        if (exe.isEmpty()) {
            return Optional.empty();
        }
        try {
            // Nhanh: lệnh java là symlink (javapath của Oracle) hoặc nằm thẳng trong JDK: đọc file release
            Path real = exe.get().toRealPath();
            Path home = real.getParent() == null ? null : real.getParent().getParent();
            Optional<JdkInfo> direct = JdkInfo.fromHome(home);
            if (direct.isPresent()) {
                return direct;
            }
        } catch (IOException e) {
            // tiếp tục cách chậm
        }
        ProcessRunner.Result r = ProcessRunner.run(SHORT, List.of(exe.get().toString(), "-XshowSettings:properties", "-version"));
        Matcher m = JAVA_HOME_PROP.matcher(r.output());
        if (m.find()) {
            return JdkInfo.fromHome(Path.of(m.group(1).strip()));
        }
        return Optional.empty();
    }

    private List<JdkInfo> detectInstalledJdks() {
        List<Path> roots = new ArrayList<>();
        String home = System.getProperty("user.home");
        if (windows) {
            for (String pf : new String[]{System.getenv("ProgramFiles"), System.getenv("ProgramFiles(x86)")}) {
                if (pf == null) {
                    continue;
                }
                for (String vendor : List.of("Java", "Eclipse Adoptium", "Eclipse Foundation", "Amazon Corretto", "Microsoft",
                        "Zulu", "BellSoft", "OpenJDK", "Semeru", "GraalVM", "SapMachine")) {
                    roots.add(Path.of(pf, vendor));
                }
            }
        } else {
            roots.add(Path.of("/usr/lib/jvm"));
            roots.add(Path.of("/Library/Java/JavaVirtualMachines"));
            roots.add(Path.of(home, ".sdkman/candidates/java"));
        }
        roots.add(Path.of(home, ".jdks"));

        Map<Path, JdkInfo> found = new LinkedHashMap<>();
        for (Path root : roots) {
            if (!Files.isDirectory(root)) {
                continue;
            }
            try (DirectoryStream<Path> ds = Files.newDirectoryStream(root)) {
                for (Path dir : ds) {
                    Path h = Files.isDirectory(dir.resolve("Contents/Home")) ? dir.resolve("Contents/Home") : dir;
                    Optional<JdkInfo> jdk = JdkInfo.fromHome(h);
                    if (jdk.isPresent() && jdk.get().hasJavac()) {
                        Path key;
                        try {
                            key = h.toRealPath();
                        } catch (IOException e) {
                            key = h;
                        }
                        found.putIfAbsent(key, jdk.get());
                    }
                }
            } catch (IOException e) {
                // bỏ qua thư mục không đọc được
            }
        }
        // Thư mục kiểu "latest" là liên kết tới một JDK khác: đã gộp theo đường dẫn thật ở trên
        List<JdkInfo> list = new ArrayList<>(found.values());
        list.sort((a, b) -> Integer.compare(b.major(), a.major()));
        return List.copyOf(list);
    }

    // ---- Docker ----

    private DockerState detectDocker() {
        Optional<Path> cli = findOnPath("docker");
        if (cli.isEmpty()) {
            return new DockerState(Optional.empty(), null, "Không tìm thấy lệnh docker trong PATH");
        }
        ProcessRunner.Result r = ProcessRunner.run(DOCKER, List.of(cli.get().toString(), "version", "--format", "{{.Server.Version}}"));
        String out = r.output().strip();
        if (r.ok() && !out.isEmpty() && !out.contains(" ")) {
            return new DockerState(cli, out, null);
        }
        String err = r.timedOut() ? "Docker không trả lời sau " + DOCKER.toSeconds() + " giây" : lastLine(out);
        return new DockerState(cli, null, err);
    }

    private List<DockerContainer> detectContainers() {
        DockerState d = docker();
        if (!d.running()) {
            return List.of();
        }
        ProcessRunner.Result r = ProcessRunner.run(DOCKER, List.of(d.cli().get().toString(), "ps", "-a", "--no-trunc",
                "--format", "{{json .}}"));
        if (!r.ok()) {
            return List.of();
        }
        List<DockerContainer> list = new ArrayList<>();
        for (String line : r.output().split("\\R")) {
            if (line.isBlank()) {
                continue;
            }
            try {
                @SuppressWarnings("unchecked")
                Map<String, Object> o = (Map<String, Object>) Json.parse(line.strip());
                Map<String, String> labels = labels(String.valueOf(o.getOrDefault("Labels", "")));
                List<Integer> ports = new ArrayList<>();
                Matcher m = PUBLISHED.matcher(String.valueOf(o.getOrDefault("Ports", "")));
                while (m.find()) {
                    int p = Integer.parseInt(m.group(1));
                    if (!ports.contains(p)) {
                        ports.add(p);
                    }
                }
                list.add(new DockerContainer(String.valueOf(o.get("Names")),
                        labels.getOrDefault("com.docker.compose.project", ""),
                        labels.getOrDefault("com.docker.compose.service", ""),
                        String.valueOf(o.getOrDefault("Image", "")),
                        String.valueOf(o.getOrDefault("State", "")),
                        String.valueOf(o.getOrDefault("Status", "")), List.copyOf(ports)));
            } catch (RuntimeException e) {
                // dòng lạ: bỏ qua
            }
        }
        return List.copyOf(list);
    }

    private static Map<String, String> labels(String s) {
        Map<String, String> m = new HashMap<>();
        for (String part : s.split(",")) {
            int eq = part.indexOf('=');
            if (eq > 0) {
                m.put(part.substring(0, eq).strip(), part.substring(eq + 1).strip());
            }
        }
        return m;
    }

    @Override
    public Optional<DockerResources> dockerResources() {
        return dockerResources.get();
    }

    private Optional<DockerResources> detectDockerResources() {
        DockerState d = docker();
        if (!d.running()) {
            return Optional.empty();
        }
        String cli = d.cli().get().toString();
        var df = CompletableFuture.supplyAsync(() -> ProcessRunner.run(Duration.ofSeconds(20),
                List.of(cli, "system", "df", "--format", "{{json .}}")), VIRTUAL);
        ProcessRunner.Result info = ProcessRunner.run(DOCKER, List.of(cli, "info", "--format", "{{.MemTotal}} {{.NCPU}}"));
        String[] parts = info.output().strip().split("\\s+");
        if (!info.ok() || parts.length < 2) {
            return Optional.empty();
        }
        long mem;
        int cpus;
        try {
            mem = Long.parseLong(parts[0]);
            cpus = Integer.parseInt(parts[1]);
        } catch (NumberFormatException e) {
            return Optional.empty();
        }
        long used = 0;
        long reclaimable = 0;
        ProcessRunner.Result r = df.join();
        if (r.ok()) {
            for (String line : r.output().split("\\R")) {
                if (line.isBlank()) {
                    continue;
                }
                try {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> o = (Map<String, Object>) Json.parse(line.strip());
                    used += parseSize(String.valueOf(o.getOrDefault("Size", "0B")));
                    reclaimable += parseSize(String.valueOf(o.getOrDefault("Reclaimable", "0B")));
                } catch (RuntimeException e) {
                    // dòng lạ: bỏ qua
                }
            }
        }
        return Optional.of(new DockerResources(mem, cpus, used, reclaimable));
    }

    private static final Pattern SIZE = Pattern.compile("([\\d.]+)\\s*([kKMGTP]?)i?B");

    /** "1.5GB", "512MB", "0B", "3.2GB (41%)" theo cách Docker viết (hệ 1000). */
    static long parseSize(String s) {
        Matcher m = SIZE.matcher(s);
        if (!m.find()) {
            return 0;
        }
        double v = Double.parseDouble(m.group(1));
        int exp = switch (m.group(2).toUpperCase(Locale.ROOT)) {
            case "K" -> 1;
            case "M" -> 2;
            case "G" -> 3;
            case "T" -> 4;
            case "P" -> 5;
            default -> 0;
        };
        return (long) (v * Math.pow(1000, exp));
    }

    @Override
    public Optional<Disk> dockerDisk() {
        List<Path> candidates = new ArrayList<>();
        if (windows) {
            String local = System.getenv("LOCALAPPDATA");
            String roaming = System.getenv("APPDATA");
            if (roaming != null) {
                // Docker Desktop cho phép chuyển dữ liệu sang ổ khác (Settings > Resources > Disk image location)
                for (String f : List.of("settings-store.json", "settings.json")) {
                    Path settings = Path.of(roaming, "Docker", f);
                    try {
                        if (Files.isRegularFile(settings)) {
                            Matcher m = Pattern.compile("\"(?:CustomWslDistroDir|dataFolder)\"\\s*:\\s*\"([^\"]+)\"")
                                    .matcher(Files.readString(settings));
                            if (m.find()) {
                                candidates.add(Path.of(m.group(1).replace("\\\\", "\\")));
                            }
                        }
                    } catch (IOException | RuntimeException e) {
                        // bỏ qua
                    }
                }
            }
            if (local != null) {
                candidates.add(Path.of(local, "Docker", "wsl", "disk", "docker_data.vhdx"));
                candidates.add(Path.of(local, "Docker", "wsl", "data", "ext4.vhdx"));
                candidates.add(Path.of(local, "Docker", "wsl"));
            }
        } else {
            String home = System.getProperty("user.home");
            candidates.add(Path.of(home, "Library", "Containers", "com.docker.docker", "Data", "vms", "0", "data"));
            candidates.add(Path.of("/var/lib/docker"));
        }
        for (Path p : candidates) {
            try {
                if (Files.exists(p)) {
                    var store = Files.getFileStore(p);
                    return Optional.of(new Disk(p, store.getUsableSpace(), store.getTotalSpace()));
                }
            } catch (IOException | RuntimeException e) {
                // thử đường dẫn khác
            }
        }
        return Optional.empty();
    }

    @Override
    public long hostMemoryBytes() {
        try {
            return ((com.sun.management.OperatingSystemMXBean) java.lang.management.ManagementFactory
                    .getOperatingSystemMXBean()).getTotalMemorySize();
        } catch (RuntimeException | LinkageError e) {
            return 0;
        }
    }

    @Override
    public Optional<Path> dockerDesktopApp() {
        if (windows) {
            String pf = System.getenv("ProgramFiles");
            Path p = Path.of(pf == null ? "C:\\Program Files" : pf, "Docker", "Docker", "Docker Desktop.exe");
            return Files.isRegularFile(p) ? Optional.of(p) : Optional.empty();
        }
        Path mac = Path.of("/Applications/Docker.app");
        return Files.isDirectory(mac) ? Optional.of(mac) : Optional.empty();
    }

    // ---- cổng ----

    private Map<Integer, Long> detectListening() {
        Map<Integer, Long> ports = new HashMap<>();
        if (windows) {
            var v6 = CompletableFuture.supplyAsync(() -> ProcessRunner.run(SHORT, List.of("netstat", "-ano", "-p", "TCPv6")), VIRTUAL);
            ProcessRunner.Result r = ProcessRunner.run(SHORT, List.of("netstat", "-ano", "-p", "TCP"));
            parseNetstat(r.output() + "\n" + v6.join().output(), ports);
        } else {
            ProcessRunner.Result r = ProcessRunner.run(SHORT, List.of("ss", "-ltnpH"));
            if (r.ok()) {
                parseSs(r.output(), ports);
            } else {
                ProcessRunner.Result l = ProcessRunner.run(SHORT, List.of("lsof", "-nP", "-iTCP", "-sTCP:LISTEN"));
                parseLsof(l.output(), ports);
            }
        }
        return Map.copyOf(ports);
    }

    /** Dòng nghe của netstat có địa chỉ đích dạng "0.0.0.0:0" hoặc "[::]:0"; không dựa vào chữ LISTENING vì bị dịch. */
    static void parseNetstat(String out, Map<Integer, Long> ports) {
        for (String line : out.split("\\R")) {
            String[] t = line.strip().split("\\s+");
            if (t.length < 5 || !t[0].toUpperCase(Locale.ROOT).startsWith("TCP")) {
                continue;
            }
            if (!(t[2].endsWith(":0") && (t[2].startsWith("0.0.0.0") || t[2].startsWith("[::]")))) {
                continue;
            }
            Integer port = portOf(t[1]);
            if (port != null) {
                try {
                    ports.putIfAbsent(port, Long.parseLong(t[t.length - 1]));
                } catch (NumberFormatException e) {
                    ports.putIfAbsent(port, -1L);
                }
            }
        }
    }

    private static final Pattern SS_PID = Pattern.compile("pid=(\\d+)");

    static void parseSs(String out, Map<Integer, Long> ports) {
        for (String line : out.split("\\R")) {
            String[] t = line.strip().split("\\s+");
            if (t.length < 4) {
                continue;
            }
            Integer port = portOf(t[3]);
            if (port != null) {
                Matcher m = SS_PID.matcher(line);
                ports.putIfAbsent(port, m.find() ? Long.parseLong(m.group(1)) : -1L);
            }
        }
    }

    static void parseLsof(String out, Map<Integer, Long> ports) {
        for (String line : out.split("\\R")) {
            String[] t = line.strip().split("\\s+");
            if (t.length < 9 || t[0].equals("COMMAND")) {
                continue;
            }
            Integer port = portOf(t[8]);
            if (port != null) {
                try {
                    ports.putIfAbsent(port, Long.parseLong(t[1]));
                } catch (NumberFormatException e) {
                    ports.putIfAbsent(port, -1L);
                }
            }
        }
    }

    private static Integer portOf(String address) {
        int colon = address.lastIndexOf(':');
        if (colon < 0) {
            return null;
        }
        try {
            return Integer.parseInt(address.substring(colon + 1));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    @Override
    public Optional<String> processName(long pid) {
        if (pid <= 0) {
            return Optional.empty();
        }
        return processNames.computeIfAbsent(pid, this::lookupProcessName);
    }

    private Optional<String> lookupProcessName(long pid) {
        Optional<String> cmd = ProcessHandle.of(pid).flatMap(h -> h.info().command())
                .map(c -> Path.of(c).getFileName().toString());
        if (cmd.isPresent() || !windows) {
            return cmd;
        }
        // Tiến trình của hệ thống hoặc chạy quyền quản trị: hỏi tasklist
        ProcessRunner.Result r = ProcessRunner.run(SHORT, List.of("tasklist", "/FI", "PID eq " + pid, "/FO", "CSV", "/NH"));
        String line = r.firstLine();
        if (line.startsWith("\"")) {
            int end = line.indexOf('"', 1);
            if (end > 1) {
                return Optional.of(line.substring(1, end));
            }
        }
        return Optional.empty();
    }

    private static String lastLine(String s) {
        String[] lines = s.strip().split("\\R");
        return lines.length == 0 ? "" : lines[lines.length - 1].strip();
    }

    /** Tập tên tiến trình của Docker Desktop giữ cổng thay cho container. */
    public static final Set<String> DOCKER_PROXIES = Set.of("com.docker.backend.exe", "wslrelay.exe", "vpnkit.exe",
            "docker-proxy", "com.docker.backend", "vpnkit-bridge");
}
