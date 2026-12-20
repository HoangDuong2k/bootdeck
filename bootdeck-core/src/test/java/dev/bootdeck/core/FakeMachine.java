package dev.bootdeck.core;

import dev.bootdeck.core.machine.JdkInfo;
import dev.bootdeck.core.machine.Machine;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** Máy giả cho test: mọi thông tin đặt sẵn bằng tay. */
public final class FakeMachine implements Machine {

    public JavaHome javaHome = new JavaHome(null, Optional.empty(), null);
    public Optional<JdkInfo> pathJava = Optional.empty();
    public List<JdkInfo> installed = new ArrayList<>();
    public Map<String, Path> onPath = new HashMap<>();
    public DockerState docker = new DockerState(Optional.empty(), null, "không có");
    public List<DockerContainer> containers = new ArrayList<>();
    public Map<Integer, Long> listening = new HashMap<>();
    public Map<Long, String> processes = new HashMap<>();
    public Optional<DockerResources> resources = Optional.empty();
    public Optional<Disk> disk = Optional.empty();
    public long hostMemory = 0;

    public static JdkInfo jdk(int major) {
        return new JdkInfo(Path.of("/jdk/" + major), major + ".0.1", major, "Test", true);
    }

    public FakeMachine javaHome(JdkInfo jdk) {
        javaHome = new JavaHome(jdk.home().toString(), Optional.of(jdk), null);
        return this;
    }

    public FakeMachine dockerRunning() {
        docker = new DockerState(Optional.of(Path.of("/bin/docker")), "29.0.0", null);
        return this;
    }

    @Override
    public boolean windows() {
        return false;
    }

    @Override
    public JavaHome javaHome() {
        return javaHome;
    }

    @Override
    public Optional<JdkInfo> pathJava() {
        return pathJava;
    }

    @Override
    public List<JdkInfo> installedJdks() {
        return installed;
    }

    @Override
    public Optional<Path> findOnPath(String command) {
        return Optional.ofNullable(onPath.get(command));
    }

    @Override
    public DockerState docker() {
        return docker;
    }

    @Override
    public List<DockerContainer> containers() {
        return containers;
    }

    @Override
    public Map<Integer, Long> listeningPorts() {
        return listening;
    }

    @Override
    public Optional<String> processName(long pid) {
        return Optional.ofNullable(processes.get(pid));
    }

    @Override
    public Optional<Path> dockerDesktopApp() {
        return Optional.empty();
    }

    @Override
    public Optional<DockerResources> dockerResources() {
        return resources;
    }

    @Override
    public Optional<Disk> dockerDisk() {
        return disk;
    }

    @Override
    public long hostMemoryBytes() {
        return hostMemory;
    }

    @Override
    public void refresh() {
    }
}
