package dev.bootdeck.core.workspace;

import dev.bootdeck.core.util.Versions;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Đọc những gì Doctor cần từ pom.xml: phiên bản Java, Spring Boot và vài dependency đáng chú ý. */
final class PomReader {

    private static final Pattern PROP = Pattern.compile("\\$\\{([^}]+)}");

    record PomInfo(Integer javaRelease, String springBootVersion, boolean testcontainers, boolean actuator, boolean web,
                   java.util.Set<String> features) {
    }

    private PomReader() {
    }

    static PomInfo read(Path pom) throws Exception {
        Document doc = parser().parse(pom.toFile());
        Element project = doc.getDocumentElement();

        Map<String, String> props = new HashMap<>();
        Element properties = child(project, "properties");
        if (properties != null) {
            for (Element e : children(properties)) {
                props.put(e.getTagName(), e.getTextContent().strip());
            }
        }
        Element parent = child(project, "parent");
        String bootVersion = null;
        if (parent != null && "spring-boot-starter-parent".equals(text(parent, "artifactId"))) {
            bootVersion = text(parent, "version");
        }
        String projectVersion = text(project, "version");
        if (projectVersion != null) {
            props.put("project.version", projectVersion);
        }

        List<String> artifactIds = new ArrayList<>();
        List<String> groupIds = new ArrayList<>();
        NodeList deps = doc.getElementsByTagName("dependency");
        for (int i = 0; i < deps.getLength(); i++) {
            Element d = (Element) deps.item(i);
            String a = text(d, "artifactId");
            String g = text(d, "groupId");
            if (a != null) {
                artifactIds.add(a);
                if (bootVersion == null && "spring-boot-dependencies".equals(a)) {
                    bootVersion = resolve(text(d, "version"), props);
                }
            }
            if (g != null) {
                groupIds.add(g);
            }
        }
        NodeList plugins = doc.getElementsByTagName("plugin");
        String compilerRelease = null;
        for (int i = 0; i < plugins.getLength(); i++) {
            Element p = (Element) plugins.item(i);
            String a = text(p, "artifactId");
            if ("maven-compiler-plugin".equals(a)) {
                Element conf = child(p, "configuration");
                if (conf != null) {
                    compilerRelease = firstNonNull(text(conf, "release"), text(conf, "target"), text(conf, "source"));
                }
            } else if (bootVersion == null && "spring-boot-maven-plugin".equals(a)) {
                bootVersion = resolve(text(p, "version"), props);
            }
        }

        String release = firstNonNull(resolve(compilerRelease, props), resolve(props.get("maven.compiler.release"), props),
                resolve(props.get("java.version"), props), resolve(props.get("maven.compiler.target"), props),
                resolve(props.get("maven.compiler.source"), props));
        int major = Versions.javaMajor(release);

        boolean tc = groupIds.contains("org.testcontainers") || artifactIds.stream().anyMatch(a -> a.contains("testcontainers"));
        boolean actuator = artifactIds.contains("spring-boot-starter-actuator");
        boolean web = artifactIds.stream().anyMatch(a -> a.startsWith("spring-boot-starter-web"));
        return new PomInfo(major > 0 ? major : null, bootVersion, tc, actuator, web, JavaProject.features(artifactIds));
    }

    static String resolve(String value, Map<String, String> props) {
        if (value == null) {
            return null;
        }
        String v = value;
        for (int guard = 0; guard < 5 && v.contains("${"); guard++) {
            Matcher m = PROP.matcher(v);
            StringBuilder sb = new StringBuilder();
            while (m.find()) {
                String r = props.get(m.group(1));
                m.appendReplacement(sb, Matcher.quoteReplacement(r == null ? m.group() : r));
            }
            m.appendTail(sb);
            if (sb.toString().equals(v)) {
                break;
            }
            v = sb.toString();
        }
        return v.contains("${") ? null : v;
    }

    private static DocumentBuilder parser() throws Exception {
        DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
        f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        f.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
        f.setXIncludeAware(false);
        f.setExpandEntityReferences(false);
        DocumentBuilder b = f.newDocumentBuilder();
        // Mặc định parser in lỗi ra stderr; ở đây lỗi được bắt và báo trong kết quả quét
        b.setErrorHandler(new org.xml.sax.helpers.DefaultHandler() {
            @Override
            public void error(org.xml.sax.SAXParseException e) throws org.xml.sax.SAXException {
                throw e;
            }

            @Override
            public void fatalError(org.xml.sax.SAXParseException e) throws org.xml.sax.SAXException {
                throw e;
            }
        });
        return b;
    }

    private static Element child(Element parent, String tag) {
        for (Node n = parent.getFirstChild(); n != null; n = n.getNextSibling()) {
            if (n instanceof Element e && e.getTagName().equals(tag)) {
                return e;
            }
        }
        return null;
    }

    private static List<Element> children(Element parent) {
        List<Element> list = new ArrayList<>();
        for (Node n = parent.getFirstChild(); n != null; n = n.getNextSibling()) {
            if (n instanceof Element e) {
                list.add(e);
            }
        }
        return list;
    }

    private static String text(Element parent, String tag) {
        Element e = child(parent, tag);
        return e == null ? null : e.getTextContent().strip();
    }

    @SafeVarargs
    private static <T> T firstNonNull(T... values) {
        for (T v : values) {
            if (v != null) {
                return v;
            }
        }
        return null;
    }
}
