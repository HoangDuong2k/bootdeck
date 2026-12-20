package dev.bootdeck.core.workspace;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Đọc tên biến trong file .env. Chỉ trả về tên và việc biến có giá trị hay không, không bao giờ trả về giá trị, để
 * secret không đi ra khỏi file.
 */
public final class EnvFile {

    private EnvFile() {
    }

    /** @return tên biến → {@code true} nếu biến có giá trị khác rỗng */
    public static Map<String, Boolean> keys(Path file) throws IOException {
        return parse(Files.readAllLines(file));
    }

    static Map<String, Boolean> parse(List<String> lines) {
        Map<String, Boolean> keys = new LinkedHashMap<>();
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i).strip();
            if (line.isEmpty() || line.startsWith("#")) {
                continue;
            }
            if (line.startsWith("export ")) {
                line = line.substring(7).strip();
            }
            int eq = line.indexOf('=');
            if (eq <= 0) {
                continue;
            }
            String key = line.substring(0, eq).strip();
            String value = line.substring(eq + 1).strip();
            if (!value.isEmpty() && (value.charAt(0) == '"' || value.charAt(0) == '\'')) {
                char q = value.charAt(0);
                // Giá trị nhiều dòng trong ngoặc kép (ví dụ khóa PEM): đọc tới dấu đóng ngoặc
                boolean closed = value.length() > 1 && value.indexOf(q, 1) > 0;
                StringBuilder sb = new StringBuilder(value.substring(1));
                while (!closed && i + 1 < lines.size()) {
                    String next = lines.get(++i);
                    int end = next.indexOf(q);
                    if (end >= 0) {
                        sb.append('\n').append(next, 0, end);
                        closed = true;
                    } else {
                        sb.append('\n').append(next);
                    }
                }
                String inner = sb.toString();
                int end = inner.indexOf(q);
                value = end >= 0 ? inner.substring(0, end) : inner;
            } else if (value.startsWith("#")) {
                value = "";
            } else {
                int hash = value.indexOf(" #");
                if (hash >= 0) {
                    value = value.substring(0, hash).strip();
                }
            }
            keys.put(key, !value.isBlank());
        }
        return keys;
    }
}
