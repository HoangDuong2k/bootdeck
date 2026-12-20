package dev.bootdeck.core.check;

import dev.bootdeck.core.machine.JdkInfo;
import dev.bootdeck.core.model.Finding;
import dev.bootdeck.core.model.Fix;
import dev.bootdeck.core.model.Severity;
import dev.bootdeck.core.workspace.BuildTool;
import dev.bootdeck.core.workspace.JavaProject;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * BUILD-001 không có wrapper · BUILD-002 wrapper thiếu file cấu hình · BUILD-003 script wrapper dùng CRLF ·
 * BUILD-004 Gradle không chạy được trên JDK hiện tại.
 */
public final class BuildToolCheck implements Check {

    private static final Pattern GRADLE_DIR = Pattern.compile("gradle-(\\d+(?:\\.\\d+){1,2})");

    @Override
    public String name() {
        return "Công cụ build";
    }

    @Override
    public List<Finding> run(CheckContext ctx) throws IOException {
        List<Finding> out = new ArrayList<>();
        for (JavaProject p : ctx.workspace().projects()) {
            String where = ctx.workspace().rel(p.dir());
            String tool = p.buildTool() == BuildTool.MAVEN ? "Maven" : "Gradle";
            if (!p.hasWrapper()) {
                String cmd = p.buildTool() == BuildTool.MAVEN ? "mvn" : "gradle";
                boolean global = ctx.machine().findOnPath(cmd).isPresent();
                String fixHint = p.buildTool() == BuildTool.MAVEN
                        ? "mvn wrapper:wrapper   (trong " + where + ")"
                        : "gradle wrapper   (trong " + where + ")";
                out.add(new Finding("BUILD-001", global ? Severity.INFO : Severity.ERROR, where,
                        where + " không có " + tool + " wrapper" + (global ? ", sẽ dùng " + cmd + " cài trên máy" : " và máy không có lệnh " + cmd),
                        List.of("Wrapper giúp mọi máy dùng cùng một phiên bản " + tool + "."),
                        Fix.manual("Tạo wrapper", fixHint)));
            } else if (!Files.isRegularFile(p.wrapperProperties())) {
                out.add(Finding.of("BUILD-002", Severity.ERROR, where, where + " có script wrapper nhưng thiếu "
                        + ctx.workspace().rel(p.wrapperProperties()), List.of("Script wrapper không biết tải " + tool + " bản nào.")));
            }
            Path unix = p.unixWrapper();
            if (Files.isRegularFile(unix) && hasCrlf(unix) && !lfEnforced(p.dir())) {
                out.add(new Finding("BUILD-003", Severity.WARN, where,
                        ctx.workspace().rel(unix) + " đang dùng xuống dòng kiểu Windows (CRLF)",
                        List.of("Chạy trên Linux/CI hoặc trong Docker sẽ lỗi \"bad interpreter\"."),
                        Fix.manual("Ép LF cho script wrapper", "Thêm vào .gitattributes:  " + unix.getFileName() + " text eol=lf")));
            }
            if (p.buildTool() == BuildTool.GRADLE) {
                gradle(ctx, p, where).ifPresent(out::add);
            }
        }
        return out;
    }

    private Optional<Finding> gradle(CheckContext ctx, JavaProject p, String where) {
        String version = p.gradleWrapperVersion();
        String source = "Gradle wrapper";
        if (version == null) {
            Optional<Path> global = ctx.machine().findOnPath("gradle");
            if (global.isEmpty()) {
                return Optional.empty();
            }
            Matcher m = GRADLE_DIR.matcher(global.get().toString());
            if (!m.find()) {
                return Optional.empty();
            }
            version = m.group(1);
            source = "Gradle trong PATH";
        }
        Optional<JdkInfo> jdk = ctx.buildJdk().jdk();
        if (jdk.isEmpty()) {
            return Optional.empty();
        }
        int java = jdk.get().major();
        if (GradleCompat.incompatible(version, java)) {
            String min = GradleCompat.minimumGradle(java).orElse("9.0");
            return Optional.of(new Finding("BUILD-004", Severity.ERROR, where,
                    source + " " + version + " không chạy được trên JDK " + java,
                    List.of("Cần Gradle " + min + " trở lên cho Java " + java + "."),
                    Fix.manual("Nâng Gradle", "./gradlew wrapper --gradle-version " + min + "   (trong " + where + ")")));
        }
        if (!GradleCompat.newestKnown(java)) {
            return Optional.of(Finding.of("BUILD-004", Severity.INFO, where, "Chưa có dữ liệu Gradle nào hỗ trợ Java " + java,
                    List.of("Kiểm tra bảng tương thích của Gradle.")));
        }
        return Optional.of(Finding.of("BUILD-004", Severity.OK, where, source + " " + version + " chạy được trên JDK " + java, List.of()));
    }

    private static boolean hasCrlf(Path file) throws IOException {
        try (InputStream in = Files.newInputStream(file)) {
            byte[] head = in.readNBytes(4096);
            for (int i = 0; i + 1 < head.length; i++) {
                if (head[i] == '\r' && head[i + 1] == '\n') {
                    return true;
                }
            }
            return false;
        }
    }

    /** Git sẽ chuyển về LF khi commit nếu .gitattributes có luật eol=lf cho file wrapper. */
    private static boolean lfEnforced(Path dir) throws IOException {
        Path attrs = dir.resolve(".gitattributes");
        if (!Files.isRegularFile(attrs)) {
            return false;
        }
        for (String line : Files.readAllLines(attrs)) {
            String l = line.strip();
            if (l.contains("eol=lf") && (l.startsWith("mvnw") || l.startsWith("gradlew") || l.startsWith("* "))) {
                return true;
            }
        }
        return false;
    }
}
