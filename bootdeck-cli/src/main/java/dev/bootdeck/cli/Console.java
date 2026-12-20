package dev.bootdeck.cli;

import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.PrintStream;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.nio.charset.StandardCharsets;

/**
 * Chuẩn bị console: trên Windows, chuyển console sang UTF-8 và bật mã màu ANSI qua kernel32 (Foreign Function API,
 * không cần thư viện ngoài), rồi trả lại như cũ khi thoát để không ảnh hưởng terminal của người dùng.
 */
final class Console {

    private static final int UTF8 = 65001;
    private static final int STD_OUTPUT_HANDLE = -11;
    private static final int ENABLE_VIRTUAL_TERMINAL_PROCESSING = 0x0004;

    final PrintStream out;
    final boolean color;

    private Console(PrintStream out, boolean color) {
        this.out = out;
        this.color = color;
    }

    static Console open(boolean wantColor) {
        boolean terminal = System.console() != null && System.console().isTerminal();
        boolean ansi = terminal && wantColor && System.getenv("NO_COLOR") == null;
        if (System.getProperty("os.name", "").startsWith("Windows") && terminal) {
            ansi = prepareWindowsConsole(ansi);
        }
        PrintStream ps = new PrintStream(new FileOutputStream(FileDescriptor.out), true, StandardCharsets.UTF_8);
        return new Console(ps, ansi);
    }

    private static boolean prepareWindowsConsole(boolean wantAnsi) {
        try {
            Linker linker = Linker.nativeLinker();
            SymbolLookup k32 = SymbolLookup.libraryLookup("kernel32", Arena.global());
            MethodHandle getCp = linker.downcallHandle(k32.find("GetConsoleOutputCP").orElseThrow(),
                    FunctionDescriptor.of(ValueLayout.JAVA_INT));
            MethodHandle setCp = linker.downcallHandle(k32.find("SetConsoleOutputCP").orElseThrow(),
                    FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT));
            int oldCp = (int) getCp.invokeExact();
            if (oldCp != UTF8) {
                int ignored = (int) setCp.invokeExact(UTF8);
                Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                    try {
                        int r = (int) setCp.invokeExact(oldCp);
                    } catch (Throwable t) {
                        // bỏ qua
                    }
                }));
            }
            if (!wantAnsi) {
                return false;
            }
            MethodHandle getStd = linker.downcallHandle(k32.find("GetStdHandle").orElseThrow(),
                    FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.JAVA_INT));
            MethodHandle getMode = linker.downcallHandle(k32.find("GetConsoleMode").orElseThrow(),
                    FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS));
            MethodHandle setMode = linker.downcallHandle(k32.find("SetConsoleMode").orElseThrow(),
                    FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_INT));
            MemorySegment handle = (MemorySegment) getStd.invokeExact(STD_OUTPUT_HANDLE);
            try (Arena arena = Arena.ofConfined()) {
                MemorySegment mode = arena.allocate(ValueLayout.JAVA_INT);
                if ((int) getMode.invokeExact(handle, mode) == 0) {
                    return false;
                }
                int old = mode.get(ValueLayout.JAVA_INT, 0);
                if ((old & ENABLE_VIRTUAL_TERMINAL_PROCESSING) != 0) {
                    return true;
                }
                boolean ok = (int) setMode.invokeExact(handle, old | ENABLE_VIRTUAL_TERMINAL_PROCESSING) != 0;
                if (ok) {
                    Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                        try {
                            int r = (int) setMode.invokeExact(handle, old);
                        } catch (Throwable t) {
                            // bỏ qua
                        }
                    }));
                }
                return ok;
            }
        } catch (Throwable t) {
            return false;
        }
    }
}
