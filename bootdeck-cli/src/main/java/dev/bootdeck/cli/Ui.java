package dev.bootdeck.cli;

import dev.bootdeck.app.AppServer;

import java.io.IOException;
import java.net.BindException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CountDownLatch;

/** Lệnh {@code bootdeck ui}: chạy giao diện web ở máy tới khi bấm Ctrl+C. */
final class Ui {

    private Ui() {
    }

    static int start(List<String> args, Console console) throws IOException {
        boolean noBrowser = args.remove("--no-browser");
        String portArg = Main.option(args, "--port");
        int port;
        try {
            port = portArg == null ? 7070 : Integer.parseInt(portArg);
        } catch (NumberFormatException e) {
            throw new Main.UsageException("--port cần một số");
        }
        Path dir = Main.directory(args);

        AppServer server;
        try {
            server = AppServer.start(dir, port);
        } catch (BindException e) {
            console.out.println("Cổng " + port + " đang bận, dùng cổng ngẫu nhiên.");
            server = AppServer.start(dir, 0);
        }
        AppServer s = server;
        CountDownLatch stop = new CountDownLatch(1);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            s.close();
            stop.countDown();
        }));
        console.out.println("Bootdeck đang chạy cho " + dir);
        console.out.println("Mở: " + s.url());
        console.out.println("Bấm Ctrl+C để tắt (các service Bootdeck chạy từ code cũng sẽ tắt theo).");
        if (!noBrowser) {
            openBrowser(s.url());
        }
        try {
            stop.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return 0;
    }

    /** Lượt chạy huấn luyện cho AOT cache: đi qua những đường mã nóng nhất (quét, Doctor, máy chủ, trang tĩnh). */
    static int train(List<String> args, Console console) throws IOException {
        Path dir = Main.directory(args);
        Main.run(new String[] {"check", dir.toString(), "--fail-on", "never", "--verbose"});
        Main.run(new String[] {"check", dir.toString(), "--json", "--fail-on", "never"});
        try (AppServer s = AppServer.start(dir, 0)) {
            HttpClient http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
            String base = "http://127.0.0.1:" + s.port();
            String token = s.url().substring(s.url().indexOf("t=") + 2);
            String cookie = http.send(HttpRequest.newBuilder(URI.create(base + "/?t=" + token)).build(),
                    HttpResponse.BodyHandlers.discarding()).headers().firstValue("Set-Cookie").orElse("").split(";")[0];
            for (String p : List.of("/", "/app.js", "/app.css", "/api/info", "/api/doctor", "/api/services", "/api/logs?after=0")) {
                http.send(HttpRequest.newBuilder(URI.create(base + p)).header("Cookie", cookie).build(),
                        HttpResponse.BodyHandlers.discarding());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return 0;
    }

    private static void openBrowser(String url) {
        String os = System.getProperty("os.name", "").toLowerCase();
        List<String> cmd = os.startsWith("windows") ? List.of("rundll32", "url.dll,FileProtocolHandler", url)
                : os.contains("mac") ? List.of("open", url) : List.of("xdg-open", url);
        try {
            new ProcessBuilder(cmd).start();
        } catch (IOException e) {
            // không mở được: người dùng tự mở đường dẫn đã in
        }
    }
}
