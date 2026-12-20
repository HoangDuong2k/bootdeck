package dev.bootdeck.core.logs;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;

/**
 * Bộ đệm vòng giữ các dòng log gần nhất của mọi service. Dung lượng cố định nên bộ nhớ không tăng theo thời gian chạy.
 */
public final class LogHub {

    private final LogLine[] ring;
    private final ReentrantLock lock = new ReentrantLock();
    private final Condition added = lock.newCondition();
    private final List<Consumer<LogLine>> listeners = new CopyOnWriteArrayList<>();
    private long nextSeq = 1;

    public LogHub(int capacity) {
        this.ring = new LogLine[capacity];
    }

    public LogLine append(String service, String source, String rawText) {
        String text = LogParser.stripAnsi(rawText);
        LogLine line;
        lock.lock();
        try {
            line = new LogLine(nextSeq, System.currentTimeMillis(), service, source, LogParser.level(text),
                    LogParser.traceId(text), text);
            ring[(int) (nextSeq % ring.length)] = line;
            nextSeq++;
            added.signalAll();
        } finally {
            lock.unlock();
        }
        for (Consumer<LogLine> l : listeners) {
            l.accept(line);
        }
        return line;
    }

    /**
     * Nạp lại các dòng của phiên trước (giữ thời điểm, mức log, traceId), cấp số thứ tự mới. Không báo cho listener,
     * để chúng không bị ghi ra đĩa lần nữa.
     *
     * @return các dòng đã nạp, với số thứ tự mới
     */
    public List<LogLine> restore(List<LogLine> lines) {
        List<LogLine> out = new ArrayList<>(lines.size());
        lock.lock();
        try {
            for (LogLine l : lines) {
                LogLine line = new LogLine(nextSeq, l.time(), l.service(), l.source(), l.level(), l.traceId(), l.text());
                ring[(int) (nextSeq % ring.length)] = line;
                nextSeq++;
                out.add(line);
            }
            added.signalAll();
        } finally {
            lock.unlock();
        }
        return out;
    }

    /** Các dòng có số thứ tự lớn hơn {@code afterSeq}, tối đa {@code max} dòng mới nhất. */
    public List<LogLine> since(long afterSeq, int max) {
        lock.lock();
        try {
            long first = Math.max(afterSeq + 1, Math.max(1, nextSeq - ring.length));
            first = Math.max(first, nextSeq - max);
            List<LogLine> out = new ArrayList<>((int) Math.max(0, nextSeq - first));
            for (long s = first; s < nextSeq; s++) {
                LogLine l = ring[(int) (s % ring.length)];
                if (l != null && l.seq() == s) {
                    out.add(l);
                }
            }
            return out;
        } finally {
            lock.unlock();
        }
    }

    /** Chờ tới khi có dòng mới hơn {@code afterSeq} hoặc hết thời gian. */
    public void await(long afterSeq, long millis) throws InterruptedException {
        lock.lock();
        try {
            long deadline = System.nanoTime() + millis * 1_000_000;
            while (nextSeq - 1 <= afterSeq) {
                long left = deadline - System.nanoTime();
                if (left <= 0) {
                    return;
                }
                added.awaitNanos(left);
            }
        } finally {
            lock.unlock();
        }
    }

    public long lastSeq() {
        lock.lock();
        try {
            return nextSeq - 1;
        } finally {
            lock.unlock();
        }
    }

    public void addListener(Consumer<LogLine> listener) {
        listeners.add(listener);
    }
}
