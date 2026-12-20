package dev.bootdeck.core.check;

import dev.bootdeck.core.machine.JdkInfo;
import dev.bootdeck.core.machine.Machine;
import dev.bootdeck.core.workspace.JavaProject;
import dev.bootdeck.core.workspace.Workspace;

import java.util.Comparator;
import java.util.List;
import java.util.Optional;

public record CheckContext(Workspace workspace, Machine machine) {

    /**
     * JDK mà mvnw/gradlew sẽ dùng: JAVA_HOME nếu có đặt, nếu không thì lệnh {@code java} trong PATH.
     *
     * @param jdk    JDK, rỗng nếu không tìm được (JAVA_HOME sai hoặc không có java)
     * @param source mô tả nguồn: "JAVA_HOME" hoặc "java trong PATH"
     */
    public record BuildJdk(Optional<JdkInfo> jdk, String source) {
    }

    public BuildJdk buildJdk() {
        Machine.JavaHome home = machine.javaHome();
        if (home.isSet()) {
            return new BuildJdk(home.jdk(), "JAVA_HOME");
        }
        return new BuildJdk(machine.pathJava(), "java trong PATH");
    }

    /** Phiên bản Java cao nhất mà các dự án yêu cầu, rỗng nếu không dự án nào khai báo. */
    public Optional<Integer> requiredJava() {
        return workspace.projects().stream().map(JavaProject::javaRelease).filter(r -> r != null)
                .max(Comparator.naturalOrder());
    }

    public List<JavaProject> projectsRequiring(int release) {
        return workspace.projects().stream().filter(p -> p.javaRelease() != null && p.javaRelease() == release).toList();
    }

    /** JDK đã cài phù hợp nhất cho yêu cầu: đúng phiên bản nếu có, không thì bản nhỏ nhất lớn hơn. */
    public Optional<JdkInfo> bestInstalledJdk(int required) {
        List<JdkInfo> jdks = machine.installedJdks();
        Optional<JdkInfo> exact = jdks.stream().filter(j -> j.major() == required).findFirst();
        if (exact.isPresent()) {
            return exact;
        }
        return jdks.stream().filter(j -> j.major() > required).min(Comparator.comparingInt(JdkInfo::major));
    }
}
