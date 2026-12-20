package dev.bootdeck.core.model;

/** Mức độ của một phát hiện. Thứ tự khai báo là thứ tự ưu tiên khi hiển thị. */
public enum Severity {
    ERROR("Lỗi"),
    WARN("Cảnh báo"),
    INFO("Thông tin"),
    OK("OK");

    private final String label;

    Severity(String label) {
        this.label = label;
    }

    public String label() {
        return label;
    }

    public boolean atLeast(Severity other) {
        return ordinal() <= other.ordinal();
    }
}
