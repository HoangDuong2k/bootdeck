# Bootdeck

Công cụ nhỏ cho lúc phát triển dự án Java Spring trên máy cá nhân. Nó làm ba việc:

1. **Doctor**: đối chiếu dự án với máy và báo lỗi kèm cách sửa. Ví dụ: JDK không khớp, Gradle quá cũ, Docker chưa chạy, cổng bị chiếm, thiếu `.env`.
2. **Services**: bật/tắt từng service trong `docker-compose`, chuyển một service giữa chạy **từ image** và chạy **từ code**, và cảnh báo khi phụ thuộc giữa các service bị hỏng.
3. **Logs**: gộp log của mọi service (container và tiến trình chạy từ code) vào một màn hình, lọc theo service, mức log, chữ và **traceId**.

Bootdeck chỉ đọc dự án. Nó không sửa file nào của dự án, trừ khi bạn bấm nút sửa (ví dụ "Tạo .env từ mẫu").

## Dùng nhanh

```powershell
# Kiểm tra một dự án trong terminal (dùng được trong CI: mã thoát 1 khi có lỗi)
dist\bootdeck\bootdeck.exe check "D:\My projects\ticket2h"

# Mở giao diện web
dist\bootdeck\bootdeck.exe ui "D:\My projects\ticket2h"
```

Lệnh `ui` in ra một đường dẫn có mã bí mật và tự mở trình duyệt. Bấm Ctrl+C trong terminal để tắt; các service Bootdeck đã chạy từ code sẽ tắt theo. Container thì vẫn chạy, tắt bằng preset "Tắt tất cả".

Muốn gõ `bootdeck` ở mọi nơi, hãy thêm thư mục `dist\bootdeck` vào biến môi trường PATH của người dùng.

### Tuỳ chọn

| Lệnh | Tuỳ chọn |
|---|---|
| `check [thư mục]` | `--json` · `--fail-on error\|warn\|never` · `--verbose` · `--no-color` |
| `ui [thư mục]` | `--port 7070` (bận thì tự chọn cổng khác) · `--no-browser` |

Mã thoát: `0` ổn · `1` có phát hiện từ mức `--fail-on` · `2` sai cách dùng.

## Những gì Doctor kiểm tra

| Mã | Nội dung |
|---|---|
| JDK-001…006 | Có JDK không, JAVA_HOME trỏ đúng chưa, JDK có đủ mới cho `release`/`java.version` của dự án không, JAVA_HOME trong terminal có khác giá trị đã lưu không |
| JDK-005 | SDK của dự án trong IntelliJ (`.idea/misc.xml`) thấp hơn mức dự án cần |
| BUILD-001…004 | Thiếu Maven/Gradle wrapper, phiên bản Gradle không hỗ trợ JDK đang dùng |
| DOCKER-001/002 | Dự án cần Docker (compose, Testcontainers) nhưng Docker Engine chưa chạy |
| PORT-001/002 | Hai service trùng cổng, hoặc cổng mà workspace cần đang bị tiến trình khác chiếm |
| ENV-001…003 | Thiếu `.env`, hoặc `.env` thiếu biến so với `.env.example`. **Chỉ đọc tên biến, không bao giờ đọc giá trị.** |
| TRACE-001/002 | Service Spring chưa ghi traceId vào log: gợi ý đúng dependency theo bản Spring Boot (Boot 4: `spring-boot-starter-opentelemetry`, Boot 3: `micrometer-tracing-bridge-otel`). Dùng Kafka thì nhắc bật `observation-enabled` để trace đi qua message |
| RES-001…003 | Ổ chứa dữ liệu Docker sắp đầy, Docker giữ nhiều dung lượng có thể dọn (build cache, image không dùng), RAM cấp cho Docker/WSL ít hơn mức workspace cần (ước tính theo từng image) |

Các nút sửa chỉ làm một số việc cố định: đặt JAVA_HOME, dừng container chiếm cổng, mở Docker Desktop, tạo `.env` từ mẫu (không bao giờ ghi đè file đã có).

