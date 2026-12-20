package dev.bootdeck.core.check;

import dev.bootdeck.core.machine.JdkInfo;
import dev.bootdeck.core.machine.Machine;
import dev.bootdeck.core.model.Finding;
import dev.bootdeck.core.model.Fix;
import dev.bootdeck.core.model.Severity;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * JDK-001 JAVA_HOME chưa đặt (thông tin) · JDK-002 JAVA_HOME không phải JDK · JDK-003 JDK dùng để build thấp hơn yêu
 * cầu · JDK-004 lệnh java trong PATH thấp hơn yêu cầu · JDK-006 terminal chưa nhận JAVA_HOME mới.
 */
public final class JdkCheck implements Check {

    @Override
    public String name() {
        return "JDK";
    }

    @Override
    public List<Finding> run(CheckContext ctx) {
        Optional<Integer> required = ctx.requiredJava();
        if (required.isEmpty()) {
            return List.of();
        }
        int need = required.get();
        List<Finding> out = new ArrayList<>();
        Machine.JavaHome home = ctx.machine().javaHome();
        List<String> who = ctx.projectsRequiring(need).stream()
                .map(p -> ctx.workspace().rel(p.dir()) + ": Java " + need).toList();

        if (home.staleNote() != null) {
            out.add(Finding.of("JDK-006", Severity.INFO, "", "Terminal này chưa nhận JAVA_HOME mới", List.of(home.staleNote())));
        }
        if (!home.isSet()) {
            out.add(Finding.of("JDK-001", Severity.INFO, "", "JAVA_HOME chưa đặt, mvnw/gradlew sẽ dùng lệnh java trong PATH",
                    List.of("IntelliJ không cần JAVA_HOME; nó dùng SDK chọn trong Project Structure.")));
        } else if (home.jdk().isEmpty()) {
            out.add(withJavaHomeFix(ctx, need, Finding.of("JDK-002", Severity.ERROR, "",
                    "JAVA_HOME không trỏ tới một JDK", List.of("JAVA_HOME=" + home.raw(), "Không thấy file release trong thư mục này."))));
        } else if (!home.jdk().get().hasJavac()) {
            out.add(withJavaHomeFix(ctx, need, Finding.of("JDK-002", Severity.ERROR, "",
                    "JAVA_HOME là JRE, không có javac để biên dịch", List.of("JAVA_HOME=" + home.raw()))));
        }

        CheckContext.BuildJdk build = ctx.buildJdk();
        if (build.jdk().isEmpty()) {
            if (!home.isSet()) {
                out.add(withJavaHomeFix(ctx, need, Finding.of("JDK-003", Severity.ERROR, "",
                        "Không tìm thấy JDK nào để build: JAVA_HOME trống và không có lệnh java trong PATH", who)));
            }
        } else {
            JdkInfo jdk = build.jdk().get();
            if (jdk.major() < need) {
                List<String> details = new ArrayList<>(who);
                details.add(0, build.source() + " = " + jdk.home());
                out.add(withJavaHomeFix(ctx, need, Finding.of("JDK-003", Severity.ERROR, "",
                        build.source() + " là JDK " + jdk.major() + ", dự án cần JDK " + need, details)));
            } else if (jdk.hasJavac()) {
                out.add(Finding.of("JDK-003", Severity.OK, "", "JDK dùng để build: " + jdk.describe() + " (" + build.source()
                        + "), đáp ứng Java " + need, List.of(jdk.home().toString())));
            }
        }

        if (home.isSet() && home.jdk().isPresent()) {
            Optional<JdkInfo> path = ctx.machine().pathJava();
            if (path.isPresent() && path.get().major() < need) {
                out.add(Finding.of("JDK-004", Severity.WARN, "", "Lệnh java trong PATH là JDK " + path.get().major()
                                + ", thấp hơn Java " + need,
                        List.of(path.get().home().toString(),
                                "mvnw dùng JAVA_HOME nên vẫn build được, nhưng chạy java -jar trực tiếp sẽ lỗi.")));
            }
        }
        return out;
    }

    private Finding withJavaHomeFix(CheckContext ctx, int need, Finding f) {
        Optional<JdkInfo> best = ctx.bestInstalledJdk(need);
        if (best.isEmpty()) {
            return f.withFix(Fix.manual("Cài JDK " + need, "Tải JDK " + need + " (ví dụ Eclipse Temurin: https://adoptium.net) rồi quét lại."));
        }
        String path = best.get().home().toString();
        String hint = ctx.machine().windows()
                ? "[Environment]::SetEnvironmentVariable('JAVA_HOME', '" + path + "', 'User')  # rồi mở terminal mới"
                : "export JAVA_HOME=\"" + path + "\"  # thêm vào ~/.bashrc hoặc ~/.zshrc";
        return f.withFix(new Fix("Đổi JAVA_HOME sang JDK " + best.get().major(), hint,
                new Fix.Action(Fix.Type.SET_JAVA_HOME, Map.of("path", path))));
    }
}
