package dev.bootdeck.core.workspace;

import java.nio.file.Files;
import java.nio.file.Path;

/** Một file {@code .env.example} và file {@code .env} tương ứng cạnh nó (có thể chưa tồn tại). */
public record EnvTemplate(Path example, Path env) {

    public boolean envExists() {
        return Files.isRegularFile(env);
    }

    public Path dir() {
        return example.getParent();
    }
}
