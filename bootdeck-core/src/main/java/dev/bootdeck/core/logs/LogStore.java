package dev.bootdeck.core.logs;

import dev.bootdeck.core.util.Json;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;

/**
 * Ghi log ra đĩa để giữ lại qua các lần tắt mở Bootdeck, và xuất log theo bộ lọc.
 *
 * <p>Mỗi ngày một file {@code yyyy-MM-dd.jsonl}, mỗi dòng log một đối tượng JSON. Giữ {@link #RETENTION_DAYS} ngày và
 * tối đa {@link #MAX_BYTES} byte; file cũ nhất bị xoá trước. Ghi qua bộ đệm và đẩy xuống đĩa mỗi giây.
 */
public final class LogStore implements Consumer<LogLine>, AutoCloseable {

    public static final int RETENTION_DAYS = 7;
    public static final long MAX_BYTES = 500L * 1024 * 1024;
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS", Locale.ROOT);
    private static final List<String> LEVELS = List.of("TRACE", "DEBUG", "INFO", "WARN", "ERROR");

    private final Path dir;
    private final ZoneId zone = ZoneId.systemDefault();
    private final ReentrantLock lock = new ReentrantLock();
    private volatile boolean enabled = true;
    private Writer writer;
    private LocalDate day;
    private boolean dirty;
    private long written;
    private final Thread flusher;

    public LogStore(Path dir) throws IOException {
        this.dir = dir;
        Files.createDirectories(dir);
        prune();
        flusher = Thread.ofVirtual().name("bootdeck-log-flush").start(this::flushLoop);
    }

    public Path dir() {
        return dir;
    }

    public boolean enabled() {
        return enabled;
    }

    public void setEnabled(boolean on) {
        enabled = on;
        if (!on) {
            lock.lock();
            try {
                closeWriter();
            } finally {
                lock.unlock();
            }
        }
    }

    // ---- ghi ----

    @Override
    public void accept(LogLine line) {
        if (!enabled) {
            return;
        }
        String json = Json.write(encode(line)) + "\n";
        lock.lock();
        try {
            LocalDate d = Instant.ofEpochMilli(line.time()).atZone(zone).toLocalDate();
            if (writer == null || !d.equals(day)) {
                closeWriter();
                day = d;
                writer = Files.newBufferedWriter(file(d), StandardCharsets.UTF_8, StandardOpenOption.CREATE,
                        StandardOpenOption.APPEND);
                if (written > 0) {
                    prune();
                }
            }
            writer.write(json);
            dirty = true;
            written += json.length();
        } catch (IOException e) {
            // đĩa đầy hoặc file bị khoá: bỏ dòng này, không làm hỏng việc hiển thị log
            closeWriter();
        } finally {
            lock.unlock();
        }
    }

    private void flushLoop() {
        while (!Thread.currentThread().isInterrupted()) {
            try {
                Thread.sleep(1000);
            } catch (InterruptedException e) {
                return;
            }
            lock.lock();
            try {
                if (dirty && writer != null) {
                    writer.flush();
                    dirty = false;
                }
            } catch (IOException e) {
                closeWriter();
            } finally {
                lock.unlock();
            }
        }
    }

    private void closeWriter() {
        if (writer != null) {
            try {
                writer.close();
            } catch (IOException e) {
                // bỏ qua
            }
            writer = null;
        }
    }

    @Override
    public void close() {
        flusher.interrupt();
        lock.lock();
        try {
            closeWriter();
        } finally {
            lock.unlock();
        }
    }

    /** Xoá file quá {@link #RETENTION_DAYS} ngày, rồi xoá tiếp file cũ nhất tới khi tổng dưới {@link #MAX_BYTES}. */
    public void prune() {
        List<Path> files = files();
        LocalDate oldest = LocalDate.now(zone).minusDays(RETENTION_DAYS - 1L);
        long total = 0;
        List<Path> keep = new ArrayList<>();
        for (Path f : files) {
            LocalDate d = dateOf(f);
            if (d != null && d.isBefore(oldest)) {
                delete(f);
            } else {
                keep.add(f);
            }
        }
        for (Path f : keep) {
            try {
                total += Files.size(f);
            } catch (IOException e) {
                // bỏ qua
            }
        }
        for (int i = 0; i < keep.size() - 1 && total > MAX_BYTES; i++) {
            try {
                total -= Files.size(keep.get(i));
            } catch (IOException e) {
                // bỏ qua
            }
            delete(keep.get(i));
        }
    }

    // ---- đọc ----

    /** Tối đa {@code max} dòng mới nhất, theo thứ tự thời gian (số thứ tự để 0). */
    public List<LogLine> recent(int max) {
        List<LogLine> out = new ArrayList<>();
        List<Path> files = new ArrayList<>(files());
        Collections.reverse(files);
        for (Path f : files) {
            if (out.size() >= max) {
                break;
            }
            List<String> lines = tail(f, max - out.size());
            List<LogLine> parsed = new ArrayList<>();
            for (String s : lines) {
                LogLine l = decode(s);
                if (l != null) {
                    parsed.add(l);
                }
            }
            out.addAll(0, parsed);
        }
        return out.size() > max ? out.subList(out.size() - max, out.size()) : out;
    }

