package dev.bootdeck.core.workspace;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Một service trong docker-compose.yml.
 *
 * @param name        tên service
 * @param image       image (đã thay giá trị mặc định của biến), có thể {@code null} nếu build tại chỗ
 * @param ports       cổng được publish ra máy
 * @param profiles    profile cần bật; rỗng nghĩa là luôn chạy với {@code docker compose up}
 * @param aliases     tên khác trong mạng compose (networks.*.aliases)
 * @param environment biến môi trường khai báo trong compose (giá trị chưa thay biến)
 * @param dependsOn   các service phụ thuộc
 */
public record ComposeService(String name, String image, List<PortMapping> ports, List<String> profiles,
                             List<String> aliases, Map<String, String> environment, List<String> dependsOn) {

    public record PortMapping(int host, int container) {
    }

    /** Các tên máy mà container khác dùng để gọi service này. */
    public List<String> hostnames() {
        List<String> all = new java.util.ArrayList<>();
        all.add(name);
        all.addAll(aliases);
        return all;
    }

    public Map<String, Object> toMap() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", name);
        m.put("image", image);
        m.put("ports", ports.stream().map(p -> p.host() + ":" + p.container()).toList());
        m.put("profiles", profiles);
        return m;
    }
}
