package dev.bootdeck.cli;

import dev.bootdeck.core.check.DoctorReport;
import dev.bootdeck.core.model.Finding;
import dev.bootdeck.core.model.Severity;
import dev.bootdeck.core.workspace.BuildTool;
import dev.bootdeck.core.workspace.Workspace;

import java.io.PrintStream;
import java.util.Locale;

/** In báo cáo Doctor cho người đọc trong terminal. */
final class TextReport {

    private static final String RESET = "\u001b[0m";
    private static final String BOLD = "\u001b[1m";
    private static final String DIM = "\u001b[2m";

    private final PrintStream out;
    private final boolean color;
    private final boolean verbose;

    TextReport(PrintStream out, boolean color, boolean verbose) {
        this.out = out;
        this.color = color;
        this.verbose = verbose;
    }

    void print(DoctorReport report) {
        Workspace ws = report.workspace();
        out.println(style(BOLD, "Bootdeck doctor") + " · " + ws.root());
        long maven = ws.projects().stream().filter(p -> p.buildTool() == BuildTool.MAVEN).count();
        long gradle = ws.projects().size() - maven;
        int services = ws.composeFiles().stream().mapToInt(c -> c.services().size()).sum();
        out.println(style(DIM, "Tìm thấy: " + ws.projects().size() + " dự án Java (" + maven + " Maven, " + gradle + " Gradle), "
                + ws.composeFiles().size() + " file compose (" + services + " service), "
                + ws.envTemplates().size() + " mẫu .env"));
        out.println();

        for (Finding f : report.findings()) {
            if (f.severity() == Severity.OK && !verbose) {
                out.println(badge(f.severity()) + " " + f.title());
                continue;
            }
            out.println(badge(f.severity()) + " " + style(BOLD, f.title()) + "  " + style(DIM, f.code()));
            for (String d : f.details()) {
                out.println("            " + style(DIM, d));
            }
            if (f.fix() != null && f.severity() != Severity.OK) {
                out.println("            Sửa: " + f.fix().label());
                if (f.fix().hint() != null && !f.fix().hint().isBlank()) {
                    out.println("              " + style("\u001b[36m", f.fix().hint()));
                }
            }
        }
        if (report.findings().isEmpty()) {
            out.println("Không có luật nào áp dụng cho thư mục này (không thấy dự án Java, compose hay .env.example).");
        }
        out.println();
        out.println("Tổng: " + count(report, Severity.ERROR, "lỗi") + ", " + count(report, Severity.WARN, "cảnh báo") + ", "
                + report.count(Severity.INFO) + " thông tin, " + report.count(Severity.OK) + " OK · "
                + String.format(Locale.ROOT, "%.2f s", report.elapsed().toMillis() / 1000.0));
    }

    private String count(DoctorReport r, Severity s, String word) {
        long n = r.count(s);
        String text = n + " " + word;
        return n == 0 ? text : style(colorOf(s), text);
    }

    private String badge(Severity s) {
        String label = String.format("%-10s", s.label().toUpperCase(new Locale("vi")));
        return style(colorOf(s), label);
    }

    private static String colorOf(Severity s) {
        return switch (s) {
            case ERROR -> "\u001b[31m";
            case WARN -> "\u001b[33m";
            case INFO -> "\u001b[36m";
            case OK -> "\u001b[32m";
        };
    }

    private String style(String code, String text) {
        return color ? code + text + RESET : text;
    }
}
