package dev.bootdeck.app;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AppServerTest {

    @TempDir
    Path dir;
    AppServer server;
    final HttpClient http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();

    @org.junit.jupiter.api.BeforeAll
    static void isolateData(@TempDir Path data) {
        // Không ghi cài đặt và log của test vào thư mục dữ liệu thật của người dùng
        System.setProperty("bootdeck.data", data.toString());
    }

    @BeforeEach
    void start() throws IOException {
        server = AppServer.start(dir, 0);
    }

    @AfterEach
    void stop() {
        server.close();
    }

    private String base() {
        return "http://127.0.0.1:" + server.port();
    }

    private HttpResponse<String> get(String path, String cookie) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(base() + path));
        if (cookie != null) {
            b.header("Cookie", cookie);
        }
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private String login() throws Exception {
        String token = server.url().substring(server.url().indexOf("t=") + 2);
        HttpResponse<String> r = get("/?t=" + token, null);
        assertEquals(302, r.statusCode());
        String setCookie = r.headers().firstValue("Set-Cookie").orElseThrow();
        assertTrue(setCookie.contains("HttpOnly") && setCookie.contains("SameSite=Strict"));
        return setCookie.substring(0, setCookie.indexOf(';'));
    }

    @Test
    void apiNeedsSessionCookie() throws Exception {
        assertEquals(401, get("/api/info", null).statusCode());
        assertEquals(401, get("/api/info", "bootdeck=sai").statusCode());
        assertEquals(403, get("/?t=sai", null).statusCode());
        assertEquals(200, get("/api/info", login()).statusCode());
    }

    @Test
    void staticFilesServedWithoutPathTraversal() throws Exception {
        HttpResponse<String> index = get("/", null);
        assertEquals(200, index.statusCode());
        assertTrue(index.body().contains("Bootdeck"));
        assertTrue(index.headers().firstValue("Content-Security-Policy").isPresent());
        assertEquals(404, get("/..%2Fpom.xml", null).statusCode());
        assertEquals(404, get("/x/app.js", null).statusCode());
    }

    @Test
    void postNeedsCustomHeader() throws Exception {
        String cookie = login();
        HttpRequest noHeader = HttpRequest.newBuilder(URI.create(base() + "/api/presets/apply?id=off"))
                .header("Cookie", cookie).POST(HttpRequest.BodyPublishers.noBody()).build();
        assertEquals(403, http.send(noHeader, HttpResponse.BodyHandlers.ofString()).statusCode());

        HttpRequest unknown = HttpRequest.newBuilder(URI.create(base() + "/api/presets/apply?id=khong-co"))
                .header("Cookie", cookie).header("X-Bootdeck", "1").POST(HttpRequest.BodyPublishers.noBody()).build();
        HttpResponse<String> r = http.send(unknown, HttpResponse.BodyHandlers.ofString());
        assertEquals(400, r.statusCode());
        assertTrue(r.body().contains("Không có preset"));
    }

    @Test
    void foreignHostHeaderRejected() throws Exception {
        // Chống DNS rebinding: tên miền lạ trỏ về 127.0.0.1 vẫn bị từ chối
        try (Socket s = new Socket("127.0.0.1", server.port())) {
            OutputStream out = s.getOutputStream();
            out.write(("GET / HTTP/1.1\r\nHost: evil.example:" + server.port() + "\r\nConnection: close\r\n\r\n")
                    .getBytes(StandardCharsets.US_ASCII));
            out.flush();
            InputStream in = s.getInputStream();
            String status = new String(in.readNBytes(12), StandardCharsets.US_ASCII);
            assertEquals("HTTP/1.1 403", status);
        }
    }

    @Test
    void doctorOnEmptyFolder() throws Exception {
        HttpResponse<String> r = get("/api/doctor", login());
        assertEquals(200, r.statusCode());
        assertTrue(r.body().contains("\"summary\""));
    }
}
