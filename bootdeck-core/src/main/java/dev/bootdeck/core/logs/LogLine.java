package dev.bootdeck.core.logs;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Một dòng log đã chuẩn hoá.
 *
 * @param seq     số thứ tự tăng dần trong phiên Bootdeck
 * @param time    thời điểm nhận (epoch millis)
 * @param service tên service
 * @param source  "image" hoặc "code"
 * @param level   TRACE/DEBUG/INFO/WARN/ERROR, rỗng nếu không đọc được
 * @param traceId trace id nếu dòng có, rỗng nếu không
 * @param text    nội dung, đã bỏ mã màu ANSI
 */
public record LogLine(long seq, long time, String service, String source, String level, String traceId, String text) {

    public Map<String, Object> toMap() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("seq", seq);
        m.put("time", time);
        m.put("service", service);
        m.put("source", source);
        m.put("level", level);
        m.put("traceId", traceId);
        m.put("text", text);
        return m;
    }
}
