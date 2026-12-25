package minidb;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 速度测试。用法：java -cp … minidb.Benchmark 空文件夹 > results/benchmark.json
 *
 * <p>数字和硬盘有很大关系，换一台电脑会不一样。看的是“同一台机器上，两种做法差几倍”。
 */
final class Benchmark {
    private static final int T = 1;
    private static final int SECONDS = 4;
    private static final PrintStream OUT = new PrintStream(System.out, true, StandardCharsets.UTF_8);

    private Benchmark() {}

    /** 怎么提交：直接提交，或者强迫大家一个一个来。 */
    private interface Commit {
        void run(Transaction tx);
    }

    public static void main(String[] args) throws Exception {
        Path root = Path.of(args[0]);
        List<String> parts = new ArrayList<>();
        parts.add(sync(root));
        parts.add(groupCommit(root, 0));
        parts.add(groupCommit(root, 2));
        parts.add(lookups(root));
        parts.add(longReader(root));
        parts.add(recovery(root));
        OUT.println("{\n" + String.join(",\n", parts) + "\n}");
    }

    // ------------------------------------------------------------ 一次 sync 要多久

    private static String sync(Path root) {
        double[] ms = new double[300];
        try (Disk disk = Disk.open(root.resolve("sync.tmp"))) {
            for (int i = 0; i < ms.length; i++) {
                long start = System.nanoTime();
                disk.write(i * 100L, new byte[100]);
                disk.sync();
                ms[i] = (System.nanoTime() - start) / 1e6;
            }
        }
        Arrays.sort(ms);
        log("一次写入加 sync：中位数 " + round(ms[150]) + " 毫秒");
        return "  \"一次写入加 sync（毫秒，中位数）\": " + round(ms[150]);
    }

    // ------------------------------------------------------------ 组提交

    /** 云电脑的 sync 特别快。extra 是每次 sync 再多等几毫秒，用来模拟普通的硬盘。 */
    private static String groupCommit(Path root, int extra) throws Exception {
        List<String> rows = new ArrayList<>();
        for (int threads : new int[] {1, 2, 4, 8, 16, 32}) {
            Object oneByOne = new Object();
            double[] alone = commits(root.resolve("alone" + extra + "-" + threads), extra, threads, tx -> {
                synchronized (oneByOne) {                       // 一次只让一个人提交，就没有机会合在一起 sync
                    tx.commit();
                }
            });
            double[] group = commits(root.resolve("group" + extra + "-" + threads), extra, threads, Transaction::commit);
            log("sync 多等 " + extra + " 毫秒，" + threads + " 个线程：一个一个提交 " + round(alone[0]) + " 次/秒，组提交 " + round(group[0]) + " 次/秒");
            rows.add("    {\"线程\": " + threads + ", \"一个一个提交（次/秒）\": " + Math.round(alone[0]) + ", \"组提交（次/秒）\": " + Math.round(group[0])
                    + ", \"组提交时每次 sync 完成几个事务\": " + round(group[1]) + "}");
        }
        return "  \"组提交" + (extra == 0 ? "" : "，每次 sync 多等 " + extra + " 毫秒") + "\": [\n" + String.join(",\n", rows) + "\n  ]";
    }

    /** 每个线程不停地改自己的行，每改一行就提交。返回每秒几次，和每次 sync 完成几个事务。 */
    private static double[] commits(Path folder, int extra, int threads, Commit commit) throws Exception {
        Files.createDirectories(folder);
        Disk log = new SlowDisk(Disk.open(folder.resolve("wal.log")), extra);
        try (Database db = new Database(Disk.open(folder.resolve("data.db")), Disk.open(folder.resolve("journal.db")), log, Database.Options.DEFAULT)) {
            table(db);
            AtomicBoolean running = new AtomicBoolean(true);
            AtomicLong done = new AtomicLong();
            List<Thread> all = new ArrayList<>();
            for (int t = 0; t < threads; t++) {
                long first = t * 1_000_000L;
                Thread thread = new Thread(() -> {
                    Random random = new Random(first);
                    while (running.get()) {
                        try (Transaction tx = db.begin(Isolation.READ_COMMITTED)) {
                            tx.put(T, first + random.nextInt(1000), new byte[100]);
                            commit.run(tx);
                        }
                        done.incrementAndGet();
                    }
                });
                thread.start();
                all.add(thread);
            }
            Thread.sleep(1000);                                 // 先跑一秒热身，不算
            long before = done.get();
            long syncs = db.syncs();
            long start = System.nanoTime();
            Thread.sleep(SECONDS * 1000L);
            double seconds = (System.nanoTime() - start) / 1e9;
            long count = done.get() - before;
            syncs = db.syncs() - syncs;
            running.set(false);
            for (Thread thread : all) {
                thread.join();
            }
            return new double[] {count / seconds, (double) count / Math.max(1, syncs)};
        }
    }

