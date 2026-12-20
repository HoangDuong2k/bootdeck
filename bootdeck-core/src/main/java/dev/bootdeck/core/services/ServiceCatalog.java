package dev.bootdeck.core.services;

import dev.bootdeck.core.workspace.ComposeFile;
import dev.bootdeck.core.workspace.ComposeService;
import dev.bootdeck.core.workspace.JavaProject;
import dev.bootdeck.core.workspace.Workspace;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** Danh sách service của workspace và các preset bật/tắt nhanh. */
public final class ServiceCatalog {

    private final Workspace workspace;
    private final Map<String, ServiceDef> services;
    private final String primaryProfile;

    private ServiceCatalog(Workspace workspace, Map<String, ServiceDef> services, String primaryProfile) {
        this.workspace = workspace;
        this.services = services;
        this.primaryProfile = primaryProfile;
    }

    public static ServiceCatalog of(Workspace ws) {
        Map<String, ServiceDef> defs = new LinkedHashMap<>();
        Map<String, Integer> profileCount = new HashMap<>();
        // Compose đầu tiên là chính (thường chỉ có một: infra/docker-compose.yml)
        Optional<ComposeFile> main = ws.composeFiles().stream().findFirst();
        main.ifPresent(cf -> {
            for (ComposeService s : cf.services()) {
                JavaProject project = ws.project(s.name()).orElse(null);
                defs.put(s.name(), new ServiceDef(s.name(), s.profiles().isEmpty(), cf, s, project));
                s.profiles().forEach(p -> profileCount.merge(p, 1, Integer::sum));
            }
        });
        for (JavaProject p : ws.projects()) {
            defs.putIfAbsent(p.name(), new ServiceDef(p.name(), false, null, null, p));
        }
        String primary = profileCount.entrySet().stream().max(Map.Entry.comparingByValue())
                .map(Map.Entry::getKey).orElse(null);
        return new ServiceCatalog(ws, Collections.unmodifiableMap(defs), primary);
    }

    public Workspace workspace() {
        return workspace;
    }

    public List<ServiceDef> all() {
        return List.copyOf(services.values());
    }

    public Optional<ServiceDef> get(String name) {
        return Optional.ofNullable(services.get(name));
    }

    public List<ServiceDef> infra() {
        return services.values().stream().filter(ServiceDef::infra).toList();
    }

    /** Service ứng dụng thuộc profile chính (ví dụ "apps"); bỏ các profile phụ như "scale". */
    public List<ServiceDef> apps() {
        return services.values().stream().filter(s -> !s.infra())
                .filter(s -> s.service() == null || primaryProfile == null || s.profiles().contains(primaryProfile))
                .toList();
    }

    public Optional<ComposeFile> compose() {
        return workspace.composeFiles().stream().findFirst();
    }

    /** Preset: tên → chế độ mong muốn cho mỗi service (service không có trong map thì tắt). */
    public record Preset(String id, String label, Map<String, RunMode> modes) {
    }

    public List<Preset> presets() {
        List<Preset> list = new ArrayList<>();
        Map<String, RunMode> infraOnly = new LinkedHashMap<>();
        infra().forEach(s -> infraOnly.put(s.name(), RunMode.IMAGE));
        if (!infraOnly.isEmpty()) {
            list.add(new Preset("infra", "Chỉ hạ tầng", infraOnly));
        }
        Map<String, RunMode> allImages = new LinkedHashMap<>(infraOnly);
        apps().stream().filter(ServiceDef::canImage).forEach(s -> allImages.put(s.name(), RunMode.IMAGE));
        if (allImages.size() > infraOnly.size()) {
            list.add(new Preset("images", "Toàn bộ từ image", allImages));
        }
        for (ServiceDef dev : apps()) {
            if (!dev.canCode()) {
                continue;
            }
            Map<String, RunMode> m = new LinkedHashMap<>(allImages);
            m.put(dev.name(), RunMode.CODE);
            list.add(new Preset("code:" + dev.name(), "Sửa " + dev.name(), m));
        }
        if (!list.isEmpty()) {
            list.add(new Preset("off", "Tắt tất cả", Map.of()));
        }
        return list;
    }
}
