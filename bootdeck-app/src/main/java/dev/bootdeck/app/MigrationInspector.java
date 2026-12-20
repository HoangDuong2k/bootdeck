package dev.bootdeck.app;

import dev.bootdeck.core.machine.Machine;
import dev.bootdeck.core.migrations.Migrations;
import dev.bootdeck.core.migrations.Migrations.Datasource;
import dev.bootdeck.core.services.ServiceDef;
import dev.bootdeck.core.util.ProcessRunner;
import dev.bootdeck.core.workspace.JavaProject;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Trạng thái migration của từng dự án: so file Flyway/Liquibase trong mã với bảng lịch sử trong database.
 *
 * <p>Truy vấn chạy bằng công cụ có sẵn trong container database ({@code psql}, {@code mysql}) qua {@code docker exec},
 * dùng tài khoản quản trị của chính container (biến POSTGRES_USER / MYSQL_ROOT_PASSWORD bên trong container), nên
 * Bootdeck không cần và không đọc mật khẩu nào. Tên database và câu truy vấn đi qua tham số, không ghép vào lệnh shell.
 */
final class MigrationInspector {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);

    /** Dự án có dùng công cụ migration. */
    static boolean relevant(JavaProject p) {
        return p.has(JavaProject.FLYWAY) && !"false".equals(p.config("spring.flyway.enabled"))
                || p.has(JavaProject.LIQUIBASE) && !"false".equals(p.config("spring.liquibase.enabled"));
    }

    Map<String, Object> inspect(ServiceDef def, List<ServiceDef> all, List<Machine.DockerContainer> containers,
                                String composeProject, Path docker) {
        JavaProject p = def.project();
        boolean flyway = p.has(JavaProject.FLYWAY);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("project", p.name());
        out.put("tool", flyway ? "Flyway" : "Liquibase");

        List<?> local = flyway ? Migrations.flywayLocal(p) : Migrations.liquibaseLocal(p);
        out.put("localCount", local.size());

        Optional<Datasource> ds = Migrations.parseUrl(p.config("spring.datasource.url"));
        if (ds.isEmpty() && def.service() != null) {
            ds = Migrations.parseUrl(def.service().environment().get("SPRING_DATASOURCE_URL"));
        }
        if (ds.isEmpty()) {
            return status(out, "unknown", "Không đọc được spring.datasource.url (chỉ hỗ trợ PostgreSQL và MySQL/MariaDB).");
        }
        Datasource d = ds.get();
        out.put("database", d.label());
        Optional<ServiceDef> dbService = databaseService(d, all);
        if (dbService.isEmpty()) {
            return status(out, "unknown", "Database " + d.label() + " không thuộc docker-compose của workspace, Bootdeck không xem được.");
        }
        Optional<Machine.DockerContainer> c = containers.stream()
                .filter(x -> x.running() && x.composeProject().equals(composeProject)
                        && x.composeService().equals(dbService.get().name())).findFirst();
        if (c.isEmpty()) {
            return status(out, "off", "Bật " + dbService.get().name() + " để xem trạng thái migration.");
        }
        out.put("container", c.get().name());
        String sep = d.kind().equals("postgres") ? "|" : "\t";
        try {
            if (flyway) {
                String table = Optional.ofNullable(p.config("spring.flyway.table")).orElse("flyway_schema_history");
                String schema = d.kind().equals("postgres") ? flywaySchema(p, d, docker, c.get().name(), table) : null;
                if (d.kind().equals("postgres") && schema == null) {
                    return pending(out, local.size(), "Database chưa có bảng " + table + ": chưa migration nào chạy.");
                }
                ProcessRunner.Result r = query(docker, c.get().name(), d, Migrations.flywayQuery(d.kind(), schema, table));
                if (!r.ok()) {
                    if (r.output().contains("doesn't exist") || r.output().contains("does not exist")) {
                        return pending(out, local.size(), "Database chưa có bảng " + table + ": chưa migration nào chạy.");
                    }
                    return status(out, "error", "Truy vấn lỗi: " + lastLine(r));
                }
                var applied = Migrations.parseFlywayHistory(r.output(), sep);
                var groups = Migrations.compareFlyway(Migrations.flywayLocal(p), applied);
                out.put("appliedCount", applied.size());
                out.put("latest", applied.stream().filter(a -> !a.version().isEmpty() && a.success())
                        .reduce((a, b) -> b).map(a -> a.version() + " " + a.description() + " · " + a.installedOn()).orElse(null));
                out.put("groups", groups);
                out.put("applied", applied.stream().map(a -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("version", a.version());
                    m.put("description", a.description());
                    m.put("success", a.success());
                    m.put("installedOn", a.installedOn());
                    return m;
                }).toList().reversed());
                return status(out, verdict(groups), null);
            }
            String schema = d.kind().equals("postgres")
                    ? Optional.ofNullable(p.config("spring.liquibase.default-schema")).orElse(d.schema() == null ? "public" : d.schema())
                    : null;
            ProcessRunner.Result r = query(docker, c.get().name(), d, Migrations.liquibaseQuery(d.kind(), schema));
            if (!r.ok()) {
                if (r.output().contains("doesn't exist") || r.output().contains("does not exist")) {
                    return pending(out, local.size(), "Database chưa có bảng databasechangelog: chưa changeSet nào chạy.");
                }
                return status(out, "error", "Truy vấn lỗi: " + lastLine(r));
            }
            var applied = Migrations.parseLiquibaseHistory(r.output(), sep);
            var groups = Migrations.compareLiquibase(Migrations.liquibaseLocal(p), applied);
            out.put("appliedCount", applied.size());
            out.put("latest", applied.isEmpty() ? null : applied.getLast().id() + " · " + applied.getLast().executedAt());
            out.put("groups", groups);
            return status(out, verdict(groups), null);
        } catch (IllegalArgumentException e) {
            return status(out, "error", e.getMessage());
        }
    }

    private static String verdict(Map<String, List<Map<String, Object>>> groups) {
        if (!groups.getOrDefault("failed", List.of()).isEmpty() || !groups.getOrDefault("modified", List.of()).isEmpty()) {
            return "problem";
        }
        if (!groups.getOrDefault("pending", List.of()).isEmpty() || !groups.getOrDefault("outOfOrder", List.of()).isEmpty()
                || !groups.getOrDefault("repeatablePending", List.of()).isEmpty()) {
            return "pending";
        }
        return groups.getOrDefault("missing", List.of()).isEmpty() ? "ok" : "warn";
    }

    private static Map<String, Object> pending(Map<String, Object> out, int localCount, String message) {
        out.put("appliedCount", 0);
        return status(out, localCount > 0 ? "pending" : "ok", message);
    }

    private static Map<String, Object> status(Map<String, Object> out, String status, String message) {
        out.put("status", status);
        out.put("message", message);
        return out;
    }

    /** Service database trong compose: theo tên máy trong URL, hoặc localhost + cổng publish. */
    static Optional<ServiceDef> databaseService(Datasource d, List<ServiceDef> all) {
        boolean local = d.host().equals("localhost") || d.host().equals("127.0.0.1") || d.host().equals("host.docker.internal");
        for (ServiceDef s : all) {
            if (s.service() == null) {
                continue;
            }
            if (s.service().hostnames().contains(d.host())) {
                return Optional.of(s);
            }
            if (local && s.service().ports().stream().anyMatch(pm -> pm.host() == d.port())) {
                return Optional.of(s);
            }
        }
        return Optional.empty();
    }

    /** Schema chứa bảng lịch sử Flyway: theo cấu hình nếu có, không thì tìm trong database. */
    private String flywaySchema(JavaProject p, Datasource d, Path docker, String container, String table) {
        List<String> preferred = new ArrayList<>();
        Optional.ofNullable(p.config("spring.flyway.default-schema")).ifPresent(preferred::add);
        Optional.ofNullable(p.config("spring.flyway.schemas")).ifPresent(s -> preferred.add(s.split(",")[0].strip()));
        Optional.ofNullable(d.schema()).ifPresent(preferred::add);
        ProcessRunner.Result r = query(docker, container, d, "select n.nspname from pg_class c join pg_namespace n on "
                + "n.oid = c.relnamespace where c.relname = '" + Migrations.ident(table) + "' and c.relkind in ('r','p')");
        List<String> found = r.ok() ? r.output().lines().map(String::strip).filter(s -> !s.isEmpty()).toList() : List.of();
        for (String s : preferred) {
            if (found.contains(s)) {
                return Migrations.ident(s);
            }
        }
        if (found.contains("public")) {
            return "public";
        }
        return found.isEmpty() ? null : Migrations.ident(found.getFirst());
    }

    private static ProcessRunner.Result query(Path docker, String container, Datasource d, String sql) {
        // Script đi qua stdin (sh -s), tham số chỉ là tên database đã kiểm tra hợp lệ: không có nháy, không có khoảng trắng
        String script = d.kind().equals("postgres")
                ? "exec psql -X -U \"${POSTGRES_USER:-postgres}\" -d \"$1\" -At -F '|' -v ON_ERROR_STOP=1 -c " + shQuote(sql) + "\n"
                : "c=$(command -v mysql || command -v mariadb)\n"
                + "MYSQL_PWD=\"${MYSQL_ROOT_PASSWORD:-$MARIADB_ROOT_PASSWORD}\" exec \"$c\" -uroot -N -B -e " + shQuote(sql) + " \"$1\"\n";
        List<String> cmd = List.of(docker.toString(), "exec", "-i", container, "sh", "-s", "--", d.database());
        return ProcessRunner.run(TIMEOUT, null, cmd, StandardCharsets.UTF_8, script);
    }

    /** Đặt chuỗi trong nháy đơn của sh. */
    static String shQuote(String s) {
        return "'" + s.replace("'", "'\\''") + "'";
    }

    private static String lastLine(ProcessRunner.Result r) {
        if (r.timedOut()) {
            return "quá " + TIMEOUT.toSeconds() + " giây";
        }
        String[] lines = r.output().strip().split("\\R");
        return lines.length == 0 ? "mã thoát " + r.exitCode() : lines[lines.length - 1];
    }
}
