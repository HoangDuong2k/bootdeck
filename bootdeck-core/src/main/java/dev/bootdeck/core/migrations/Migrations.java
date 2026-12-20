package dev.bootdeck.core.migrations;

import dev.bootdeck.core.workspace.JavaProject;

import java.io.BufferedReader;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.CRC32;

/**
 * Đọc migration trong mã nguồn (Flyway, Liquibase) và so với bảng lịch sử trong database để biết: còn migration nào
 * chưa chạy, migration nào chạy lỗi, migration đã chạy nào bị sửa (Flyway sẽ báo lỗi validate lúc khởi động).
 */
public final class Migrations {

    private static final Pattern FLYWAY_FILE = Pattern.compile("^([VR])(.*?)__(.+)\\.sql$");
    private static final Pattern JDBC = Pattern.compile(
            "^jdbc:(postgresql|mysql|mariadb)://([^/:?,]+)(?::(\\d+))?/([^?;]+)(?:\\?(.*))?$", Pattern.CASE_INSENSITIVE);

    private Migrations() {
    }

    // ---- datasource ----

    /** Thông tin kết nối đọc từ URL JDBC (không có tài khoản, mật khẩu). */
    public record Datasource(String kind, String host, int port, String database, String schema) {
        public String label() {
            return kind + "://" + host + ":" + port + "/" + database;
        }
    }

    public static Optional<Datasource> parseUrl(String url) {
        if (url == null) {
            return Optional.empty();
        }
        Matcher m = JDBC.matcher(url.strip());
        if (!m.matches() || !m.group(4).matches("[\\w.-]{1,63}") || !m.group(2).matches("[\\w.-]+")) {
            return Optional.empty();
        }
        String kind = m.group(1).toLowerCase(Locale.ROOT).equals("postgresql") ? "postgres" : "mysql";
        int port = m.group(3) != null ? Integer.parseInt(m.group(3)) : kind.equals("postgres") ? 5432 : 3306;
        String schema = null;
        if (m.group(5) != null) {
            Matcher s = Pattern.compile("(?i)(?:^|&)currentSchema=([\\w]+)").matcher(m.group(5));
            schema = s.find() ? s.group(1) : null;
        }
        return Optional.of(new Datasource(kind, m.group(2), port, m.group(4), schema));
    }

    // ---- Flyway: mã nguồn ----

    /**
     * Một migration Flyway trong mã nguồn.
     *
     * @param type     "V" (có phiên bản) hoặc "R" (chạy lại khi đổi)
     * @param version  phiên bản, rỗng với R
     * @param script   đường dẫn tương đối trong location, như Flyway ghi vào cột script
     * @param checksum CRC32 theo cách Flyway tính
     */
    public record LocalMigration(String type, String version, String description, String script, int checksum) {
    }

    /** Thư mục chứa migration theo spring.flyway.locations (mặc định classpath:db/migration). */
    public static List<Path> flywayLocations(JavaProject p) {
        String conf = p.config("spring.flyway.locations");
        List<Path> dirs = new ArrayList<>();
        for (String loc : (conf == null ? "classpath:db/migration" : conf).split(",")) {
            String l = loc.strip();
            if (l.startsWith("classpath:")) {
                String rel = l.substring("classpath:".length()).replaceFirst("^/", "");
                dirs.add(p.dir().resolve("src/main/resources").resolve(rel));
            } else if (l.startsWith("filesystem:")) {
                Path f = Path.of(l.substring("filesystem:".length()));
                dirs.add(f.isAbsolute() ? f : p.dir().resolve(f));
            } else if (!l.isEmpty() && !l.contains("{")) {
                dirs.add(p.dir().resolve("src/main/resources").resolve(l));
            }
        }
        return dirs;
    }

    public static List<LocalMigration> flywayLocal(JavaProject p) {
        List<LocalMigration> list = new ArrayList<>();
        for (Path dir : flywayLocations(p)) {
            if (!Files.isDirectory(dir)) {
                continue;
            }
            try (Stream<Path> files = Files.walk(dir, 10)) {
                for (Path f : files.filter(Files::isRegularFile).toList()) {
                    Matcher m = FLYWAY_FILE.matcher(f.getFileName().toString());
                    if (!m.matches()) {
                        continue;
                    }
                    String version = m.group(1).equals("V") ? m.group(2).replace('_', '.') : "";
                    String script = dir.relativize(f).toString().replace('\\', '/');
                    list.add(new LocalMigration(m.group(1), version, m.group(3).replace('_', ' '), script, checksum(f)));
                }
            } catch (IOException e) {
                // thư mục không đọc được: bỏ qua
            }
        }
        list.sort(Comparator.comparing(LocalMigration::type).reversed()
                .thenComparing(LocalMigration::version, Migrations::compareVersions)
                .thenComparing(LocalMigration::script));
        return list;
    }

