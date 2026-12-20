package dev.bootdeck.cli;

import dev.bootdeck.core.check.Doctor;
import dev.bootdeck.core.check.DoctorReport;
import dev.bootdeck.core.machine.LocalMachine;
import dev.bootdeck.core.model.Severity;
import dev.bootdeck.core.util.Json;
import dev.bootdeck.core.workspace.Workspace;
import dev.bootdeck.core.workspace.WorkspaceScanner;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Điểm vào của Bootdeck.
 *
 * <pre>
 * bootdeck check [thư mục] [--json] [--fail-on error|warn|never] [--verbose] [--no-color]
 * bootdeck ui    [thư mục] [--port 7070] [--no-browser]
 * </pre>
 */
public final class Main {

    static final String USAGE = """
            Bootdeck: kiểm tra môi trường và điều phối service cho dự án Java Spring.

            Cách dùng:
              bootdeck check [thư mục] [tuỳ chọn]   Đối chiếu dự án với máy, báo lỗi và cách sửa
              bootdeck ui [thư mục] [tuỳ chọn]      Mở giao diện web (Doctor, Services, Logs)
              bootdeck --version

            Tuỳ chọn của check:
              --json               In kết quả dạng JSON (cho CI hoặc công cụ khác)
              --fail-on <mức>      Trả mã thoát 1 khi có phát hiện từ mức này: error (mặc định), warn, never
              --verbose            In cả chi tiết của các mục OK
              --no-color           Không tô màu

            Tuỳ chọn của ui:
              --port <cổng>        Cổng giao diện, mặc định 7070
              --no-browser         Không tự mở trình duyệt

            Mã thoát: 0 ổn · 1 có phát hiện từ mức --fail-on · 2 sai cách dùng
            """;

    private Main() {
    }

    public static void main(String[] args) {
        System.exit(run(args));
    }

    static int run(String[] args) {
        List<String> rest = new ArrayList<>(List.of(args));
        boolean noColor = rest.remove("--no-color");
        Console console = Console.open(!noColor);
        if (rest.isEmpty() || rest.contains("-h") || rest.contains("--help") || rest.getFirst().equals("help")) {
            console.out.print(USAGE);
            return rest.isEmpty() ? 2 : 0;
        }
        if (rest.contains("--version") || rest.contains("-v")) {
            String v = Main.class.getPackage().getImplementationVersion();
            console.out.println("bootdeck " + (v == null ? "dev" : v) + " · Java " + Runtime.version());
            return 0;
        }
        String command = rest.removeFirst();
        try {
            return switch (command) {
                case "check" -> check(rest, console);
                case "ui" -> Ui.start(rest, console);
                case "train" -> Ui.train(rest, console); // ẩn: lượt chạy để ghi AOT cache khi đóng gói
                default -> usageError(console, "Lệnh không hợp lệ: " + command);
            };
        } catch (UsageException e) {
            return usageError(console, e.getMessage());
        } catch (IOException e) {
            console.out.println("Lỗi: " + e.getMessage());
            return 2;
        }
    }

    private static int check(List<String> args, Console console) throws IOException {
        boolean json = args.remove("--json");
        boolean verbose = args.remove("--verbose");
        Severity failOn = Severity.ERROR;
        String failOnArg = option(args, "--fail-on");
        if (failOnArg != null) {
            failOn = switch (failOnArg.toLowerCase(Locale.ROOT)) {
                case "error" -> Severity.ERROR;
                case "warn", "warning" -> Severity.WARN;
                case "never", "none" -> null;
                default -> throw new UsageException("--fail-on nhận error, warn hoặc never");
            };
        }
        Path dir = directory(args);

        Workspace ws = new WorkspaceScanner().scan(dir);
        DoctorReport report = Doctor.standard().run(ws, new LocalMachine());
        if (json) {
            console.out.println(Json.write(report.toMap()));
        } else {
            new TextReport(console.out, console.color, verbose).print(report);
        }
        return failOn != null && report.hasAtLeast(failOn) ? 1 : 0;
    }

    static Path directory(List<String> args) {
        for (String a : args) {
            if (a.startsWith("--")) {
                throw new UsageException("Tuỳ chọn không hợp lệ: " + a);
            }
        }
        if (args.size() > 1) {
            throw new UsageException("Chỉ nhận một thư mục");
        }
        return args.isEmpty() ? Path.of("").toAbsolutePath() : Path.of(args.getFirst()).toAbsolutePath();
    }

    /** Lấy và xoá "--tên giá-trị" hoặc "--tên=giá-trị" khỏi danh sách. */
    static String option(List<String> args, String name) {
        for (int i = 0; i < args.size(); i++) {
            String a = args.get(i);
            if (a.equals(name)) {
                if (i + 1 >= args.size()) {
                    throw new UsageException(name + " cần một giá trị");
                }
                args.remove(i);
                return args.remove(i);
            }
            if (a.startsWith(name + "=")) {
                args.remove(i);
                return a.substring(name.length() + 1);
            }
        }
        return null;
    }

    private static int usageError(Console console, String message) {
        console.out.println(message);
        console.out.println("Xem: bootdeck --help");
        return 2;
    }

    static final class UsageException extends RuntimeException {
        UsageException(String message) {
            super(message);
        }
    }
}
