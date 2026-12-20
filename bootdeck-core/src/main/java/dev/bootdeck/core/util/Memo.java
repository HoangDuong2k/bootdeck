package dev.bootdeck.core.util;

import java.util.function.Supplier;

/** Tính một lần, dùng nhiều lần; an toàn khi nhiều luồng (kể cả virtual thread) cùng gọi. */
public final class Memo<T> implements Supplier<T> {

    private final Supplier<T> supplier;
    private T value;
    private boolean done;

    public Memo(Supplier<T> supplier) {
        this.supplier = supplier;
    }

    @Override
    public synchronized T get() {
        if (!done) {
            value = supplier.get();
            done = true;
        }
        return value;
    }

    public synchronized void reset() {
        done = false;
        value = null;
    }
}
