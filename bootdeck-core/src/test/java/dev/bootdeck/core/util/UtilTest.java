package dev.bootdeck.core.util;

import dev.bootdeck.core.machine.LocalMachine;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class UtilTest {

    @Test
    void versions() {
        assertTrue(Versions.compare("8.11.1", "8.10") > 0);
        assertTrue(Versions.compare("8.9", "8.10") < 0);
        assertEquals(0, Versions.compare("9.1", "9.1.0"));
        assertEquals(25, Versions.javaMajor("25.0.4.1"));
        assertEquals(8, Versions.javaMajor("1.8.0_202"));
        assertEquals(21, Versions.javaMajor("corretto-21"));
        assertEquals(25, Versions.javaMajor("JDK_25"));
        assertEquals(-1, Versions.javaMajor("abc"));
    }

    @Test
    void jsonRoundTrip() {
        Map<String, Object> m = new HashMap<>();
        m.put("s", "a\"b\\c\nđ<");
        m.put("n", 5);
        m.put("l", List.of(true, false));
        m.put("z", null);
        Object back = Json.parse(Json.write(m));
        assertEquals(Map.of("s", "a\"b\\c\nđ<", "n", 5L, "l", List.of(true, false)),
                withoutNulls((Map<?, ?>) back));
        assertTrue(((Map<?, ?>) back).containsKey("z"));
    }

    private static Map<Object, Object> withoutNulls(Map<?, ?> m) {
        Map<Object, Object> out = new HashMap<>();
        m.forEach((k, v) -> {
            if (v != null) {
                out.put(k, v);
            }
        });
        return out;
    }

    @Test
    void yamlMergeKeys() {
        Object doc = Yaml.load("""
                base: &b
                  a: 1
                  b: 2
                x:
                  <<: *b
                  b: 3
                """);
        assertEquals(Map.of("a", 1, "b", 3), Yaml.asMap(Yaml.get(doc, "x")));
        assertEquals(3, Yaml.get(doc, "x.b"));
    }

    @Test
    void netstatParsingIgnoresLanguageOfStateColumn() {
        Map<Integer, Long> ports = new HashMap<>();
        LocalMachine.class.getName();
        String out = """
                  Proto  Local Address          Foreign Address        State           PID
                  TCP    0.0.0.0:5432           0.0.0.0:0              ABHÖREN         4321
                  TCP    127.0.0.1:52000        127.0.0.1:5432         ESTABLISHED     99
                  TCP    [::]:8080              [::]:0                 LISTENING       77
                """;
        parse(out, ports);
        assertEquals(Map.of(5432, 4321L, 8080, 77L), ports);
    }

    private static void parse(String out, Map<Integer, Long> ports) {
        try {
            var m = LocalMachine.class.getDeclaredMethod("parseNetstat", String.class, Map.class);
            m.setAccessible(true);
            m.invoke(null, out, ports);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }
}
