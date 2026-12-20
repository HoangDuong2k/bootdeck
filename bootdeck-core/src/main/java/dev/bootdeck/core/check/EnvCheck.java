package dev.bootdeck.core.check;

import dev.bootdeck.core.model.Finding;
import dev.bootdeck.core.model.Fix;
import dev.bootdeck.core.model.Severity;
import dev.bootdeck.core.workspace.EnvFile;
import dev.bootdeck.core.workspace.EnvTemplate;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * ENV-001 thiếu file .env · ENV-002 .env thiếu biến so với .env.example · ENV-003 biến có tên nhưng chưa có giá trị.
 * Chỉ so tên biến; giá trị secret không bao giờ được đọc ra báo cáo.
 */
public final class EnvCheck implements Check {

    @Override
    public String name() {
        return ".env";
    }

    @Override
    public List<Finding> run(CheckContext ctx) throws IOException {
        List<EnvTemplate> templates = ctx.workspace().envTemplates();
        if (templates.isEmpty()) {
            return List.of();
        }
        Map<EnvTemplate, Map<String, Boolean>> existing = new LinkedHashMap<>();
        for (EnvTemplate t : templates) {
            if (t.envExists()) {
                existing.put(t, EnvFile.keys(t.env()));
            }
        }

        List<Finding> out = new ArrayList<>();
        int ok = 0;
        for (EnvTemplate t : templates) {
            String where = ctx.workspace().rel(t.env());
            List<String> needed = new ArrayList<>(EnvFile.keys(t.example()).keySet());
            if (!t.envExists()) {
                Optional<EnvTemplate> shared = existing.entrySet().stream()
                        .filter(e -> e.getValue().keySet().containsAll(needed)).map(Map.Entry::getKey).findFirst();
                if (shared.isPresent()) {
                    out.add(Finding.of("ENV-001", Severity.INFO, where, "Không có " + where + ", nhưng mọi biến đã có trong "
                                    + ctx.workspace().rel(shared.get().env()),
                            List.of("Ổn nếu service đọc file .env dùng chung đó (ví dụ ../infra/.env).")));
                    ok++;
                    continue;
                }
                out.add(new Finding("ENV-001", Severity.WARN, where, "Chưa có " + where,
                        List.of("Mẫu: " + ctx.workspace().rel(t.example()) + " (" + needed.size() + " biến)"), fixMissing(ctx, t)));
                continue;
            }
            Map<String, Boolean> have = existing.get(t);
            List<String> missing = needed.stream().filter(k -> !have.containsKey(k)).toList();
            List<String> empty = needed.stream().filter(k -> Boolean.FALSE.equals(have.get(k))).toList();
            if (!missing.isEmpty()) {
                Optional<Path> script = initScript(t.dir());
                Fix fix = script.map(s -> Fix.manual("Thêm biến còn thiếu", "bash " + ctx.workspace().rel(s)
                                + "   (Git Bash/WSL; script chỉ thêm biến thiếu nếu được viết như vậy)"))
                        .orElse(Fix.manual("Thêm biến còn thiếu", "Chép các dòng tương ứng từ .env.example sang .env rồi điền giá trị"));
                out.add(new Finding("ENV-002", Severity.WARN, where, where + " thiếu " + missing.size() + " biến so với .env.example",
                        missing, fix));
            }
            if (!empty.isEmpty()) {
                out.add(Finding.of("ENV-003", Severity.WARN, where, where + " có " + empty.size() + " biến chưa điền giá trị", empty));
            }
            if (missing.isEmpty() && empty.isEmpty()) {
                ok++;
            }
        }
        if (ok > 0 && out.stream().noneMatch(f -> f.severity() == Severity.WARN)) {
            out.add(Finding.of("ENV-002", Severity.OK, "", "File .env đủ biến so với mẫu (" + templates.size() + " mẫu)", List.of()));
        }
        return out;
    }

    private Fix fixMissing(CheckContext ctx, EnvTemplate t) {
        Optional<Path> script = initScript(t.dir());
        if (script.isPresent()) {
            return Fix.manual("Tạo .env bằng script của dự án", "bash " + ctx.workspace().rel(script.get()) + "   (Git Bash hoặc WSL)");
        }
        String copy = ctx.machine().windows() ? "Copy-Item .env.example .env" : "cp .env.example .env";
        return new Fix("Tạo .env từ .env.example", copy + "   (trong " + ctx.workspace().rel(t.dir()) + "), rồi điền giá trị",
                new Fix.Action(Fix.Type.COPY_ENV_EXAMPLE, Map.of("example", t.example().toString())));
    }

    private static Optional<Path> initScript(Path dir) {
        for (String name : List.of("scripts/init-env.sh", "init-env.sh", "scripts/init-env.ps1")) {
            Path p = dir.resolve(name);
            if (Files.isRegularFile(p)) {
                return Optional.of(p);
            }
        }
        return Optional.empty();
    }
}
