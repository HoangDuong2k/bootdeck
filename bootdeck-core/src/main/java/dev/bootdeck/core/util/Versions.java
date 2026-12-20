package dev.bootdeck.core.util;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** So sánh và đọc số phiên bản. */
public final class Versions {

    private static final Pattern FIRST_NUMBER = Pattern.compile("(\\d+)(?:\\.(\\d+))?");

    private Versions() {
    }

    /** So sánh "8.11.1" với "8.10": âm nếu a nhỏ hơn b. Phần không phải số (-rc-1, -SNAPSHOT) bị bỏ qua. */
    public static int compare(String a, String b) {
        String[] pa = numericPart(a).split("\\.");
        String[] pb = numericPart(b).split("\\.");
        int n = Math.max(pa.length, pb.length);
        for (int i = 0; i < n; i++) {
            int x = i < pa.length ? parse(pa[i]) : 0;
            int y = i < pb.length ? parse(pb[i]) : 0;
            if (x != y) {
                return Integer.compare(x, y);
            }
        }
        return 0;
    }

    /**
     * Số phiên bản Java chính: "25.0.4.1" → 25, "1.8.0_202" → 8, "corretto-21" → 21, "JDK_25" → 25.
     *
     * @return -1 nếu không đọc được
     */
    public static int javaMajor(String text) {
        if (text == null) {
            return -1;
        }
        Matcher m = FIRST_NUMBER.matcher(text);
        if (!m.find()) {
            return -1;
        }
        int first = Integer.parseInt(m.group(1));
        if (first == 1 && m.group(2) != null) {
            return Integer.parseInt(m.group(2));
        }
        return first;
    }

    private static String numericPart(String v) {
        StringBuilder sb = new StringBuilder();
        for (char c : v.toCharArray()) {
            if (Character.isDigit(c) || c == '.') {
                sb.append(c);
            } else {
                break;
            }
        }
        return sb.isEmpty() ? "0" : sb.toString();
    }

    private static int parse(String s) {
        try {
            return s.isEmpty() ? 0 : Integer.parseInt(s);
        } catch (NumberFormatException e) {
            return 0;
        }
    }
}
