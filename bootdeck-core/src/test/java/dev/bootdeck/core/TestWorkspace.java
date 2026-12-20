package dev.bootdeck.core;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;

/** Dựng nhanh một workspace mẫu trong thư mục tạm. */
public final class TestWorkspace {

    private final Path root;

    public TestWorkspace(Path root) {
        this.root = root;
    }

    public Path root() {
        return root;
    }

    public TestWorkspace file(String relative, String content) {
        try {
            Path p = root.resolve(relative);
            Files.createDirectories(p.getParent());
            Files.writeString(p, content);
            return this;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public TestWorkspace mavenService(String name, int java, int port) {
        file(name + "/pom.xml", """
                <project>
                  <modelVersion>4.0.0</modelVersion>
                  <parent>
                    <groupId>org.springframework.boot</groupId>
                    <artifactId>spring-boot-starter-parent</artifactId>
                    <version>4.1.1</version>
                  </parent>
                  <artifactId>%s</artifactId>
                  <properties><java.version>%d</java.version></properties>
                  <dependencies>
                    <dependency><groupId>org.springframework.boot</groupId><artifactId>spring-boot-starter-webmvc</artifactId></dependency>
                    <dependency><groupId>org.springframework.boot</groupId><artifactId>spring-boot-starter-actuator</artifactId></dependency>
                    <dependency><groupId>org.testcontainers</groupId><artifactId>testcontainers-postgresql</artifactId></dependency>
                  </dependencies>
                </project>
                """.formatted(name, java));
        file(name + "/src/main/resources/application.yml", "server:\n  port: ${SERVER_PORT:" + port + "}\n");
        file(name + "/mvnw.cmd", "@echo off\r\n");
        file(name + "/mvnw", "#!/bin/sh\n");
        file(name + "/.mvn/wrapper/maven-wrapper.properties", "distributionUrl=https://x/apache-maven-3.10.0-bin.zip\n");
        return this;
    }
}
