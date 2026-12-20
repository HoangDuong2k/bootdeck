package dev.bootdeck.core.check;

import dev.bootdeck.core.machine.Machine;
import dev.bootdeck.core.model.Finding;
import dev.bootdeck.core.model.Fix;
import dev.bootdeck.core.model.Severity;
import dev.bootdeck.core.services.ServiceCatalog;
import dev.bootdeck.core.services.ServiceDef;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * RES-001 ổ chứa dữ liệu Docker sắp đầy · RES-002 Docker có nhiều dung lượng dọn được · RES-003 Docker được cấp ít RAM
 * hơn mức workspace cần khi chạy toàn bộ từ image. Chỉ kiểm tra khi workspace có docker-compose và Engine đang chạy.
 */
public final class ResourceCheck implements Check {

    static final long GB = 1_000_000_000L;
    private static final long MB = 1_000_000L;

    /** Ước lượng RAM (MB) theo tên image: số liệu thực tế lúc chạy dev, không phải giới hạn. */
    private static final List<Map.Entry<String, Integer>> IMAGE_MEMORY = List.of(
            Map.entry("elasticsearch", 2048), Map.entry("opensearch", 2048), Map.entry("kafka", 1024),
            Map.entry("keycloak", 768), Map.entry("mongo", 512), Map.entry("postgres", 384), Map.entry("mysql", 512),
            Map.entry("mariadb", 384), Map.entry("rabbitmq", 256), Map.entry("redis", 64), Map.entry("valkey", 64),
            Map.entry("mailpit", 32), Map.entry("mailhog", 32), Map.entry("nginx", 32), Map.entry("caddy", 32),
            Map.entry("httpd", 32));
    private static final int JAVA_APP_MB = 512;
    private static final int DEFAULT_MB = 256;
    /** Chính Docker Engine và hệ điều hành của máy ảo. */
    private static final int ENGINE_MB = 512;

    @Override
    public String name() {
        return "Tài nguyên Docker";
    }

    @Override
    public List<Finding> run(CheckContext ctx) {
        if (ctx.workspace().composeFiles().isEmpty() || !ctx.machine().docker().running()) {
            return List.of();
        }
        Machine m = ctx.machine();
        List<Finding> out = new ArrayList<>();
        m.dockerDisk().ifPresent(disk -> out.add(diskFinding(disk, m.windows())));
        Optional<Machine.DockerResources> res = m.dockerResources();
        res.ifPresent(r -> {
            if (r.reclaimableBytes() >= 5 * GB) {
                out.add(new Finding("RES-002", Severity.INFO, "", "Docker có " + gb(r.reclaimableBytes())
                        + " dọn được (tổng đang dùng " + gb(r.usedBytes()) + ")",
                        List.of("Gồm image không còn container nào dùng, container đã dừng và cache build.",
                                "Lệnh gợi ý không xoá volume, nên dữ liệu database vẫn còn. Image đã xoá sẽ được kéo lại khi cần."),
                        Fix.manual("Dọn bằng lệnh", "docker builder prune -f; docker image prune -a -f")));
            }
            out.add(memoryFinding(ctx, r));
        });
        return out;
    }

    private static Finding diskFinding(Machine.Disk disk, boolean windows) {
        String where = disk.path().toString();
        String free = gb(disk.freeBytes());
        if (disk.freeBytes() < 10 * GB) {
            Severity sev = disk.freeBytes() < 3 * GB ? Severity.ERROR : Severity.WARN;
            List<String> details = new ArrayList<>();
            details.add("Dữ liệu Docker nằm ở " + where + ", ổ này còn " + free + " trống / " + gb(disk.totalBytes()) + ".");
            details.add("Hết chỗ thì database trong container báo lỗi ghi, image không kéo về được.");
            if (windows) {
                details.add("File .vhdx của Docker Desktop không tự nhỏ lại sau khi dọn: cần dọn rồi chọn "
                        + "Troubleshoot > Clean / Purge data hoặc chuyển dữ liệu sang ổ khác (Settings > Resources).");
            }
            return new Finding("RES-001", sev, "", "Ổ chứa dữ liệu Docker chỉ còn " + free + " trống", details,
                    Fix.manual("Dọn bằng lệnh", "docker builder prune -f; docker image prune -a -f"));
        }
        return Finding.of("RES-001", Severity.OK, "", "Ổ chứa dữ liệu Docker còn " + free + " trống",
                List.of("Dữ liệu Docker nằm ở " + where));
    }