    // ------------------------------------------------------------ 用索引和不用索引

    private static String lookups(Path root) {
        int rows = 1_000_000;
        try (Database db = Database.open(root.resolve("lookups")); Session sql = new Session(db)) {
            sql.execute("CREATE TABLE person (id INT PRIMARY KEY, name TEXT, age INT)");
            Table table = db.table("person");
            Random random = new Random(1);
            long start = System.nanoTime();
            for (int from = 0; from < rows; from += 1000) {
                int first = from;
                db.run(Isolation.READ_COMMITTED, tx -> {
                    for (long id = first; id < first + 1000; id++) {
                        tx.put(table.id(), id, table.encodeRow(new Object[] {id, "名字" + random.nextInt(1000), (long) random.nextInt(100)}));
                    }
                    return null;
                });
            }
            double load = (System.nanoTime() - start) / 1e9;
            int queries = 200_000;
            for (int warm = 0; warm < 2; warm++) {              // 第一遍热身
                start = System.nanoTime();
                for (int i = 0; i < queries; i++) {
                    sql.execute("SELECT * FROM person WHERE id = " + random.nextInt(rows));
                }
            }
            double byKey = (System.nanoTime() - start) / 1e6 / queries;
            double scan = Double.MAX_VALUE;
            for (int i = 0; i < 5; i++) {
                start = System.nanoTime();
                // 找同样的一行，但是条件写成数据库用不上索引的样子
                sql.execute("SELECT COUNT(*) FROM person WHERE name = '没有这个人'");
                scan = Math.min(scan, (System.nanoTime() - start) / 1e6);
            }
            String how = sql.execute("EXPLAIN SELECT * FROM person WHERE id = 5").message();
            log("一百万行：按主键查 " + round4(byKey) + " 毫秒，全表扫描 " + round(scan) + " 毫秒；" + how);
            return "  \"一百万行的表\": {\"写入用时（秒）\": " + round(load) + ", \"按主键查一行（毫秒）\": " + round4(byKey) + ", \"全表扫描（毫秒）\": " + round(scan)
                    + ", \"差多少倍\": " + Math.round(scan / byKey) + ", \"树的高度\": " + db.height(table.id()) + "}";
        }
    }

    // ------------------------------------------------------------ 有人在做很长的查询时，别人还能不能写

    private static String longReader(Path root) throws Exception {
        List<String> rows = new ArrayList<>();
        for (Isolation isolation : new Isolation[] {null, Isolation.REPEATABLE_READ, Isolation.SERIALIZABLE}) {
            String name = isolation == null ? "没有长查询" : isolation == Isolation.REPEATABLE_READ ? "长查询用可重复读（多版本，不加锁）" : "长查询用可串行化（加表锁）";
            try (Database db = Database.open(root.resolve("reader" + rows.size()))) {
                table(db);
                db.run(Isolation.READ_COMMITTED, tx -> {
                    for (long i = 0; i < 100_000; i++) {
                        tx.put(T, i, number(1));
                    }
                    return null;
                });
                AtomicBoolean running = new AtomicBoolean(true);
                List<Long> waits = new ArrayList<>();
                Thread writer = new Thread(() -> {
                    Random random = new Random(1);
                    while (running.get()) {
                        long start = System.nanoTime();
                        long a = random.nextInt(100_000);
                        long b = random.nextInt(100_000);
                        db.run(Isolation.READ_COMMITTED, tx -> {
                            tx.put(T, a, number(number(tx.getForUpdate(T, a)) - 1));
                            tx.put(T, b, number(number(tx.getForUpdate(T, b)) + 1));
                            return null;
                        });
                        waits.add(System.nanoTime() - start);
                    }
                });
                writer.start();
                int[] reports = {0};
                long end = System.nanoTime() + SECONDS * 1_000_000_000L;
                while (System.nanoTime() < end) {
                    if (isolation == null) {
                        Thread.sleep(100);
                        continue;
                    }
                    long total = db.run(isolation, tx -> {      // 一份要做大约一秒的报表：扫描全表，边看边处理
                        long[] sum = {0};
                        tx.scan(T, 0, Long.MAX_VALUE, (key, value) -> {
                            sum[0] += number(value);
                            if (key % 1000 == 0) {
                                pause(10);
                            }
                            return true;
                        });
                        return sum[0];
                    });
                    if (total != 100_000) {
                        throw new IllegalStateException("报表的总数错了：" + total);
                    }
                    reports[0]++;
                }
                running.set(false);
                writer.join();
                double perSecond = waits.size() / (double) SECONDS;
                double slowest = waits.stream().mapToLong(Long::longValue).max().orElse(0) / 1e6;
                log(name + "：每秒写 " + round(perSecond) + " 次，最慢的一次等了 " + round(slowest) + " 毫秒，报表 " + reports[0] + " 份");
                rows.add("    {\"情况\": \"" + name + "\", \"每秒写入\": " + Math.round(perSecond) + ", \"最慢的一次写入（毫秒）\": " + round(slowest)
                        + ", \"做完的报表\": " + reports[0] + "}");
            }
        }
        return "  \"有人在做很长的查询时\": [\n" + String.join(",\n", rows) + "\n  ]";
    }