    /** CRC32 của các dòng (bỏ ký tự xuống dòng, bỏ BOM ở dòng đầu), giống ChecksumCalculator của Flyway. */
    static int checksum(Path file) {
        CRC32 crc = new CRC32();
        try (BufferedReader r = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            String line;
            boolean first = true;
            while ((line = r.readLine()) != null) {
                if (first && !line.isEmpty() && line.charAt(0) == '\uFEFF') {
                    line = line.substring(1);
                }
                first = false;
                crc.update(line.getBytes(StandardCharsets.UTF_8));
            }
        } catch (IOException e) {
            return 0;
        }
        return (int) crc.getValue();
    }

    public static int compareVersions(String a, String b) {
        if (a.isEmpty() || b.isEmpty()) {
            return Boolean.compare(!a.isEmpty(), !b.isEmpty());
        }
        String[] pa = a.split("\\.");
        String[] pb = b.split("\\.");
        for (int i = 0; i < Math.max(pa.length, pb.length); i++) {
            BigInteger x = part(pa, i);
            BigInteger y = part(pb, i);
            int c = x.compareTo(y);
            if (c != 0) {
                return c;
            }
        }
        return 0;
    }

    private static BigInteger part(String[] parts, int i) {
        if (i >= parts.length) {
            return BigInteger.ZERO;
        }
        try {
            return new BigInteger(parts[i].replaceAll("\\D", "").isEmpty() ? "0" : parts[i].replaceAll("\\D", ""));
        } catch (NumberFormatException e) {
            return BigInteger.ZERO;
        }
    }

    // ---- Flyway: database ----

    /** Một dòng của flyway_schema_history. */
    public record Applied(int rank, String version, String description, String type, String script, Integer checksum,
                          boolean success, String installedOn) {
    }

    /** Đọc đầu ra psql -At -F '|' (hoặc mysql -N -B, tách bằng tab) của truy vấn lịch sử Flyway. */
    public static List<Applied> parseFlywayHistory(String output, String sep) {
        List<Applied> list = new ArrayList<>();
        for (String line : output.split("\\R")) {
            String[] f = line.split(Pattern.quote(sep), -1);
            if (f.length < 8) {
                continue;
            }
            try {
                Integer checksum = f[5].isBlank() || f[5].equals("NULL") ? null : Integer.parseInt(f[5].strip());
                boolean success = f[6].equals("t") || f[6].equals("1") || f[6].equalsIgnoreCase("true");
                list.add(new Applied(Integer.parseInt(f[0].strip()), f[1].equals("NULL") ? "" : f[1], f[2], f[3], f[4],
                        checksum, success, f[7]));
            } catch (NumberFormatException e) {
                // dòng lạ: bỏ qua
            }
        }
        return list;
    }

    /** Câu truy vấn lịch sử Flyway; tên bảng/schema đã được kiểm tra chỉ gồm chữ, số, gạch dưới. */
    public static String flywayQuery(String kind, String schema, String table) {
        String t = ident(table);
        if (kind.equals("postgres")) {
            String from = "\"" + ident(schema) + "\".\"" + t + "\"";
            return "select installed_rank, coalesce(version,''), description, type, script, coalesce(checksum::text,''), "
                    + "success, to_char(installed_on,'YYYY-MM-DD HH24:MI:SS') from " + from + " order by installed_rank";
        }
        return "select installed_rank, coalesce(version,''), description, type, script, coalesce(checksum,''), success, "
                + "date_format(installed_on,'%Y-%m-%d %H:%i:%s') from `" + t + "` order by installed_rank";
    }

    public static String ident(String s) {
        if (s == null || !s.matches("[A-Za-z_][A-Za-z0-9_]{0,62}")) {
            throw new IllegalArgumentException("Tên không hợp lệ: " + s);
        }
        return s;
    }

