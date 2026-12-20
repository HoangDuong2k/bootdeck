package dev.bootdeck.core.workspace;

import java.io.IOException;
import java.nio.file.FileVisitOption;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * Quét một thư mục để tìm dự án Java, file compose, file .env.example và cấu hình IntelliJ. Chỉ đi sâu vài tầng và bỏ
 * qua thư mục build, node_modules..., nên chạy nhanh cả với workspace lớn.
 */
public final class WorkspaceScanner {

    private static final Set<String> SKIP = Set.of(".git", "node_modules", "target", "build", "dist", "out", ".gradle",
            ".mvn", ".vscode", "bin", "obj", ".next", "coverage", ".venv", "venv", "__pycache__", ".cache");
    private static final Set<String> COMPOSE_NAMES = Set.of("docker-compose.yml", "docker-compose.yaml", "compose.yml",
            "compose.yaml");

    private final int maxDepth;

    public WorkspaceScanner() {
        this(3);
    }

    public WorkspaceScanner(int maxDepth) {
        this.maxDepth = maxDepth;
    }

    public Workspace scan(Path root) throws IOException {
        Path base = root.toAbsolutePath().normalize();
        if (!Files.isDirectory(base)) {
            throw new IOException("Không phải thư mục: " + base);
        }
        List<Path> buildFiles = new ArrayList<>();
        List<Path> composeFiles = new ArrayList<>();
        List<Path> envExamples = new ArrayList<>();
        List<Path> ideaDirs = new ArrayList<>();

        Files.walkFileTree(base, EnumSet.noneOf(FileVisitOption.class), maxDepth + 1, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                String name = dir.getFileName() == null ? "" : dir.getFileName().toString();
                if (name.equals(".idea")) {
                    ideaDirs.add(dir);
                    return FileVisitResult.SKIP_SUBTREE;
                }
                if (!dir.equals(base) && SKIP.contains(name)) {
                    return FileVisitResult.SKIP_SUBTREE;
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                String name = file.getFileName().toString();
                switch (name) {
                    case "pom.xml", "build.gradle", "build.gradle.kts" -> buildFiles.add(file);
                    case ".env.example" -> envExamples.add(file);
                    default -> {
                        if (COMPOSE_NAMES.contains(name)) {
                            composeFiles.add(file);
                        }
                    }
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFileFailed(Path file, IOException exc) {
                return FileVisitResult.CONTINUE;
            }
        });

        List<Path> projectFiles = topMost(buildFiles);
        List<String> problems = Collections.synchronizedList(new ArrayList<>());
        List<JavaProject> projects;
        List<ComposeFile> composes;
        try (ExecutorService ex = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<JavaProject>> pf = projectFiles.stream().map(f -> ex.submit(() -> readProject(base, f, problems))).toList();
            List<Future<ComposeFile>> cf = composeFiles.stream().map(f -> ex.submit(() -> readCompose(base, f, problems))).toList();
            projects = collect(pf);
            composes = collect(cf);
        }
        projects.sort(Comparator.comparing(JavaProject::name));
        composes.sort(Comparator.comparing(c -> c.file().toString()));

        List<EnvTemplate> envs = envExamples.stream().sorted()
                .map(e -> new EnvTemplate(e, e.resolveSibling(".env"))).toList();
        ideaDirs.sort(null);
        return new Workspace(base, List.copyOf(projects), List.copyOf(composes), envs, List.copyOf(ideaDirs),
                List.copyOf(problems));
    }

    /** Bỏ module con của dự án nhiều module: chỉ giữ file build không nằm dưới một dự án khác. */
    private static List<Path> topMost(List<Path> buildFiles) {
        List<Path> dirs = buildFiles.stream().map(Path::getParent).distinct().sorted().toList();
        List<Path> result = new ArrayList<>();
        for (Path f : buildFiles) {
            Path dir = f.getParent();
            boolean nested = dirs.stream().anyMatch(d -> !d.equals(dir) && dir.startsWith(d));
            boolean duplicate = result.stream().anyMatch(r -> r.getParent().equals(dir));
            if (!nested && !duplicate) {
                result.add(f);
            }
        }
        return result;
    }

    private static JavaProject readProject(Path base, Path buildFile, List<String> problems) {
        Path dir = buildFile.getParent();
        String name = dir.getFileName().toString();
        try {
            Map<String, String> config = SpringConfigReader.read(dir);
            if (buildFile.getFileName().toString().equals("pom.xml")) {
                PomReader.PomInfo info = PomReader.read(buildFile);
                return new JavaProject(dir, name, BuildTool.MAVEN, info.javaRelease(), info.springBootVersion(),
                        info.testcontainers(), info.actuator(), info.web(),
                        SpringConfigReader.serverPort(config, info.web()), null, info.features(), config);
            }
            GradleReader.GradleInfo info = GradleReader.read(buildFile);
            return new JavaProject(dir, name, BuildTool.GRADLE, info.javaRelease(), info.springBootVersion(),
                    info.testcontainers(), info.actuator(), info.web(), SpringConfigReader.serverPort(config, info.web()),
                    info.wrapperVersion(), info.features(), config);
        } catch (Exception e) {
            problems.add("Không đọc được " + base.relativize(buildFile) + ": " + e.getMessage());
            return null;
        }
    }

    private static ComposeFile readCompose(Path base, Path file, List<String> problems) {
        try {
            return ComposeReader.read(file);
        } catch (Exception e) {
            problems.add("Không đọc được " + base.relativize(file) + ": " + e.getMessage());
            return null;
        }
    }

    private static <T> List<T> collect(List<Future<T>> futures) {
        List<T> out = new ArrayList<>();
        for (Future<T> f : futures) {
            try {
                T v = f.get();
                if (v != null) {
                    out.add(v);
                }
            } catch (Exception e) {
                // readProject/readCompose đã ghi lỗi vào problems
            }
        }
        return out;
    }
}
