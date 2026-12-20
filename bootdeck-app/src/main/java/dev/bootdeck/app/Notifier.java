package dev.bootdeck.app;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;

/**
 * Thông báo của hệ điều hành. Windows: toast qua PowerShell (có sẵn trên Windows 10/11, không cần thư viện giao diện của
 * Java). macOS: osascript. Linux: notify-send. Nội dung đi qua biến môi trường, không ghép vào câu lệnh.
 */
final class Notifier {

    private static final Duration THROTTLE = Duration.ofSeconds(30);
    private static final String TOAST = """
            $ErrorActionPreference = 'Stop'
            [Windows.UI.Notifications.ToastNotificationManager, Windows.UI.Notifications, ContentType = WindowsRuntime] | Out-Null
            $x = [Windows.UI.Notifications.ToastNotificationManager]::GetTemplateContent([Windows.UI.Notifications.ToastTemplateType]::ToastText02)
            $t = $x.GetElementsByTagName('text')
            $t.Item(0).AppendChild($x.CreateTextNode($env:BOOTDECK_TITLE)) | Out-Null
            $t.Item(1).AppendChild($x.CreateTextNode($env:BOOTDECK_BODY)) | Out-Null
            $n = [Windows.UI.Notifications.ToastNotification]::new($x)
            [Windows.UI.Notifications.ToastNotificationManager]::CreateToastNotifier('{1AC14E77-02E7-4E5D-B744-2EB1AE5198B7}\\WindowsPowerShell\\v1.0\\powershell.exe').Show($n)
            """;

    private final BooleanSupplier enabled;
    private final Map<String, Instant> last = new ConcurrentHashMap<>();
    private final boolean windows = System.getProperty("os.name", "").startsWith("Windows");
    private final boolean mac = System.getProperty("os.name", "").toLowerCase().contains("mac");

    Notifier(BooleanSupplier enabled) {
        this.enabled = enabled;
    }

    /** Gửi thông báo; cùng một {@code key} không gửi lại trong 30 giây. */
    void notify(String key, String title, String body) {
        if (!enabled.getAsBoolean()) {
            return;
        }
        Instant now = Instant.now();
        Instant prev = last.put(key, now);
        if (prev != null && Duration.between(prev, now).compareTo(THROTTLE) < 0) {
            return;
        }
        Thread.ofVirtual().start(() -> send(title, body));
    }

    void send(String title, String body) {
        List<String> cmd;
        if (windows) {
            String encoded = Base64.getEncoder().encodeToString(TOAST.getBytes(StandardCharsets.UTF_16LE));
            cmd = List.of("powershell.exe", "-NoProfile", "-NonInteractive", "-EncodedCommand", encoded);
        } else if (mac) {
            cmd = List.of("osascript", "-e", "on run argv", "-e",
                    "display notification (item 2 of argv) with title (item 1 of argv)", "-e", "end run", title, body);
        } else {
            cmd = List.of("notify-send", "--app-name=Bootdeck", title, body);
        }
        try {
            ProcessBuilder pb = new ProcessBuilder(cmd).redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD);
            pb.environment().put("BOOTDECK_TITLE", title);
            pb.environment().put("BOOTDECK_BODY", body);
            Process p = pb.start();
            p.getOutputStream().close();
            p.waitFor(15, java.util.concurrent.TimeUnit.SECONDS);
        } catch (Exception e) {
            // không gửi được thông báo: không ảnh hưởng gì khác
        }
    }
}
