package dev.bootdeck.core.services;

/** Service đang chạy bằng cách nào. */
public enum RunMode {
    /** Không chạy. */
    OFF,
    /** Chạy trong Docker từ image (docker compose). */
    IMAGE,
    /** Chạy từ mã nguồn bằng mvnw/gradlew do Bootdeck khởi động. */
    CODE,
    /** Cổng đang có người nghe nhưng không phải do Bootdeck hay compose khởi động (thường là IntelliJ). */
    EXTERNAL;

    /** Chạy ngoài Docker: container khác không gọi được bằng tên service. */
    public boolean outsideDocker() {
        return this == CODE || this == EXTERNAL;
    }
}
