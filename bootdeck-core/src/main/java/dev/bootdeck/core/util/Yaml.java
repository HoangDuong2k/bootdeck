package dev.bootdeck.core.util;

import org.snakeyaml.engine.v2.api.Load;
import org.snakeyaml.engine.v2.api.LoadSettings;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Đọc YAML (docker-compose.yml, application.yml). Có xử lý khóa gộp {@code <<: *anchor}, vì snakeyaml-engine (YAML 1.2)
 * không tự gộp mà docker-compose lại dùng nhiều.
 */
public final class Yaml {

    private Yaml() {
    }

    private static LoadSettings settings() {
        return LoadSettings.builder()
                .setAllowDuplicateKeys(true)
                .setMaxAliasesForCollections(200)
                .setCodePointLimit(5 * 1024 * 1024)
                .build();
    }

    /** Tài liệu đầu tiên trong file, đã gộp khóa {@code <<}. */
    public static Object load(String text) {
        Object o = new Load(settings()).loadFromString(text);
        return resolveMerges(o, new IdentityHashMap<>());
    }

    /** Mọi tài liệu (các phần cách nhau bởi {@code ---}). */
    public static List<Object> loadAll(String text) {
        List<Object> docs = new ArrayList<>();
        for (Object o : new Load(settings()).loadAllFromString(text)) {
            docs.add(resolveMerges(o, new IdentityHashMap<>()));
        }
        return docs;
    }

    @SuppressWarnings("unchecked")
    private static Object resolveMerges(Object o, IdentityHashMap<Object, Object> seen) {
        if (o instanceof Map<?, ?> map) {
            Object cached = seen.get(o);
            if (cached != null) {
                return cached;
            }
            Map<String, Object> out = new LinkedHashMap<>();
            seen.put(o, out);
            Object merge = map.get("<<");
            if (merge instanceof Map<?, ?> m) {
                out.putAll((Map<String, Object>) resolveMerges(m, seen));
            } else if (merge instanceof List<?> list) {
                for (Object item : list.reversed()) {
                    if (item instanceof Map<?, ?> m) {
                        out.putAll((Map<String, Object>) resolveMerges(m, seen));
                    }
                }
            }
            for (Map.Entry<?, ?> e : map.entrySet()) {
                String key = String.valueOf(e.getKey());
                if (!"<<".equals(key)) {
                    out.put(key, resolveMerges(e.getValue(), seen));
                }
            }
            return out;
        }
        if (o instanceof List<?> list) {
            List<Object> out = new ArrayList<>(list.size());
            for (Object item : list) {
                out.add(resolveMerges(item, seen));
            }
            return out;
        }
        return o;
    }

    /** Lấy giá trị theo đường dẫn khóa; hiểu cả kiểu lồng nhau lẫn kiểu khóa có dấu chấm ("server.port"). */
    public static Object get(Object root, String dottedPath) {
        if (!(root instanceof Map<?, ?> map)) {
            return null;
        }
        if (map.containsKey(dottedPath)) {
            return map.get(dottedPath);
        }
        int dot = dottedPath.indexOf('.');
        while (dot > 0) {
            String head = dottedPath.substring(0, dot);
            if (map.containsKey(head)) {
                Object v = get(map.get(head), dottedPath.substring(dot + 1));
                if (v != null) {
                    return v;
                }
            }
            dot = dottedPath.indexOf('.', dot + 1);
        }
        return null;
    }

    public static Map<String, Object> asMap(Object o) {
        if (o instanceof Map<?, ?> m) {
            Map<String, Object> out = new LinkedHashMap<>();
            m.forEach((k, v) -> out.put(String.valueOf(k), v));
            return out;
        }
        return Map.of();
    }

    public static List<Object> asList(Object o) {
        if (o instanceof List<?> l) {
            return new ArrayList<>(l);
        }
        if (o == null) {
            return List.of();
        }
        return List.of(o);
    }

    public static String asString(Object o) {
        return o == null ? null : String.valueOf(o);
    }
}
