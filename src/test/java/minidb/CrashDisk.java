package minidb;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;

/**
 * 一块随时会停电的假硬盘。
 *
 * <p>真实的硬盘停电时：sync 过的数据一定还在；没有 sync 的写入，可能写进去了，可能没有，
 * 也可能只写了其中几小块，而且顺序可能是乱的。这里就按这个规则来模拟，比真实情况更坏。
 */
final class CrashDisk implements Disk {

    /** 停电了。 */
    static final class PowerCut extends RuntimeException {
        private static final long serialVersionUID = 1L;
    }

    /** 几个文件共用一个计数器：第 n 次写入或 sync 的时候停电。 */
    static final class Power {
        long left;
        boolean off;

        Power(long operations) {
            this.left = operations;
        }

        void use() {
            if (off || left-- <= 0) {
                off = true;
                throw new PowerCut();
            }
        }
    }

    private sealed interface Change permits Write, Cut {}

    private record Write(long position, byte[] data) implements Change {}

    private record Cut(long size) implements Change {}

    private static final int SECTOR = 512;

    private final Power power;
    private byte[] safe = new byte[0];                      // 已经 sync 的内容，停电也不会丢
    private byte[] now = new byte[0];                       // 程序看到的内容
    private final List<Change> pending = new ArrayList<>(); // 还没 sync 的修改

    CrashDisk(Power power) {
        this.power = power;
    }

    private CrashDisk(Power power, byte[] content) {
        this(power);
        safe = content;
        now = content.clone();
    }

    /** 停电以后重新开机：没有 sync 的修改，每一个都随机决定是没写、写了，还是只写了一半。 */
    CrashDisk restart(Random random, Power next) {
        byte[] content = safe;
        for (Change change : pending) {
            int luck = random.nextInt(3);
            if (luck == 0) {
                continue;
            }
            if (change instanceof Write w && luck == 2) {
                content = applyHalf(content, w, random);
            } else {
                content = apply(content, change);
            }
        }
        return new CrashDisk(next, content);
    }

    /** 只写了一半：硬盘一次写 512 字节，每一小块可能写了，也可能没写，中间会有洞。 */
    private static byte[] applyHalf(byte[] content, Write w, Random random) {
        for (int from = 0; from < w.data.length; ) {
            int to = (int) Math.min(w.data.length, (w.position + from) / SECTOR * SECTOR + SECTOR - w.position);
            if (random.nextBoolean()) {
                content = apply(content, new Write(w.position + from, Arrays.copyOfRange(w.data, from, to)));
            }
            from = to;
        }
        return content;
    }

    private static byte[] apply(byte[] content, Change change) {
        if (change instanceof Cut c) {
            return Arrays.copyOf(content, (int) c.size);
        }
        Write w = (Write) change;
        byte[] out = Arrays.copyOf(content, (int) Math.max(content.length, w.position + w.data.length));
        System.arraycopy(w.data, 0, out, (int) w.position, w.data.length);
        return out;
    }

    @Override
    public synchronized int read(long position, byte[] out) {
        int n = (int) Math.max(0, Math.min(out.length, now.length - position));
        if (n > 0) {
            System.arraycopy(now, (int) position, out, 0, n);
        }
        return n;
    }

    @Override
    public synchronized void write(long position, byte[] data) {
        Write w = new Write(position, data.clone());
        try {
            power.use();
        } finally {
            pending.add(w);                                 // 就算这次写的时候停电，也可能写进去了一部分
        }
        now = apply(now, w);
    }

    @Override
    public synchronized void sync() {
        power.use();
        safe = now.clone();
        pending.clear();
    }

    @Override
    public synchronized long size() {
        return now.length;
    }

    @Override
    public synchronized void truncate(long size) {
        Cut c = new Cut(size);
        try {
            power.use();
        } finally {
            pending.add(c);
        }
        now = apply(now, c);
    }

    @Override
    public void close() {}
}
