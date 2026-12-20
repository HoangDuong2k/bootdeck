package dev.bootdeck.core.check;

import dev.bootdeck.core.model.Finding;
import dev.bootdeck.core.model.Fix;
import dev.bootdeck.core.model.Severity;
import dev.bootdeck.core.util.Versions;
import dev.bootdeck.core.workspace.JavaProject;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** JDK-005: SDK chọn trong IntelliJ (.idea/misc.xml) thấp hơn phiên bản Java dự án cần. */
public final class IdeaSdkCheck implements Check {

    private static final Pattern ROOT_MANAGER = Pattern.compile("<component\\s+name=\"ProjectRootManager\"([^>]*)>");
    private static final Pattern ATTR = Pattern.compile("([\\w-]+)=\"([^\"]*)\"");

    @Override
    public String name() {
        return "IntelliJ SDK";
    }

    @Override
    public List<Finding> run(CheckContext ctx) throws Exception {
        List<Finding> out = new ArrayList<>();
        for (Path idea : ctx.workspace().ideaDirs()) {
            Path misc = idea.resolve("misc.xml");
            if (!Files.isRegularFile(misc)) {
                continue;
            }
            Path owner = idea.getParent();
            Optional<Integer> need = ctx.workspace().projects().stream()
                    .filter(p -> p.dir().startsWith(owner)).map(JavaProject::javaRelease)
                    .filter(r -> r != null).max(Integer::compare);
            if (need.isEmpty()) {
                continue;
            }
            Matcher m = ROOT_MANAGER.matcher(Files.readString(misc));
            if (!m.find()) {
                continue;
            }
            String sdk = null;
            String level = null;
            Matcher a = ATTR.matcher(m.group(1));
            while (a.find()) {
                if (a.group(1).equals("project-jdk-name")) {
                    sdk = a.group(2);
                } else if (a.group(1).equals("languageLevel")) {
                    level = a.group(2);
                }
            }
            String where = ctx.workspace().rel(owner);
            int sdkMajor = Versions.javaMajor(sdk);
            int levelMajor = Versions.javaMajor(level);
            List<String> details = new ArrayList<>();
            details.add("Thư mục mở trong IntelliJ: " + where);
            details.add("SDK: " + (sdk == null ? "(chưa chọn)" : sdk) + ", language level: " + (level == null ? "(mặc định)" : level));
            Fix fix = Fix.manual("Chọn SDK " + need.get() + " trong IntelliJ",
                    "File → Project Structure → Project → SDK: chọn JDK " + need.get() + "; Language level: SDK default");
            if (sdk == null) {
                out.add(new Finding("JDK-005", Severity.WARN, where, "IntelliJ chưa chọn SDK cho " + where, details, fix));
            } else if (sdkMajor > 0 && sdkMajor < need.get()) {
                out.add(new Finding("JDK-005", Severity.WARN, where,
                        "IntelliJ đang dùng SDK " + sdkMajor + ", dự án cần Java " + need.get(), details, fix));
            } else if (levelMajor > 0 && levelMajor < need.get()) {
                out.add(new Finding("JDK-005", Severity.WARN, where,
                        "Language level trong IntelliJ là " + levelMajor + ", thấp hơn Java " + need.get(), details, fix));
            } else {
                out.add(Finding.of("JDK-005", Severity.OK, where, "IntelliJ dùng SDK " + sdk + " cho " + where, List.of()));
            }
        }
        return out;
    }
}