## Services

- Danh sách service lấy từ `docker-compose.yml` (kể cả `profiles`, anchor `<<: *x`, `depends_on`). Service có dự án Java cùng tên thì chạy được từ code.
- Các chế độ: **Tắt** · **Image** (`docker compose up`) · **Code** (`mvnw spring-boot:run` hoặc `gradlew bootRun`, dùng JAVA_HOME đã lưu và `SPRING_PROFILES_ACTIVE` lấy từ compose).
- **Ngoài Bootdeck** nghĩa là cổng đang do một tiến trình Java bạn tự chạy (ví dụ từ IntelliJ) giữ. Bootdeck chỉ hiển thị, không đụng vào.
- Preset dựng sẵn: *Chỉ hạ tầng*, *Toàn bộ từ image*, *Sửa &lt;service&gt;* (mọi thứ từ image, riêng service đó từ code), *Tắt tất cả*.
- Cột **Mở nhanh**: Swagger UI và Health của service Spring (đọc `springdoc.swagger-ui.path`, `management.server.port`…), giao diện của hạ tầng quen thuộc (Mailpit, RabbitMQ, Kafka UI…), trang web của service front-end.
- **Mức log**: đổi mức log của từng logger khi service đang chạy, không cần khởi động lại. Bootdeck thử `/actuator/loggers` trước; nếu endpoint này không mở (ticket2h chỉ mở `health,info`) thì dùng JMX qua Attach API với service chạy từ code. Để làm được việc này, Bootdeck bật `SPRING_JMX_ENABLED` khi chạy từ code, không sửa dự án. Mức đã đổi mất khi service khởi động lại.
- **Thông báo Windows** khi service chạy từ code đã sẵn sàng, khi health chuyển sang lỗi, khi khoẻ lại, và khi container hoặc tiến trình dừng ngoài ý muốn. Bật/tắt trong **Cài đặt**. Thông báo hiện dưới tên "Windows PowerShell".
- Cảnh báo phụ thuộc: khi service A gọi B qua tên trong Docker (ví dụ `http://core:8080`) mà B đang tắt, hoặc B đang chạy ngoài Docker (từ code), thì cuộc gọi sẽ hỏng. Bootdeck chỉ ra biến môi trường gây ra vấn đề.

## Logs và traceId

Log của container được theo dõi bằng `docker logs -f`, còn log của tiến trình chạy từ code được đọc trực tiếp. Bộ nhớ giữ 20.000 dòng gần nhất. Trên màn Logs:

- Bấm tên service để ẩn hoặc hiện; bấm đúp để chỉ xem service đó.
- Bấm vào một traceId trong dòng log để chỉ xem các dòng cùng trace.
- Stack trace được thu gọn thành một dòng "▸ N dòng stack" ngay dưới exception, bấm để mở.
- Nút **Lỗi (N)**: gom lỗi theo loại exception (kèm nguyên nhân gốc `Caused by`) hoặc theo logger của dòng ERROR, đếm số lần và thời điểm gần nhất. Bấm một dòng để lọc log theo lỗi đó.
- **Xuất**: tải các dòng khớp bộ lọc đang chọn (service, mức, chữ, trace) trong 15 phút, 1 giờ, hôm nay hoặc toàn bộ, thành file `.log`.
- **Lưu log ra đĩa** (bật sẵn, tắt được trong Cài đặt): log được ghi vào `%LOCALAPPDATA%\Bootdeck\workspaces\<tên>-<mã>\logs\<ngày>.jsonl`, giữ 7 ngày và tối đa 500 MB. Mở lại Bootdeck thì 10.000 dòng gần nhất được nạp lại, và log container được đọc tiếp từ chỗ đã dừng nên không bị lặp. Lưu ý: log có thể chứa dữ liệu nhạy cảm, chỉ nằm trên máy này.

