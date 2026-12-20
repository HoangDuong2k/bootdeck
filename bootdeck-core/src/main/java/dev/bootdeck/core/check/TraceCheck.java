package dev.bootdeck.core.check;

import dev.bootdeck.core.model.Finding;
import dev.bootdeck.core.model.Fix;
import dev.bootdeck.core.model.Severity;
import dev.bootdeck.core.util.Versions;
import dev.bootdeck.core.workspace.JavaProject;

import java.util.ArrayList;
import java.util.List;

/**
 * TRACE-001 ứng dụng Spring Boot không ghi traceId vào log · TRACE-002 trace bị đứt khi đi qua Kafka.
 *
 * <p>Có traceId trong log thì màn Logs lọc được mọi dòng của một request đi qua nhiều service.
 */
public final class TraceCheck implements Check {

    @Override
    public String name() {
        return "Tracing";
    }

    @Override
    public List<Finding> run(CheckContext ctx) {
        List<JavaProject> apps = ctx.workspace().projects().stream()
                .filter(p -> p.springBootVersion() != null && p.web()).toList();
        if (apps.isEmpty()) {
            return List.of();
        }
        List<Finding> out = new ArrayList<>();
        for (JavaProject p : apps) {
            String subject = ctx.workspace().rel(p.dir());
            if (!p.has(JavaProject.TRACING)) {
                boolean boot4 = Versions.compare(p.springBootVersion(), "4.0.0") >= 0;
                String dependency = boot4
                        ? "<dependency><groupId>org.springframework.boot</groupId><artifactId>spring-boot-starter-opentelemetry</artifactId></dependency>"
                        : "<dependency><groupId>io.micrometer</groupId><artifactId>micrometer-tracing-bridge-otel</artifactId></dependency>";
                List<String> details = new ArrayList<>();
                details.add("Không có traceId thì không lọc được log của một request khi nó đi qua nhiều service.");
                details.add("Thêm dependency bên dưới (Spring Boot " + p.springBootVersion() + ")"
                        + (p.actuator() ? "" : " cùng spring-boot-starter-actuator")
                        + ". Spring Boot tự thêm [traceId-spanId] vào mỗi dòng log, không cần sửa logback.");
                details.add("Không cần chạy Zipkin hay OpenTelemetry Collector: trace chỉ được gửi đi khi bạn cấu hình địa chỉ nhận.");
                if (p.has(JavaProject.KAFKA)) {
                    details.add("Dự án dùng Kafka: thêm cả spring.kafka.template.observation-enabled=true và "
                            + "spring.kafka.listener.observation-enabled=true để trace đi tiếp qua message.");
                }
                out.add(new Finding("TRACE-001", Severity.INFO, subject, p.name() + " không ghi traceId vào log", details,
                        Fix.manual("Thêm vào pom.xml", dependency)));
                continue;
            }
            if (p.has(JavaProject.KAFKA) && !("true".equals(p.config("spring.kafka.template.observation-enabled"))
                    && "true".equals(p.config("spring.kafka.listener.observation-enabled")))) {
                out.add(new Finding("TRACE-002", Severity.INFO, subject, p.name() + ": trace bị đứt khi đi qua Kafka",
                        List.of("Mặc định Spring Kafka không gắn trace vào message, nên consumer bắt đầu một trace mới.",
                                "Bật observation cho cả KafkaTemplate (gửi) và listener (nhận)."),
                        Fix.manual("Thêm vào application.yml", """
                                spring:
                                  kafka:
                                    template:
                                      observation-enabled: true
                                    listener:
                                      observation-enabled: true""")));
                continue;
            }
            out.add(Finding.of("TRACE-001", Severity.OK, subject, p.name() + " ghi traceId vào log", List.of()));
        }
        return out;
    }
}
