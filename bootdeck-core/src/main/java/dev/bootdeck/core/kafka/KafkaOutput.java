package dev.bootdeck.core.kafka;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Đọc đầu ra của các công cụ dòng lệnh đi kèm Kafka (kafka-get-offsets, kafka-consumer-groups,
 * kafka-console-consumer). Bootdeck gọi chúng bằng {@code docker exec} trong container Kafka, nên không cần thư viện
 * Kafka client.
 */
public final class KafkaOutput {

    /** Ký tự ngăn cách trường và bản ghi khi đọc message: hiếm khi xuất hiện trong nội dung message. */
    public static final String FIELD_SEP = "\u001f";
    public static final String RECORD_SEP = "\u001e";

    private KafkaOutput() {
    }

    public record TopicPartition(String topic, int partition) {
    }

    /** Một dòng trong bảng lag của consumer group; offset {@code -1} nghĩa là group chưa commit. */
    public record GroupLag(String group, String topic, int partition, long current, long end, long lag, String consumer) {
    }

    /** Một message đọc được. */
    public record Message(int partition, long offset, long timestamp, String key, String value) {
        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("partition", partition);
            m.put("offset", offset);
            m.put("timestamp", timestamp);
            m.put("key", key);
            m.put("value", value);
            return m;
        }
    }

    /** {@code kafka-get-offsets}: mỗi dòng "topic:partition:offset". */
    public static Map<TopicPartition, Long> offsets(String output) {
        Map<TopicPartition, Long> m = new LinkedHashMap<>();
        for (String line : output.split("\\R")) {
            String[] p = line.strip().split(":");
            if (p.length != 3) {
                continue;
            }
            try {
                m.put(new TopicPartition(p[0], Integer.parseInt(p[1])), Long.parseLong(p[2]));
            } catch (NumberFormatException e) {
                // dòng cảnh báo hoặc lỗi: bỏ qua
            }
        }
        return m;
    }

    /**
     * {@code kafka-consumer-groups --describe --all-groups}: các bảng có tiêu đề
     * "GROUP TOPIC PARTITION CURRENT-OFFSET LOG-END-OFFSET LAG CONSUMER-ID ...".
     */
    public static List<GroupLag> groups(String output) {
        List<GroupLag> list = new ArrayList<>();
        Map<String, Integer> col = null;
        for (String line : output.split("\\R")) {
            String[] t = line.strip().split("\\s+");
            if (t.length == 0 || t[0].isEmpty()) {
                continue;
            }
            if (t[0].equals("GROUP")) {
                col = new LinkedHashMap<>();
                for (int i = 0; i < t.length; i++) {
                    col.put(t[i], i);
                }
                continue;
            }
            if (col == null || !col.containsKey("TOPIC") || t.length < col.size() - 3) {
                continue;
            }
            try {
                String group = t[col.get("GROUP")];
                String topic = t[col.get("TOPIC")];
                int partition = Integer.parseInt(t[col.get("PARTITION")]);
                long current = num(t, col.get("CURRENT-OFFSET"));
                long end = num(t, col.get("LOG-END-OFFSET"));
                long lag = num(t, col.get("LAG"));
                if (lag < 0 && end >= 0) {
                    lag = current < 0 ? end : Math.max(0, end - current);
                }
                Integer ci = col.get("CONSUMER-ID");
                String consumer = ci != null && ci < t.length && !t[ci].equals("-") ? t[ci] : "";
                list.add(new GroupLag(group, topic, partition, current, end, lag, consumer));
            } catch (RuntimeException e) {
                // dòng lạ: bỏ qua
            }
        }
        return list;
    }

    private static long num(String[] t, Integer i) {
        if (i == null || i >= t.length) {
            return -1;
        }
        try {
            return Long.parseLong(t[i]);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    /**
     * {@code kafka-console-consumer} với print.timestamp/partition/offset/key, key.separator = {@link #FIELD_SEP},
     * line.separator = {@link #RECORD_SEP}: "CreateTime:t␟Partition:p␟Offset:o␟key␟value␞".
     */
    public static List<Message> messages(String output, int maxValueChars) {
        List<Message> list = new ArrayList<>();
        for (String rec : output.split(RECORD_SEP)) {
            // Dòng thông báo của công cụ (ví dụ "Processed a total of 5 messages") không có ký tự ngăn cách
            int first = rec.indexOf(FIELD_SEP);
            if (first < 0) {
                continue;
            }
            // Bỏ phần thông báo lẫn ở đầu bản ghi (stderr gộp vào stdout)
            int start = rec.lastIndexOf('\n', first) + 1;
            String[] f = rec.substring(start).split(FIELD_SEP, 5);
            if (f.length < 5) {
                continue;
            }
            try {
                long ts;
                try {
                    ts = Long.parseLong(f[0].substring(f[0].indexOf(':') + 1));
                } catch (NumberFormatException e) {
                    ts = -1; // NO_TIMESTAMP
                }
                int partition = Integer.parseInt(f[1].substring(f[1].indexOf(':') + 1));
                long offset = Long.parseLong(f[2].substring(f[2].indexOf(':') + 1));
                String key = "null".equals(f[3]) ? null : f[3];
                String value = f[4];
                // Thông báo kết thúc của công cụ có thể dính vào cuối bản ghi cuối
                int tail = value.indexOf("\nProcessed a total of");
                if (tail >= 0) {
                    value = value.substring(0, tail);
                }
                if (value.length() > maxValueChars) {
                    value = value.substring(0, maxValueChars) + "… (còn " + (value.length() - maxValueChars) + " ký tự)";
                }
                list.add(new Message(partition, offset, ts, key, value));
            } catch (RuntimeException e) {
                // bản ghi lạ: bỏ qua
            }
        }
        return list;
    }

    /** Địa chỉ broker dùng bên trong container Kafka, lấy từ KAFKA_ADVERTISED_LISTENERS (ưu tiên localhost). */
    public static String bootstrapInside(String advertisedListeners, List<String> hostnames) {
        if (advertisedListeners == null || advertisedListeners.isBlank()) {
            return "localhost:9092";
        }
        String fallback = null;
        for (String l : advertisedListeners.split(",")) {
            String hostPort = l.strip().replaceFirst("^[A-Za-z0-9_]+://", "");
            int colon = hostPort.lastIndexOf(':');
            if (colon < 0) {
                continue;
            }
            String host = hostPort.substring(0, colon);
            String port = hostPort.substring(colon + 1);
            if (!port.matches("\\d+")) {
                continue;
            }
            if (host.equals("localhost") || host.equals("127.0.0.1")) {
                return "localhost:" + port;
            }
            if (fallback == null && hostnames.contains(host)) {
                fallback = "localhost:" + port;
            }
        }
        return fallback == null ? "localhost:9092" : fallback;
    }
}
