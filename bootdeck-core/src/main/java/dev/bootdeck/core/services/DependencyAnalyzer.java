package dev.bootdeck.core.services;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Tìm những cuộc gọi giữa service sẽ hỏng với tổ hợp chế độ chạy hiện tại. Container gọi nhau bằng tên service trong
 * compose (đọc từ biến môi trường và depends_on); nếu service được gọi đang chạy ngoài Docker hoặc đang tắt thì cuộc
 * gọi đó hỏng.
 */
public final class DependencyAnalyzer {

    /** Tên máy trong giá trị biến: đầu chuỗi, sau "//" hoặc "@", và theo sau là ":cổng", "/" hoặc hết chuỗi. */
    private static final Pattern HOST = Pattern.compile("(?:^|//|@)([A-Za-z0-9][A-Za-z0-9_.-]*)(?=:\\d|/|$)");

    /**
     * @param from     service gọi
     * @param to       service bị gọi
     * @param via      bằng chứng: "TICKET2H_COREAPI_BASEURL=http://core:8080" hoặc "depends_on"
     * @param problem  "outside" (bị gọi đang chạy ngoài Docker) hoặc "off" (đang tắt)
     * @param message  câu cảnh báo
     */
    public record Warning(String from, String to, String via, String problem, String message) {
        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("from", from);
            m.put("to", to);
            m.put("via", via);
            m.put("problem", problem);
            m.put("message", message);
            return m;
        }
    }

    private DependencyAnalyzer() {
    }

    public static List<Warning> analyze(ServiceCatalog catalog, Map<String, RunMode> modes) {
        Map<String, String> hostToService = new HashMap<>();
        for (ServiceDef s : catalog.all()) {
            if (s.service() != null) {
                for (String h : s.service().hostnames()) {
                    hostToService.putIfAbsent(h, s.name());
                }
            }
        }
        List<Warning> out = new ArrayList<>();
        for (ServiceDef caller : catalog.all()) {
            if (caller.service() == null || modes.getOrDefault(caller.name(), RunMode.OFF) != RunMode.IMAGE) {
                continue;
            }
            Map<String, String> seen = new LinkedHashMap<>();
            caller.service().environment().forEach((key, value) -> {
                Matcher m = HOST.matcher(value == null ? "" : value);
                while (m.find()) {
                    String target = hostToService.get(m.group(1));
                    if (target != null && !target.equals(caller.name())) {
                        seen.putIfAbsent(target, key + "=" + value);
                    }
                }
            });
            for (String dep : caller.service().dependsOn()) {
                seen.putIfAbsent(dep, "depends_on");
            }
            seen.forEach((target, via) -> {
                RunMode tm = modes.getOrDefault(target, RunMode.OFF);
                if (tm.outsideDocker()) {
                    out.add(new Warning(caller.name(), target, via, "outside",
                            caller.name() + " gọi " + target + " bằng tên trong Docker, nhưng " + target
                                    + " đang chạy ngoài Docker nên cuộc gọi này sẽ hỏng"));
                } else if (tm == RunMode.OFF) {
                    out.add(new Warning(caller.name(), target, via, "off",
                            caller.name() + " cần " + target + ", nhưng " + target + " đang tắt"));
                }
            });
        }
        return out;
    }
}