    private static Finding memoryFinding(CheckContext ctx, Machine.DockerResources r) {
        ServiceCatalog catalog = ServiceCatalog.of(ctx.workspace());
        List<ServiceDef> all = new ArrayList<>(catalog.infra());
        catalog.apps().stream().filter(ServiceDef::canImage).forEach(all::add);
        long needMb = ENGINE_MB;
        List<String> parts = new ArrayList<>();
        for (ServiceDef d : all.stream().sorted(Comparator.comparingInt(ResourceCheck::estimateMb).reversed()).toList()) {
            int mb = estimateMb(d);
            needMb += mb;
            parts.add(d.name() + " ~" + mb + " MB");
        }
        long need = needMb * MB;
        String have = gb(r.memoryBytes());
        String title = "Docker được cấp " + have + " RAM, " + r.cpus() + " CPU";
        String estimate = "Ước tính khi chạy toàn bộ " + all.size() + " service từ image: ~" + gb(need)
                + " (" + String.join(", ", parts) + ", Docker Engine ~" + ENGINE_MB + " MB).";
        if (r.memoryBytes() >= need) {
            return Finding.of("RES-003", Severity.OK, "", title + ", đủ cho workspace", List.of(estimate));
        }
        List<String> details = new ArrayList<>();
        details.add(estimate);
        details.add("Thiếu RAM thì container bị dừng (OOM) hoặc cả máy ảo chậm hẳn. Chạy service đang sửa từ code giúp giảm bớt, "
                + "vì nó chạy ngoài Docker.");
        long host = ctx.machine().hostMemoryBytes();
        long suggest = Math.max(need, 4 * GB);
        long suggestGb = (suggest + GB - 1) / GB;
        if (host > 0 && suggest > host * 3 / 4) {
            details.add("Máy có " + gb(host) + " RAM: cấp thêm cho Docker sẽ làm phần còn lại (IDE, trình duyệt) bị chật. "
                    + "Nên chỉ chạy hạ tầng và service đang cần.");
        }
        Fix fix = ctx.machine().windows()
                ? Fix.manual("Tăng RAM cho WSL", "Thêm vào %USERPROFILE%\\.wslconfig:\n[wsl2]\nmemory=" + suggestGb
                + "GB\nrồi chạy: wsl --shutdown và mở lại Docker Desktop")
                : Fix.manual("Tăng RAM cho Docker", "Docker Desktop > Settings > Resources > Memory: " + suggestGb + " GB");
        return new Finding("RES-003", Severity.WARN, "", title + ", ít hơn mức workspace cần (~" + gb(need) + ")", details, fix);
    }

    static int estimateMb(ServiceDef d) {
        String image = d.service() == null || d.service().image() == null ? "" : d.service().image().toLowerCase(Locale.ROOT);
        for (Map.Entry<String, Integer> e : IMAGE_MEMORY) {
            if (image.contains(e.getKey())) {
                return e.getValue();
            }
        }
        if (d.project() != null || image.contains("-service") || image.contains("spring")) {
            return JAVA_APP_MB;
        }
        return DEFAULT_MB;
    }

    static String gb(long bytes) {
        double g = bytes / (double) GB;
        return (g >= 10 ? String.format(Locale.ROOT, "%.0f", g) : String.format(Locale.ROOT, "%.1f", g)) + " GB";
    }
}