TraceId được nhận ra ở các dạng `[app,traceId,spanId]` (Spring Boot với Micrometer Tracing), `traceId=…`, `"traceId":"…"` (log JSON) và `traceparent`. Service phải tự ghi traceId vào log: Doctor (TRACE-001) chỉ ra dependency cần thêm. Riêng ticket2h hiện chưa có, nên phần lọc theo trace chưa có dữ liệu.

## Kafka

Tab Kafka chỉ hiện khi docker-compose có Kafka. Bootdeck dùng chính công cụ dòng lệnh có sẵn trong container (`docker exec`), nên không thêm thư viện Kafka vào Bootdeck.

- Topic: số partition và số message còn giữ.
- Consumer group: đang chạy hay không, lag tổng và lag theo từng topic.
- Bấm một topic để xem tối đa 30 message mới nhất (key, partition, offset, thời gian; JSON được định dạng lại). Chỉ đọc, không commit offset, không ảnh hưởng consumer của bạn.

## Migration

Tab Migration so migration trong mã nguồn (Flyway `db/migration`, hoặc changelog của Liquibase) với bảng lịch sử trong database. Kết quả chia thành các nhóm: chưa chạy, chạy lỗi, đã chạy nhưng file bị sửa (checksum khác, Flyway sẽ báo lỗi validate), có trong database nhưng không còn trong mã (thường do đổi nhánh), phiên bản thấp hơn bản đã chạy. Truy vấn chạy bằng `psql`/`mysql` trong container database, dùng tài khoản của container, nên Bootdeck không đọc mật khẩu nào. Hỗ trợ PostgreSQL và MySQL/MariaDB chạy trong docker-compose.

## Bảo mật

- Máy chủ chỉ nghe ở `127.0.0.1` và từ chối header Host lạ, để chống DNS rebinding.
- Lần vào đầu tiên cần mã bí mật in trong terminal. Sau đó trình duyệt giữ cookie `HttpOnly; SameSite=Strict`.
- Mọi yêu cầu thay đổi (POST) phải có header `X-Bootdeck`, nên trang web khác không gửi thay bạn được.
- Hành động chỉ nằm trong danh sách cố định. Mọi tham số được kiểm tra lại ở máy chủ, trước khi sửa thì quét lại.
- Giá trị trong `.env` không bao giờ được đọc vào báo cáo.

## Hiệu năng

Đo trên máy này (Windows 10) với workspace ticket2h:

| | |
|---|---|
| Dung lượng bản đóng gói | ~63 MB (gồm runtime Java rút gọn, không cần cài Java) |
| File jar | ~490 KB, chỉ một thư viện ngoài (snakeyaml-engine) |
| `ui` sẵn sàng | ~0,3 giây |
| RAM khi chạy `ui` | ~62 MB |
| `check` ticket2h | ~0,37 giây (phần lớn là chờ `docker`, `netstat`, `reg`) |

Các lựa chọn giúp nhẹ: dùng máy chủ HTTP có sẵn trong JDK (không dùng Spring Boot), giao diện HTML/JS thuần (không cần bước build), virtual thread, AOT cache của Java 25, `SerialGC` và heap tối đa 256 MB.

## Build

Cần JDK 25 (JAVA_HOME).

```powershell
.\mvnw.cmd package                 # build + chạy test → bootdeck-cli\target\bootdeck.jar
.\scripts\package.ps1              # bản chạy độc lập → dist\bootdeck\bootdeck.exe
```

Chạy bằng jar: `java --enable-native-access=ALL-UNNAMED -jar bootdeck-cli\target\bootdeck.jar check`.

### Cấu trúc

```
bootdeck-core   quét workspace, các luật Doctor, danh mục service, phân tích phụ thuộc, phân tích log
bootdeck-app    máy chủ web, điều phối service (Supervisor), thực thi nút sửa, giao diện (resources/ui)
bootdeck-cli    điểm vào: lệnh check / ui
```