    /**
     * So migration trong mã với lịch sử trong database.
     *
     * @return các nhóm: pending (chưa chạy), outOfOrder (chưa chạy nhưng phiên bản thấp hơn bản mới nhất đã chạy, Flyway
     *         mặc định sẽ báo lỗi), failed (chạy lỗi), modified (đã chạy nhưng file bị sửa), missing (có trong database
     *         nhưng không còn trong mã), repeatablePending (R__ mới hoặc đã đổi)
     */
    public static Map<String, List<Map<String, Object>>> compareFlyway(List<LocalMigration> local, List<Applied> applied) {
        Map<String, Applied> byVersion = new HashMap<>();
        Map<String, Applied> lastRepeatable = new HashMap<>();
        String maxApplied = "";
        for (Applied a : applied) {
            if (!a.version().isEmpty()) {
                if (a.success()) {
                    byVersion.put(a.version(), a);
                    if (compareVersions(a.version(), maxApplied) > 0) {
                        maxApplied = a.version();
                    }
                } else {
                    byVersion.putIfAbsent(a.version(), a);
                }
            } else if (a.success()) {
                lastRepeatable.put(a.script(), a);
            }
        }
        Map<String, List<Map<String, Object>>> out = new LinkedHashMap<>();
        for (String k : List.of("pending", "outOfOrder", "failed", "modified", "missing", "repeatablePending")) {
            out.put(k, new ArrayList<>());
        }
        Set<String> localVersions = new HashSet<>();
        for (LocalMigration m : local) {
            if (m.type().equals("R")) {
                Applied a = lastRepeatable.get(m.script());
                if (a == null || a.checksum() == null || a.checksum() != m.checksum()) {
                    out.get("repeatablePending").add(row(m.version(), m.description(), m.script(), a == null ? "mới" : "đã sửa"));
                }
                continue;
            }
            localVersions.add(m.version());
            Applied a = byVersion.get(m.version());
            if (a == null) {
                boolean old = !maxApplied.isEmpty() && compareVersions(m.version(), maxApplied) < 0;
                out.get(old ? "outOfOrder" : "pending").add(row(m.version(), m.description(), m.script(), null));
            } else if (!a.success()) {
                out.get("failed").add(row(m.version(), m.description(), m.script(), "chạy lỗi lúc " + a.installedOn()));
            } else if (a.checksum() != null && a.checksum() != m.checksum()) {
                out.get("modified").add(row(m.version(), m.description(), m.script(), "đã chạy lúc " + a.installedOn()));
            }
        }
        for (Applied a : applied) {
            if (!a.version().isEmpty() && a.success() && !localVersions.contains(a.version())
                    && !a.type().equalsIgnoreCase("BASELINE")) {
                out.get("missing").add(row(a.version(), a.description(), a.script(), "chạy lúc " + a.installedOn()));
            }
        }
        return out;
    }