    /** Đọc tối đa {@code n} dòng cuối của file, đọc ngược từ cuối nên không phải đọc cả file lớn. */
    static List<String> tail(Path file, int n) {
        try (RandomAccessFile raf = new RandomAccessFile(file.toFile(), "r")) {
            long pos = raf.length();
            int newlines = 0;
            List<byte[]> chunks = new ArrayList<>();
            byte[] buf = new byte[64 * 1024];
            while (pos > 0 && newlines <= n) {
                int len = (int) Math.min(buf.length, pos);
                pos -= len;
                raf.seek(pos);
                raf.readFully(buf, 0, len);
                for (int i = 0; i < len; i++) {
                    if (buf[i] == '\n') {
                        newlines++;
                    }
                }
                chunks.add(0, java.util.Arrays.copyOf(buf, len));
            }
            ByteArrayOutputStream all = new ByteArrayOutputStream();
            for (byte[] c : chunks) {
                all.write(c);
            }
            String text = all.toString(StandardCharsets.UTF_8);
            List<String> lines = new ArrayList<>(List.of(text.split("\n")));
            if (pos > 0 && !lines.isEmpty()) {
                lines.removeFirst(); // dòng đầu bị cắt giữa chừng
            }
            lines.removeIf(String::isBlank);
            return lines.size() > n ? lines.subList(lines.size() - n, lines.size()) : lines;
        } catch (IOException e) {
            return List.of();
        }
    }

    /**
     * Bộ lọc khi xuất log.
     *
     * @param services chỉ các service này; rỗng là mọi service
     * @param minLevel mức tối thiểu (TRACE…ERROR); rỗng là mọi dòng
     * @param text     chứa chuỗi này (không phân biệt hoa thường); rỗng là bỏ qua
     * @param traceId  đúng trace này; rỗng là bỏ qua
     * @param from     từ thời điểm (epoch millis), 0 là không giới hạn
     * @param to       tới thời điểm (epoch millis), 0 là không giới hạn
     */
    public record Filter(Set<String> services, String minLevel, String text, String traceId, long from, long to) {

        public Filter {
            services = services == null ? Set.of() : Set.copyOf(services);
            minLevel = minLevel == null ? "" : minLevel.toUpperCase(Locale.ROOT);
            text = text == null ? "" : text.toLowerCase(Locale.ROOT);
            traceId = traceId == null ? "" : traceId.toLowerCase(Locale.ROOT);
        }

        public boolean matches(LogLine l) {
            if (from > 0 && l.time() < from || to > 0 && l.time() > to) {
                return false;
            }
            if (!services.isEmpty() && !services.contains(l.service())) {
                return false;
            }
            if (!minLevel.isEmpty()) {
                int want = LEVELS.indexOf(minLevel);
                int have = LEVELS.indexOf(l.level());
                if (want >= 0 && (have < 0 ? 2 : have) < want) {
                    return false;
                }
            }
            if (!traceId.isEmpty() && !traceId.equals(l.traceId())) {
                return false;
            }
            return text.isEmpty() || l.text().toLowerCase(Locale.ROOT).contains(text);
        }
    }

    /** Ghi các dòng khớp bộ lọc dạng văn bản; trả về số dòng đã ghi. */
    public long export(Filter filter, Writer out) throws IOException {
        long n = 0;
        LocalDate fromDay = filter.from() > 0 ? Instant.ofEpochMilli(filter.from()).atZone(zone).toLocalDate() : null;
        LocalDate toDay = filter.to() > 0 ? Instant.ofEpochMilli(filter.to()).atZone(zone).toLocalDate() : null;
        lock.lock();
        try {
            if (writer != null) {
                writer.flush();
            }
        } finally {
            lock.unlock();
        }
        BufferedWriter w = out instanceof BufferedWriter b ? b : new BufferedWriter(out);
        for (Path f : files()) {
            LocalDate d = dateOf(f);
            if (d == null || fromDay != null && d.isBefore(fromDay) || toDay != null && d.isAfter(toDay)) {
                continue;
            }
            try (BufferedReader r = Files.newBufferedReader(f, StandardCharsets.UTF_8)) {
                String s;
                while ((s = r.readLine()) != null) {
                    LogLine l = decode(s);
                    if (l != null && filter.matches(l)) {
                        w.write(format(l));
                        w.write('\n');
                        n++;
                    }
                }
            }
        }
        w.flush();
        return n;
    }

    /** Một dòng log dạng văn bản để xuất: "ngày giờ  service  MỨC  nội dung". */
    public static String format(LogLine l) {
        String t = TIME.format(Instant.ofEpochMilli(l.time()).atZone(ZoneId.systemDefault()));
        return t + "  " + l.service() + "  " + (l.level().isEmpty() ? "-" : l.level()) + "  " + l.text();
    }

    // ---- file ----

    private Path file(LocalDate d) {
        return dir.resolve(d + ".jsonl");
    }

    /** Các file log theo thứ tự ngày tăng dần. */
    private List<Path> files() {
        List<Path> list = new ArrayList<>();
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(dir, "*.jsonl")) {
            for (Path p : ds) {
                if (dateOf(p) != null) {
                    list.add(p);
                }
            }
        } catch (IOException e) {
            return List.of();
        }
        list.sort(null);
        return list;
    }

    private static LocalDate dateOf(Path f) {
        String n = f.getFileName().toString();
        try {
            return LocalDate.parse(n.substring(0, n.length() - ".jsonl".length()));
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static void delete(Path f) {
        try {
            Files.deleteIfExists(f);
        } catch (IOException e) {
            // file đang mở ở nơi khác: lần sau xoá
        }
    }

    private static Map<String, Object> encode(LogLine l) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("t", l.time());
        m.put("s", l.service());
        m.put("o", l.source());
        m.put("l", l.level());
        m.put("r", l.traceId());
        m.put("x", l.text());
        return m;
    }

    static LogLine decode(String json) {
        try {
            if (!(Json.parse(json) instanceof Map<?, ?> m)) {
                return null;
            }
            return new LogLine(0, ((Number) m.get("t")).longValue(), str(m.get("s")), str(m.get("o")), str(m.get("l")),
                    str(m.get("r")), str(m.get("x")));
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static String str(Object o) {
        return o == null ? "" : o.toString();
    }
}
