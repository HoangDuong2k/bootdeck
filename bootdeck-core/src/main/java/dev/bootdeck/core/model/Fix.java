package dev.bootdeck.core.model;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Cách sửa cho một phát hiện.
 *
 * @param label  chữ trên nút, ví dụ "Đổi JAVA_HOME sang JDK 25"
 * @param hint   lệnh hoặc thao tác tay tương đương, để người dùng tự làm khi không dùng giao diện
 * @param action hành động máy làm được, {@code null} nếu chỉ có hướng dẫn
 */
public record Fix(String label, String hint, Action action) {

    public static Fix manual(String label, String hint) {
        return new Fix(label, hint, null);
    }

    public Map<String, Object> toMap() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("label", label);
        m.put("hint", hint);
        m.put("action", action == null ? null : action.toMap());
        return m;
    }

    /**
     * Hành động trong danh sách cố định mà ứng dụng được phép làm. Tham số luôn được kiểm tra lại trước khi chạy.
     */
    public record Action(Type type, Map<String, String> params) {

        public Action {
            params = Map.copyOf(params);
        }

        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("type", type.name());
            m.put("params", new LinkedHashMap<>(params));
            return m;
        }
    }

    public enum Type {
        /** Đặt biến JAVA_HOME mức người dùng. Tham số: {@code path}, phải là một JDK đã cài. */
        SET_JAVA_HOME,
        /** Dừng một container. Tham số: {@code container}. */
        DOCKER_STOP,
        /** Mở Docker Desktop. */
        START_DOCKER_DESKTOP,
        /** Chép .env.example thành .env. Tham số: {@code example}. */
        COPY_ENV_EXAMPLE
    }
}
