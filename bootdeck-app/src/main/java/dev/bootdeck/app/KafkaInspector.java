package dev.bootdeck.app;

import dev.bootdeck.core.kafka.KafkaOutput;
import dev.bootdeck.core.kafka.KafkaOutput.GroupLag;
import dev.bootdeck.core.kafka.KafkaOutput.Message;
import dev.bootdeck.core.kafka.KafkaOutput.TopicPartition;
import dev.bootdeck.core.services.ServiceDef;
import dev.bootdeck.core.util.ProcessRunner;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Xem Kafka của workspace: topic, số message, độ trễ của consumer group, vài message gần nhất. Dùng công cụ dòng lệnh
 * có sẵn trong container Kafka qua {@code docker exec}, nên Bootdeck không cần thư viện Kafka client.
 */
final class KafkaInspector {

    private static final Duration TIMEOUT = Duration.ofSeconds(40);
    private static final int MAX_VALUE = 4000;

    private final Map<String, Tools> tools = new ConcurrentHashMap<>();

    /** Đường dẫn công cụ trong container: thư mục và đuôi (".sh" với image apache/bitnami, rỗng với Confluent). */
    private record Tools(String dir, String ext) {
        String path(String name) {
            return dir + name + ext;
        }
    }

    /** Service Kafka (broker) trong workspace: image có chữ "kafka" nhưng không phải các công cụ đi kèm. */
    static Optional<ServiceDef> broker(List<ServiceDef> services) {
        return services.stream().filter(d -> d.service() != null && d.service().image() != null).filter(d -> {
            String image = d.service().image().toLowerCase(Locale.ROOT);
            return (image.contains("kafka") || image.contains("redpanda/redpanda"))
                    && !image.matches(".*(ui|connect|schema|rest|exporter|console|akhq).*");
        }).findFirst();
    }

    Map<String, Object> overview(Path docker, String container, ServiceDef broker) {
        Tools t = tools(docker, container);
        String bootstrap = bootstrap(broker);
        var groupsF = CompletableFuture.supplyAsync(() -> exec(docker, container, List.of(t.path("kafka-consumer-groups"),
                "--bootstrap-server", bootstrap, "--describe", "--all-groups")), Thread.ofVirtual()::start);
        var earliestF = CompletableFuture.supplyAsync(() -> exec(docker, container, List.of(t.path("kafka-get-offsets"),
                "--bootstrap-server", bootstrap, "--time", "-2")), Thread.ofVirtual()::start);
        ProcessRunner.Result latest = exec(docker, container, List.of(t.path("kafka-get-offsets"),
                "--bootstrap-server", bootstrap, "--time", "-1"));
        if (!latest.ok()) {
            throw new IllegalStateException("Không đọc được topic từ Kafka: " + lastLine(latest));
        }
        Map<TopicPartition, Long> end = KafkaOutput.offsets(latest.output());
        Map<TopicPartition, Long> start = KafkaOutput.offsets(earliestF.join().output());
        List<GroupLag> lags = KafkaOutput.groups(groupsF.join().output());

        Map<String, long[]> topics = new TreeMap<>(); // tên → [partition, message, offset cuối]
        end.forEach((tp, e) -> {
            if (tp.topic().startsWith("__")) {
                return;
            }
            long[] v = topics.computeIfAbsent(tp.topic(), k -> new long[3]);
            v[0]++;
            v[1] += Math.max(0, e - start.getOrDefault(tp, 0L));
            v[2] += e;
        });
        List<Map<String, Object>> topicList = new ArrayList<>();
        topics.forEach((name, v) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("name", name);
            m.put("partitions", v[0]);
            m.put("messages", v[1]);
            m.put("produced", v[2]);
            topicList.add(m);
        });

        // Gom lag theo group và topic; bỏ group của công cụ console (do chính Bootdeck hay người dùng tạo khi xem message)
        Map<String, Map<String, Object>> groups = new TreeMap<>();
        for (GroupLag g : lags) {
            if (g.group().startsWith("console-consumer-")) {
                continue;
            }
            Map<String, Object> gm = groups.computeIfAbsent(g.group(), k -> {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("group", k);
                m.put("lag", 0L);
                m.put("active", false);
                m.put("topics", new TreeMap<String, Long>());
                return m;
            });
            long lag = Math.max(0, g.lag());
            gm.put("lag", (Long) gm.get("lag") + lag);
            if (!g.consumer().isEmpty()) {
                gm.put("active", true);
            }
            @SuppressWarnings("unchecked")
            Map<String, Long> perTopic = (Map<String, Long>) gm.get("topics");
            perTopic.merge(g.topic(), lag, Long::sum);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("container", container);
        out.put("bootstrap", bootstrap);
        out.put("topics", topicList);
        out.put("groups", new ArrayList<>(groups.values()));
        return out;
    }

