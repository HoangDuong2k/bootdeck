package dev.bootdeck.core.logs;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Rút mức log và trace id từ một dòng log văn bản hoặc JSON. */
public final class LogParser {

    private static final Pattern ANSI = Pattern.compile("\u001B\\[[0-9;?]*[ -/]*[@-~]");
    private static final Pattern LEVEL = Pattern.compile("\\b(TRACE|DEBUG|INFO|WARN|WARNING|ERROR|FATAL)\\b");
    private static final Pattern JSON_LEVEL = Pattern.compile("\"(?:level|log\\.level|severity)\"\\s*:\\s*\"(\\w+)\"");
    private static final Pattern[] TRACE = {
            // Spring Boot 3+/4 mặc định: [app,traceId,spanId] hoặc [traceId,spanId] hoặc [traceId-spanId]
            Pattern.compile("\\[[\\w.-]*,([0-9a-f]{16,32}),[0-9a-f]{16}]"),
            Pattern.compile("\\[([0-9a-f]{32})[-,][0-9a-f]{16}]"),
            Pattern.compile("(?i)\\btrace[_.-]?id[\"']?\\s*[=:]\\s*[\"']?([0-9a-f]{16,32})"),
            Pattern.compile("\\btraceparent[\"']?\\s*[=:]\\s*[\"']?00-([0-9a-f]{32})-")
    };

    private LogParser() {
    }

    public static String stripAnsi(String s) {
        return s.indexOf('\u001B') < 0 ? s : ANSI.matcher(s).replaceAll("");
    }

    public static String level(String line) {
        Matcher j = JSON_LEVEL.matcher(line);
        if (j.find()) {
            return normalize(j.group(1));
        }
        // Chỉ xét phần đầu dòng: mức log luôn nằm gần đầu, tránh bắt nhầm chữ ERROR trong nội dung
        Matcher m = LEVEL.matcher(line.length() > 160 ? line.substring(0, 160) : line);
        return m.find() ? normalize(m.group(1)) : "";
    }

    public static String traceId(String line) {
        for (Pattern p : TRACE) {
            Matcher m = p.matcher(line);
            if (m.find()) {
                return m.group(1).toLowerCase();
            }
        }
        return "";
    }

    private static String normalize(String level) {
        String l = level.toUpperCase();
        return switch (l) {
            case "WARNING" -> "WARN";
            case "FATAL", "SEVERE", "CRITICAL" -> "ERROR";
            case "TRACE", "DEBUG", "INFO", "WARN", "ERROR" -> l;
            default -> "";
        };
    }
}