    // ------------------------------------------------------------ 恢复和检查点

    private static String recovery(Path root) throws IOException {
        Path folder = root.resolve("recovery");
        int transactions = 200_000;
        // 不让它自动做检查点，这样日志会很长
        Database.Options never = new Database.Options(4096, Integer.MAX_VALUE, Long.MAX_VALUE, 10_000);
        Path copy = root.resolve("copy");
        try (Database db = Database.open(folder, never)) {
            table(db);
            Random random = new Random(1);
            for (int i = 0; i < transactions; i += 100) {       // 一次提交 100 行，写得快一些
                db.run(Isolation.READ_COMMITTED, tx -> {
                    for (int k = 0; k < 100; k++) {
                        tx.put(T, random.nextInt(1_000_000), new byte[100]);
                    }
                    return null;
                });
            }
            Files.createDirectories(copy);                      // 没有正常关闭，直接复制文件：就像被杀掉了
            for (String name : List.of("data.db", "journal.db", "wal.log")) {
                Files.copy(folder.resolve(name), copy.resolve(name));
            }
        }
        long size = Files.size(copy.resolve("wal.log"));
        long start = System.nanoTime();
        try (Database db = Database.open(copy, never)) {
            double open = (System.nanoTime() - start) / 1e6;
            int pages = (Integer) db.stats().get("还没写回硬盘的页");
            start = System.nanoTime();
            db.checkpoint();
            double checkpoint = (System.nanoTime() - start) / 1e6;
            log("重放 " + db.replayed + " 个事务（" + size / 1_000_000 + " MB 日志）用了 " + round(open) + " 毫秒；检查点写 " + pages + " 页用了 " + round(checkpoint) + " 毫秒");
            return "  \"恢复\": {\"日志大小（MB）\": " + round(size / 1e6) + ", \"重放的行\": " + transactions + ", \"用时（毫秒）\": " + Math.round(open) + "},\n"
                    + "  \"检查点\": {\"写回的页\": " + pages + ", \"用时（毫秒）\": " + Math.round(checkpoint) + "}";
        }
    }

    // ------------------------------------------------------------ 小工具

    private record SlowDisk(Disk disk, int millis) implements Disk {
        @Override
        public void sync() {
            if (millis > 0) {
                pause(millis);
            }
            disk.sync();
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

    private static void table(Database db) {
        db.createTable("t", List.of(new Table.Column("id", Table.Type.INT), new Table.Column("n", Table.Type.INT)));
    }

    private static byte[] number(long n) {
        return ByteBuffer.allocate(8).putLong(n).array();
    }

    private static long number(byte[] bytes) {
        return ByteBuffer.wrap(bytes).getLong();
    }

    private static void pause(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String round(double n) {
        return String.format(Locale.ROOT, "%.1f", n);
    }

    private static String round4(double n) {
        return String.format(Locale.ROOT, "%.4f", n);
    }

    private static void log(String text) {
        new PrintStream(System.err, true, StandardCharsets.UTF_8).println(text);
    }
}
