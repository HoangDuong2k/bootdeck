package dev.bootdeck.core.util;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.Charset;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/** Chạy một lệnh ngắn, có giới hạn thời gian, gom stdout và stderr. */
public final class ProcessRunner {

    private static final File NULL_FILE = new File(System.getProperty("os.name", "").startsWith("Windows") ? "NUL" : "/dev/null");
    private static final Charset NATIVE = nativeCharset();

    private ProcessRunner() {
    }

    public record Result(int exitCode, String output, boolean timedOut) {
        public boolean ok() {
            return !timedOut && exitCode == 0;
        }

        public String firstLine() {
            String s = output.strip();
            int nl = s.indexOf('\n');
            return (nl < 0 ? s : s.substring(0, nl)).strip();
        }
    }

    public static Result run(Duration timeout, List<String> command) {
        return run(timeout, null, command);
    }

    public static Result run(Duration timeout, Path workDir, List<String> command) {
        return run(timeout, workDir, command, NATIVE);
    }

    /** Như {@link #run(Duration, Path, List)} nhưng đọc đầu ra theo bảng mã cho trước (ví dụ UTF-8 từ docker exec). */
    public static Result run(Duration timeout, Path workDir, List<String> command, Charset charset) {
        return run(timeout, workDir, command, charset, null);
    }

    /**
     * Chạy lệnh và ghi {@code stdin} (UTF-8) vào đầu vào của nó. Dùng để gửi script cho {@code docker exec -i ... sh -s}:
     * trên Windows, Java không thoát dấu nháy kép bên trong tham số dòng lệnh nên script phức tạp không truyền qua
     * tham số được an toàn.
     */
    public static Result run(Duration timeout, Path workDir, List<String> command, Charset charset, String stdin) {
        Process p;
        try {
            ProcessBuilder pb = new ProcessBuilder(command).redirectErrorStream(true);
            if (stdin == null) {
                pb.redirectInput(NULL_FILE);
            }
            if (workDir != null) {
                pb.directory(workDir.toFile());
            }
            p = pb.start();
        } catch (IOException e) {
            return new Result(-1, e.getMessage() == null ? "" : e.getMessage(), false);
        }
        if (stdin != null) {
            Process proc = p;
            Thread.ofVirtual().start(() -> {
                try (var w = proc.getOutputStream()) {
                    w.write(stdin.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                } catch (IOException e) {
                    // tiến trình đã thoát
                }
            });
        }
        InputStream in = p.getInputStream();
        CompletableFuture<byte[]> out = new CompletableFuture<>();
        Thread.ofVirtual().start(() -> {
            try {
                out.complete(in.readAllBytes());
            } catch (IOException e) {
                out.complete(new byte[0]);
            }
        });
        try {
            if (!p.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
                p.descendants().forEach(ProcessHandle::destroyForcibly);
                p.destroyForcibly();
                return new Result(-1, "", true);
            }
            byte[] bytes = out.get(2, TimeUnit.SECONDS);
            return new Result(p.exitValue(), new String(bytes, charset), false);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            p.destroyForcibly();
            return new Result(-1, "", true);
        } catch (Exception e) {
            return new Result(p.exitValue(), "", false);
        }
    }

    private static Charset nativeCharset() {
        try {
            return Charset.forName(System.getProperty("native.encoding", "UTF-8"));
        } catch (Exception e) {
            return Charset.defaultCharset();
        }
    }
}