    /** Tối đa {@code limit} message mới nhất của topic, mới nhất trước. */
    List<Map<String, Object>> messages(Path docker, String container, ServiceDef broker, String topic, int limit) {
        if (!topic.matches("[A-Za-z0-9._-]{1,249}")) {
            throw new IllegalArgumentException("Tên topic không hợp lệ");
        }
        Tools t = tools(docker, container);
        String bootstrap = bootstrap(broker);
        var startF = CompletableFuture.supplyAsync(() -> KafkaOutput.offsets(exec(docker, container, List.of(
                t.path("kafka-get-offsets"), "--bootstrap-server", bootstrap, "--topic", topic, "--time", "-2")).output()),
                Thread.ofVirtual()::start);
        Map<TopicPartition, Long> end = KafkaOutput.offsets(exec(docker, container, List.of(t.path("kafka-get-offsets"),
                "--bootstrap-server", bootstrap, "--topic", topic, "--time", "-1")).output());
        Map<TopicPartition, Long> start = startF.join();
        // Đọc song song tối đa 6 partition có nhiều message nhất, mỗi partition lấy tối đa limit message cuối
        List<Map.Entry<TopicPartition, Long>> parts = end.entrySet().stream()
                .filter(e -> e.getValue() > start.getOrDefault(e.getKey(), 0L))
                .sorted(Map.Entry.<TopicPartition, Long>comparingByValue().reversed()).limit(6).toList();
        List<CompletableFuture<List<Message>>> reads = new ArrayList<>();
        for (Map.Entry<TopicPartition, Long> e : parts) {
            long from = Math.max(start.getOrDefault(e.getKey(), 0L), e.getValue() - limit);
            int count = (int) (e.getValue() - from);
            reads.add(CompletableFuture.supplyAsync(() -> consume(docker, container, t, bootstrap, topic,
                    e.getKey().partition(), from, count), Thread.ofVirtual()::start));
        }
        List<Message> all = new ArrayList<>();
        reads.forEach(f -> all.addAll(f.join()));
        all.sort(Comparator.comparingLong(Message::timestamp).thenComparingLong(Message::offset).reversed());
        return all.stream().limit(limit).map(Message::toMap).toList();
    }

    private List<Message> consume(Path docker, String container, Tools t, String bootstrap, String topic, int partition,
                                  long offset, int count) {
        for (String flag : List.of("--formatter-property", "--property")) {
            List<String> cmd = new ArrayList<>(List.of(t.path("kafka-console-consumer"), "--bootstrap-server", bootstrap,
                    "--topic", topic, "--partition", String.valueOf(partition), "--offset", String.valueOf(offset),
                    "--max-messages", String.valueOf(count), "--timeout-ms", "8000",
                    "--consumer-property", "enable.auto.commit=false"));
            for (String p : List.of("print.timestamp=true", "print.partition=true", "print.offset=true", "print.key=true",
                    "key.separator=" + KafkaOutput.FIELD_SEP, "line.separator=" + KafkaOutput.RECORD_SEP)) {
                cmd.add(flag);
                cmd.add(p);
            }
            ProcessRunner.Result r = exec(docker, container, cmd);
            // Kafka cũ chưa có --formatter-property: thử lại bằng --property
            if (r.output().contains("is not a recognized option") || r.output().contains("UnrecognizedOption")) {
                continue;
            }
            return KafkaOutput.messages(r.output(), MAX_VALUE);
        }
        return List.of();
    }

    private Tools tools(Path docker, String container) {
        return tools.computeIfAbsent(container, c -> {
            ProcessRunner.Result r = script(docker, c,
                    "for d in /opt/kafka/bin /opt/bitnami/kafka/bin /usr/bin /bin; do "
                            + "if [ -x \"$d/kafka-topics.sh\" ]; then echo \"$d/ .sh\"; exit 0; fi; "
                            + "if [ -x \"$d/kafka-topics\" ]; then echo \"$d/ -\"; exit 0; fi; done; "
                            + "p=$(command -v kafka-topics.sh || command -v kafka-topics); [ -n \"$p\" ] && echo \"$p\"\n");
            String out = r.output().strip();
            String[] parts = out.split("\\s+");
            if (parts.length == 2) {
                return new Tools(parts[0], parts[1].equals("-") ? "" : parts[1]);
            }
            if (out.endsWith("kafka-topics.sh")) {
                return new Tools(out.substring(0, out.length() - "kafka-topics.sh".length()), ".sh");
            }
            if (out.endsWith("kafka-topics")) {
                return new Tools(out.substring(0, out.length() - "kafka-topics".length()), "");
            }
            throw new IllegalStateException("Không tìm thấy công cụ dòng lệnh của Kafka trong container " + c);
        });
    }

    private static String bootstrap(ServiceDef broker) {
        return KafkaOutput.bootstrapInside(broker.service().environment().get("KAFKA_ADVERTISED_LISTENERS"),
                broker.service().hostnames());
    }

    /** Chạy một script sh trong container, script đi qua stdin (xem {@link ProcessRunner}). */
    private static ProcessRunner.Result script(Path docker, String container, String script) {
        return ProcessRunner.run(TIMEOUT, null, List.of(docker.toString(), "exec", "-i", container, "sh", "-s"),
                StandardCharsets.UTF_8, script);
    }

    private static ProcessRunner.Result exec(Path docker, String container, List<String> command) {
        List<String> cmd = new ArrayList<>(List.of(docker.toString(), "exec", container));
        cmd.addAll(command);
        return ProcessRunner.run(TIMEOUT, null, cmd, StandardCharsets.UTF_8);
    }

    private static String lastLine(ProcessRunner.Result r) {
        if (r.timedOut()) {
            return "quá " + TIMEOUT.toSeconds() + " giây";
        }
        String[] lines = r.output().strip().split("\\R");
        return lines.length == 0 ? "mã thoát " + r.exitCode() : lines[lines.length - 1];
    }
}
