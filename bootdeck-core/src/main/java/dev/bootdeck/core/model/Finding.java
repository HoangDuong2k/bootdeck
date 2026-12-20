package dev.bootdeck.core.model;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Một phát hiện của Doctor.
 *
 * @param code     mã luật, ví dụ {@code JDK-003}
 * @param severity mức độ
 * @param subject  đối tượng bị kiểm tra (cổng, tên dự án...), để phân biệt nhiều phát hiện cùng mã; có thể rỗng
 * @param title    một câu mô tả
 * @param details  các dòng bằng chứng
 * @param fix      cách sửa, có thể {@code null}
 */
public record Finding(String code, Severity severity, String subject, String title, List<String> details, Fix fix) {

    public Finding {
        Objects.requireNonNull(code);
        Objects.requireNonNull(severity);
        subject = subject == null ? "" : subject;
        details = details == null ? List.of() : List.copyOf(details);
    }

    public static Finding of(String code, Severity severity, String subject, String title, List<String> details) {
        return new Finding(code, severity, subject, title, details, null);
    }

    public Finding withFix(Fix newFix) {
        return new Finding(code, severity, subject, title, details, newFix);
    }

    /** Định danh ổn định giữa các lần quét, dùng để gọi nút sửa từ giao diện. */
    public String id() {
        return subject.isEmpty() ? code : code + ":" + subject;
    }

    public Map<String, Object> toMap() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id());
        m.put("code", code);
        m.put("severity", severity.name());
        m.put("subject", subject);
        m.put("title", title);
        m.put("details", details);
        m.put("fix", fix == null ? null : fix.toMap());
        return m;
    }
}
