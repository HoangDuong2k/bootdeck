package dev.bootdeck.core.logs;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Gom lỗi trong log thành nhóm để thấy ngay lỗi nào lặp nhiều nhất.
 *
 * <ul>
 *   <li>Exception: dòng đầu của stack trace Java ({@code com.x.FooException: thông điệp}), nhóm theo service và lớp
 *       exception; ghi lại nguyên nhân gốc từ các dòng {@code Caused by:} theo sau.</li>
 *   <li>Log lỗi: dòng mức ERROR không kèm stack trace, nhóm theo service và logger.</li>
 * </ul>
 */
public final class ErrorTracker implements Consumer<LogLine> {

    private static final int MAX_GROUPS = 500;
    private static final Pattern HEADER = Pattern.compile(
            "^(?:Exception in thread \"[^\"]*\" )?((?:[a-zA-Z_$][\\w$]*\\.)+[A-Z][\\w$]*(?:Exception|Error|Throwable|Failure))(?::\\s*(.*))?$");
    private static final Pattern CAUSED_BY = Pattern.compile(
            "^\\s*Caused by: ((?:[a-zA-Z_$][\\w$]*\\.)+[A-Z][\\w$]*)(?::\\s*(.*))?$");
    private static final Pattern FRAME = Pattern.compile("^\\s+(?:at |\\.\\.\\. \\d+ (?:more|common frames omitted))");
    /** Logger trong dòng log mặc định của Spring Boot: "... --- [app] [thread] c.e.Logger : thông điệp". */
    private static final Pattern SPRING_LOGGER = Pattern.compile("\\]\\s+([\\w.$]+)\\s+:\\s(.*)$");

    private final ReentrantLock lock = new ReentrantLock();
    private final Map<String, Group> groups = new HashMap<>();
    /** Nhóm exception đang đọc dở của mỗi service, để gắn "Caused by" vào. */
    private final Map<String, Group> current = new HashMap<>();
    /** Dòng ERROR vừa đếm của mỗi service: nếu ngay sau là stack trace thì bỏ đếm, tránh một lỗi thành hai nhóm. */
    private final Map<String, String> lastErrorLog = new HashMap<>();

    public static final class Group {
        final String service;
        final String kind;
        final String name;
        long count;
        long firstTime;
        long lastTime;
        long lastSeq;
        String message = "";
        final Map<String, Integer> rootCauses = new LinkedHashMap<>();
        String lastRoot = "";

        Group(String service, String kind, String name) {
            this.service = service;
            this.kind = kind;
            this.name = name;
        }

        Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("service", service);
            m.put("kind", kind);
            m.put("name", name);
            m.put("count", count);
            m.put("firstTime", firstTime);
            m.put("lastTime", lastTime);
            m.put("lastSeq", lastSeq);
            m.put("message", message);
            m.put("rootCause", rootCauses.entrySet().stream().max(Map.Entry.comparingByValue())
                    .map(Map.Entry::getKey).orElse(null));
            return m;
        }
    }

    @Override
    public void accept(LogLine line) {
        if ("bootdeck".equals(line.source())) {
            return;
        }
        String text = line.text();
        lock.lock();
        try {
            Matcher h = HEADER.matcher(text);
            if (h.matches()) {
                String prev = lastErrorLog.remove(line.service());
                if (prev != null) {
                    Group logGroup = groups.get(prev);
                    if (logGroup != null && --logGroup.count <= 0) {
                        groups.remove(prev);
                    }
                }
                Group g = hit(line, "exception", h.group(1), h.group(2));
                current.put(line.service(), g);
                g.lastRoot = "";
                return;
            }
            Group open = current.get(line.service());
            if (open != null) {
                Matcher c = CAUSED_BY.matcher(text);
                if (c.matches()) {
                    // Mỗi "Caused by" sâu hơn thay thế cái trước: cái cuối cùng là nguyên nhân gốc
                    if (!open.lastRoot.isEmpty()) {
                        open.rootCauses.merge(open.lastRoot, -1, Integer::sum);
                        open.rootCauses.remove(open.lastRoot, 0);
                    }
                    open.lastRoot = c.group(1) + (c.group(2) == null ? "" : ": " + shorten(c.group(2), 160));
                    open.rootCauses.merge(open.lastRoot, 1, Integer::sum);
                    return;
                }
                if (FRAME.matcher(text).find() || text.stripLeading().startsWith("Suppressed:")) {
                    return;
                }
                current.remove(line.service());
            }
            lastErrorLog.remove(line.service());
            if ("ERROR".equals(line.level())) {
                Matcher l = SPRING_LOGGER.matcher(text);
                boolean found = l.find();
                String logger = found ? l.group(1) : "(không rõ logger)";
                hit(line, "log", logger, found ? l.group(2) : text);
                lastErrorLog.put(line.service(), key(line.service(), "log", logger));
            }
        } finally {
            lock.unlock();
        }
    }

    private Group hit(LogLine line, String kind, String name, String message) {
        String key = key(line.service(), kind, name);
        Group g = groups.get(key);
        if (g == null) {
            if (groups.size() >= MAX_GROUPS) {
                // Đầy: bỏ nhóm lâu nhất không gặp lại
                groups.values().stream().min(Comparator.comparingLong(x -> x.lastTime))
                        .ifPresent(old -> groups.values().remove(old));
            }
            g = new Group(line.service(), kind, name);
            g.firstTime = line.time();
            groups.put(key, g);
        }
        g.count++;
        g.lastTime = line.time();
        g.lastSeq = line.seq();
        if (message != null && !message.isBlank()) {
            g.message = shorten(message.strip(), 300);
        }
        return g;
    }

    private static String key(String service, String kind, String name) {
        return service + "\u0000" + kind + "\u0000" + name;
    }

    private static String shorten(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }

    /** Các nhóm, nhóm gặp gần nhất trước. */
    public List<Map<String, Object>> snapshot() {
        lock.lock();
        try {
            List<Group> list = new ArrayList<>(groups.values());
            list.sort(Comparator.comparingLong((Group g) -> g.lastTime).reversed());
            return list.stream().map(Group::toMap).toList();
        } finally {
            lock.unlock();
        }
    }

    public void clear() {
        lock.lock();
        try {
            groups.clear();
            current.clear();
            lastErrorLog.clear();
        } finally {
            lock.unlock();
        }
    }
}
