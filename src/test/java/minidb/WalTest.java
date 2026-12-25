package minidb;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class WalTest {

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    private static List<String> replay(Disk disk) {
        List<String> out = new ArrayList<>();
        new Wal(disk).replay(record -> out.add(new String(record, StandardCharsets.UTF_8)));
        return out;
    }

    @Test
    void replaysInOrder() {
        CrashDisk disk = new CrashDisk(new CrashDisk.Power(TestDb.FOREVER));
        Wal wal = new Wal(disk);
        for (int i = 0; i < 100; i++) {
            wal.append(bytes("第" + i + "条"));
            wal.sync();
        }
        List<String> found = replay(disk);
        assertEquals(100, found.size());
        assertEquals("第99条", found.get(99));
    }

    /** 最后一条不管断在哪个字节，都要被丢掉，前面的都要在。之后还能接着写。 */
    @Test
    void tornTailIsDropped() {
        CrashDisk whole = new CrashDisk(new CrashDisk.Power(TestDb.FOREVER));
        Wal wal = new Wal(whole);
        wal.append(bytes("第一条"));
        wal.append(bytes("第二条"));
        long good = wal.size();
        wal.append(bytes("第三条"));
        long end = wal.size();
        byte[] content = new byte[(int) end];
        whole.read(0, content);
        for (int cut = (int) good; cut < end; cut++) {
            CrashDisk disk = new CrashDisk(new CrashDisk.Power(TestDb.FOREVER));
            disk.write(0, java.util.Arrays.copyOf(content, cut));
            Wal again = new Wal(disk);
            AtomicInteger count = new AtomicInteger();
            again.replay(record -> count.incrementAndGet());
            assertEquals(2, count.get());
            again.append(bytes("新的第三条"));
            assertEquals(List.of("第一条", "第二条", "新的第三条"), replay(disk));
        }
    }

    /** 任何一个字节坏了，都要能发现。坏的那条和后面的都不要。 */
    @Test
    void damagedByteIsNoticed() {
        CrashDisk whole = new CrashDisk(new CrashDisk.Power(TestDb.FOREVER));
        Wal wal = new Wal(whole);
        wal.append(bytes("第一条"));
        long first = wal.size();
        wal.append(bytes("第二条"));
        long end = wal.size();
        byte[] content = new byte[(int) end];
        whole.read(0, content);
        for (int i = (int) first; i < end; i++) {
            byte[] bad = content.clone();
            bad[i] ^= 1;
            CrashDisk disk = new CrashDisk(new CrashDisk.Power(TestDb.FOREVER));
            disk.write(0, bad);
            assertEquals(List.of("第一条"), replay(disk), "第 " + i + " 个字节坏了没有发现");
        }
    }

    /** sync 返回以后马上停电，之前写的一定都在。 */
    @Test
    void durableMeansDurable() {
        for (int seed = 0; seed < 200; seed++) {
            Random random = new Random(seed);
            CrashDisk disk = new CrashDisk(new CrashDisk.Power(5 + random.nextInt(40)));
            Wal wal = new Wal(disk);
            int promised = 0;
            try {
                while (true) {
                    int group = 1 + random.nextInt(3);
                    for (int i = 1; i <= group; i++) {
                        wal.append(bytes("第" + (promised + i) + "条"));
                    }
                    wal.sync();
                    promised += group;
                }
            } catch (CrashDisk.PowerCut e) {
                List<String> found = replay(disk.restart(random, new CrashDisk.Power(TestDb.FOREVER)));
                assertTrue(found.size() >= promised, "答应了 " + promised + " 条，只剩 " + found.size() + " 条");
                for (int i = 0; i < found.size(); i++) {
                    assertEquals("第" + (i + 1) + "条", found.get(i));
                }
            }
        }
    }

    /** sync 失败一次以后，就算下一次 sync 说成功，也不能再相信这个文件。 */
    @Test
    void failedSyncStopsEverything() {
        CrashDisk disk = new CrashDisk(new CrashDisk.Power(TestDb.FOREVER));
        FailOnce flaky = new FailOnce(disk);
        Wal wal = new Wal(flaky);
        wal.append(bytes("好的"));
        wal.sync();
        flaky.failNext = true;
        wal.append(bytes("这条不知道有没有写进去"));
        assertThrows(java.io.UncheckedIOException.class, wal::sync);
        assertThrows(DbException.class, wal::sync);
        assertThrows(DbException.class, () -> wal.append(bytes("之后的都要拒绝")));
    }

    /** 每次 sync 都要等一会儿，像真的硬盘。 */
    static final class SlowDisk extends Wrapper {
        private final Duration wait;

        SlowDisk(Disk disk, Duration wait) {
            super(disk);
            this.wait = wait;
        }

        @Override
        public void sync() {
            try {
                Thread.sleep(wait);
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
            super.sync();
        }
    }

    static final class FailOnce extends Wrapper {
        boolean failNext;

        FailOnce(Disk disk) {
            super(disk);
        }

        @Override
        public void sync() {
            if (failNext) {
                failNext = false;
                throw new java.io.UncheckedIOException(new java.io.IOException("硬盘出错"));
            }
            super.sync();
        }
    }

    private static class Wrapper implements Disk {
        private final Disk disk;

        Wrapper(Disk disk) {
            this.disk = disk;
        }

        @Override
        public int read(long position, byte[] out) {
            return disk.read(position, out);
        }

        @Override
        public void write(long position, byte[] data) {
            disk.write(position, data);
        }

        @Override
        public void sync() {
            disk.sync();
        }

        @Override
        public long size() {
            return disk.size();
        }

        @Override
        public void truncate(long size) {
            disk.truncate(size);
        }

        @Override
        public void close() {
            disk.close();
        }
    }
}