    private static Map<String, Object> row(String version, String description, String script, String note) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("version", version);
        m.put("description", description);
        m.put("script", script);
        m.put("note", note);
        return m;
    }

    // ---- Liquibase ----

    /** Một changeSet trong mã nguồn. */
    public record ChangeSet(String id, String author, String file) {
    }

    private static final Pattern XML_CHANGESET = Pattern.compile("<changeSet\\b([^>]*)>");
    private static final Pattern XML_ATTR = Pattern.compile("\\b(id|author)\\s*=\\s*\"([^\"]*)\"");
    private static final Pattern XML_INCLUDE = Pattern.compile("<include\\b[^>]*\\bfile\\s*=\\s*\"([^\"]+)\"");
    private static final Pattern XML_INCLUDE_ALL = Pattern.compile("<includeAll\\b[^>]*\\bpath\\s*=\\s*\"([^\"]+)\"");
    private static final Pattern YAML_ID = Pattern.compile("^\\s*-?\\s*id:\\s*['\"]?([^'\"#\\n]+?)['\"]?\\s*$", Pattern.MULTILINE);
    private static final Pattern YAML_AUTHOR = Pattern.compile("^\\s*-?\\s*author:\\s*['\"]?([^'\"#\\n]+?)['\"]?\\s*$", Pattern.MULTILINE);
    private static final Pattern YAML_INCLUDE = Pattern.compile("^\\s*-?\\s*file:\\s*['\"]?([^'\"#\\n]+?)['\"]?\\s*$", Pattern.MULTILINE);
    private static final Pattern YAML_INCLUDE_ALL = Pattern.compile("^\\s*-?\\s*path:\\s*['\"]?([^'\"#\\n]+?)['\"]?\\s*$", Pattern.MULTILINE);
    private static final Pattern SQL_CHANGESET = Pattern.compile("^--\\s*changeset\\s+([^:\\s]+):(\\S+)", Pattern.MULTILINE);

    /** Đọc changeSet từ changelog gốc (spring.liquibase.change-log), đi theo include/includeAll. */
    public static List<ChangeSet> liquibaseLocal(JavaProject p) {
        String conf = p.config("spring.liquibase.change-log");
        Path res = p.dir().resolve("src/main/resources");
        Path master = conf == null ? res.resolve("db/changelog/db.changelog-master.yaml")
                : res.resolve(conf.replaceFirst("^classpath:/?", ""));
        if (conf == null && !Files.isRegularFile(master)) {
            for (String alt : List.of("db/changelog/db.changelog-master.yml", "db/changelog/db.changelog-master.xml")) {
                if (Files.isRegularFile(res.resolve(alt))) {
                    master = res.resolve(alt);
                    break;
                }
            }
        }
        List<ChangeSet> out = new ArrayList<>();
        readChangelog(master, res, out, new HashSet<>());
        return out;
    }

    private static void readChangelog(Path file, Path res, List<ChangeSet> out, Set<Path> seen) {
        if (!Files.isRegularFile(file) || !seen.add(file.normalize()) || seen.size() > 500) {
            return;
        }
        String text;
        try {
            text = Files.readString(file);
        } catch (IOException e) {
            return;
        }
        String rel = res.relativize(file).toString().replace('\\', '/');
        String name = file.getFileName().toString().toLowerCase(Locale.ROOT);
        if (name.endsWith(".xml")) {
            Matcher m = XML_CHANGESET.matcher(text);
            while (m.find()) {
                Map<String, String> attrs = new HashMap<>();
                Matcher a = XML_ATTR.matcher(m.group(1));
                while (a.find()) {
                    attrs.put(a.group(1), a.group(2));
                }
                out.add(new ChangeSet(attrs.getOrDefault("id", ""), attrs.getOrDefault("author", ""), rel));
            }
            includes(XML_INCLUDE.matcher(text), XML_INCLUDE_ALL.matcher(text), file, res, out, seen);
        } else if (name.endsWith(".yaml") || name.endsWith(".yml")) {
            Matcher ids = YAML_ID.matcher(text);
            Matcher authors = YAML_AUTHOR.matcher(text);
            while (ids.find()) {
                String author = authors.find(ids.start()) ? authors.group(1) : "";
                out.add(new ChangeSet(ids.group(1).strip(), author.strip(), rel));
            }
            includes(YAML_INCLUDE.matcher(text), YAML_INCLUDE_ALL.matcher(text), file, res, out, seen);
        } else if (name.endsWith(".sql")) {
            Matcher m = SQL_CHANGESET.matcher(text);
            while (m.find()) {
                out.add(new ChangeSet(m.group(2), m.group(1), rel));
            }
        }
    }

    private static void includes(Matcher files, Matcher dirs, Path from, Path res, List<ChangeSet> out, Set<Path> seen) {
        while (files.find()) {
            readChangelog(resolveInclude(files.group(1), from, res), res, out, seen);
        }
        while (dirs.find()) {
            Path dir = resolveInclude(dirs.group(1), from, res);
            if (Files.isDirectory(dir)) {
                try (Stream<Path> s = Files.list(dir)) {
                    for (Path f : s.filter(Files::isRegularFile).sorted().toList()) {
                        readChangelog(f, res, out, seen);
                    }
                } catch (IOException e) {
                    // bỏ qua
                }
            }
        }
    }

    private static Path resolveInclude(String path, Path from, Path res) {
        String p = path.strip().replaceFirst("^classpath:/?", "");
        Path rel = from.getParent().resolve(p);
        return Files.exists(rel) ? rel : res.resolve(p);
    }

    /** Một dòng của databasechangelog. */
    public record AppliedChangeSet(String id, String author, String file, String executedAt, String execType) {
    }

    public static String liquibaseQuery(String kind, String schema) {
        if (kind.equals("postgres")) {
            return "select id, author, filename, to_char(dateexecuted,'YYYY-MM-DD HH24:MI:SS'), exectype from \""
                    + ident(schema) + "\".databasechangelog order by orderexecuted";
        }
        return "select id, author, filename, date_format(dateexecuted,'%Y-%m-%d %H:%i:%s'), exectype "
                + "from DATABASECHANGELOG order by ORDEREXECUTED";
    }

    public static List<AppliedChangeSet> parseLiquibaseHistory(String output, String sep) {
        List<AppliedChangeSet> list = new ArrayList<>();
        for (String line : output.split("\\R")) {
            String[] f = line.split(Pattern.quote(sep), -1);
            if (f.length >= 5) {
                list.add(new AppliedChangeSet(f[0], f[1], f[2], f[3], f[4]));
            }
        }
        return list;
    }

    public static Map<String, List<Map<String, Object>>> compareLiquibase(List<ChangeSet> local, List<AppliedChangeSet> applied) {
        Set<String> done = new HashSet<>();
        for (AppliedChangeSet a : applied) {
            done.add(a.id() + "\u0000" + a.author());
        }
        Set<String> inCode = new HashSet<>();
        Map<String, List<Map<String, Object>>> out = new LinkedHashMap<>();
        out.put("pending", new ArrayList<>());
        out.put("missing", new ArrayList<>());
        for (ChangeSet c : local) {
            inCode.add(c.id() + "\u0000" + c.author());
            if (!done.contains(c.id() + "\u0000" + c.author())) {
                out.get("pending").add(row(c.id(), c.author(), c.file(), null));
            }
        }
        for (AppliedChangeSet a : applied) {
            if (!inCode.contains(a.id() + "\u0000" + a.author())) {
                out.get("missing").add(row(a.id(), a.author(), a.file(), "chạy lúc " + a.executedAt()));
            }
        }
        return out;
    }
}
