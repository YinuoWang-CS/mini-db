package minidb;

import static minidb.TestDb.number;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 停电和被杀掉。要保证的只有一句话：
 * 告诉过用户“提交成功”的，一定都在；没有说成功的那一个，要么全在，要么全不在。
 */
class CrashTest {
    private static final int T = 1;

    /** 三个文件，和一个随时会停的电源。 */
    private static final class Machine {
        CrashDisk data;
        CrashDisk journal;
        CrashDisk log;

        Machine() {
            CrashDisk.Power on = new CrashDisk.Power(TestDb.FOREVER);
            data = new CrashDisk(on);
            journal = new CrashDisk(on);
            log = new CrashDisk(on);
        }

        /** 重新开机。再做 operations 次读写以后，又会停电。 */
        void restart(Random random, long operations) {
            CrashDisk.Power power = new CrashDisk.Power(operations);
            data = data.restart(random, power);
            journal = journal.restart(random, power);
            log = log.restart(random, power);
        }

        Database open() {
            return new Database(data, journal, log, TestDb.SMALL);
        }
    }

    /**
     * 不停地写，不停地停电，恢复到一半也会停电。每次重新打开，都要和自己记的账一样。
     * 一共 300 台机器，每台停电 12 次。
     */
    @Test
    void powerCutsAnywhere() {
        int cutsWhileOpening = 0;
        int commits = 0;
        int unsureKept = 0;
        int unsureLost = 0;
        for (int seed = 0; seed < 300; seed++) {
            Random random = new Random(seed);
            Machine machine = new Machine();
            try (Database db = machine.open()) {
                TestDb.createTable(db);
            }
            TreeMap<Long, byte[]> promised = new TreeMap<>();   // 告诉过用户“成功”的
            TreeMap<Long, byte[]> maybe = null;                 // 停电时正在提交的，结果不知道
            for (int life = 0; life < 12; life++) {
                machine.restart(random, random.nextInt(life % 3 == 0 ? 12 : 250));
                Database db;
                try {
                    db = machine.open();
                } catch (CrashDisk.PowerCut e) {
                    cutsWhileOpening++;
                    continue;
                }
                TreeMap<Long, byte[]> found = db.run(Isolation.READ_COMMITTED, tx -> TestDb.all(tx, T));
                assertEquals(found.size(), db.check().get("t"));
                if (maybe != null && same(maybe, found) && !same(promised, found)) {
                    promised = maybe;
                    unsureKept++;
                } else {
                    assertTrue(same(promised, found), "种子 " + seed + " 第 " + life + " 次开机：数据不对");
                    unsureLost += maybe == null ? 0 : 1;
                }
                maybe = null;
                try {
                    while (true) {
                        TreeMap<Long, byte[]> next = new TreeMap<>(promised);
                        try (Transaction tx = db.begin(Isolation.READ_COMMITTED)) {
                            for (int i = random.nextInt(12); i >= 0; i--) {
                                long key = random.nextInt(400);
                                if (random.nextInt(3) == 0) {
                                    tx.delete(T, key);
                                    next.remove(key);
                                } else {
                                    byte[] value = new byte[random.nextInt(120)];
                                    random.nextBytes(value);
                                    tx.put(T, key, value);
                                    next.put(key, value);
                                }
                            }
                            maybe = next;
                            tx.commit();
                            promised = next;
                            maybe = null;
                            commits++;
                        }
                    }
                } catch (CrashDisk.PowerCut | DbException e) {
                    // 停电也可能发生在提交成功以后的检查点里：那次提交不会报错，下一个事务会收到 DbException
                }
            }
        }
        // 保证这个测试真的测到了各种情况，不是碰巧通过
        assertTrue(cutsWhileOpening > 50, "恢复途中停电：" + cutsWhileOpening);
        assertTrue(commits > 5000, "提交次数：" + commits);
        assertTrue(unsureKept > 50 && unsureLost > 50, "不确定的事务，留下 " + unsureKept + "，丢掉 " + unsureLost);
    }

    /** 提交成功以后，顺便做的检查点失败了：这次提交不能报错，下一个事务要报错，重新打开以后数据都在。 */
    @Test
    void failedCheckpointDoesNotFailTheCommit() {
        CrashDisk.Power on = new CrashDisk.Power(TestDb.FOREVER);
        CrashDisk data = new CrashDisk(on);
        CrashDisk journal = new CrashDisk(on);
        CrashDisk log = new CrashDisk(on);
        WalTest.FailOnce flaky = new WalTest.FailOnce(journal);
        Database db = new Database(data, flaky, log, TestDb.SMALL);
        TestDb.createTable(db);
        flaky.failNext = true;
        long commits = 0;
        while (flaky.failNext) {                                // 日志够大的时候，会自动做检查点
            long key = commits++;
            db.run(Isolation.READ_COMMITTED, tx -> {
                tx.put(T, key, number(key));
                return null;
            });
        }
        assertThrows(DbException.class, () -> db.begin(Isolation.READ_COMMITTED));
        assertThrows(DbException.class, db::checkpoint);
        db.close();
        try (Database again = new Database(data, journal, log, TestDb.SMALL)) {
            assertEquals(commits, again.check().get("t"));
        }
    }

    private static boolean same(Map<Long, byte[]> a, Map<Long, byte[]> b) {
        return a.keySet().equals(b.keySet()) && a.entrySet().stream().allMatch(e -> Arrays.equals(e.getValue(), b.get(e.getKey())));
    }

    /**
     * 几个线程同时提交（一起 sync）时停电，重新打开，接着写，再停电。每个线程写自己的行，互相不影响。
     *
     * <p>sync 要等一小会儿，不然每次都只有一个事务，测不到“一组一起提交”。
     * 每次开机写的数字都不一样，这样上次没写完的日志如果又冒出来，能看出来。
     */
    @Test
    void powerCutWhileManyThreadsCommit() throws Exception {
        Database.Options oftenCheckpoint = new Database.Options(32, 40, 2_000, 3_000);      // 日志到了 2 KB 就做检查点
        int threads = 4;
        long commits = 0;
        long syncs = 0;
        for (int seed = 0; seed < 50; seed++) {
            Random random = new Random(seed);
            Machine machine = new Machine();
            try (Database db = machine.open()) {
                TestDb.createTable(db);
            }
            long[] promised = new long[threads];                // 说过成功的
            long[] trying = new long[threads];                  // 正在提交的，结果不知道
            for (int life = 1; life <= 10; life++) {
                // 一次开机久一点，一次很快又停电：上次剩下的半截日志还没有被盖掉
                machine.restart(random, life == 10 ? TestDb.FOREVER : random.nextInt(life % 2 == 0 ? 10 : 150));
                Database db;
                try {
                    db = new Database(machine.data, machine.journal, new WalTest.SlowDisk(machine.log, Duration.ofNanos(100_000)), oftenCheckpoint);
                } catch (CrashDisk.PowerCut e) {
                    continue;
                }
                try (Transaction tx = db.begin(Isolation.READ_COMMITTED)) {
                    for (int t = 0; t < threads; t++) {
                        byte[] a = tx.get(T, t * 10L);
                        assertArrayEquals(a, tx.get(T, t * 10L + 1), "一个事务只恢复了一半");
                        long found = a == null ? 0 : number(a);
                        assertTrue(found == promised[t] || found == trying[t], "种子 " + seed + " 第 " + life + " 次开机：线程 " + t
                                + " 答应了 " + promised[t] + "，正在写 " + trying[t] + "，恢复出来是 " + found);
                        promised[t] = found;
                    }
                }
                if (life == 10) {
                    break;                                      // 最后一次只检查
                }
                long first = life * 1000L;
                AtomicLong done = new AtomicLong();
                List<CompletableFuture<Object>> all = new ArrayList<>();
                for (int t = 0; t < threads; t++) {
                    int me = t;
                    all.add(TestDb.later(() -> {
                        try {
                            for (long n = first; ; n++) {
                                try (Transaction tx = db.begin(Isolation.READ_COMMITTED)) {
                                    trying[me] = n;
                                    tx.put(T, me * 10L, number(n));         // 两行一起改，恢复以后也要一样
                                    tx.put(T, me * 10L + 1, number(n));
                                    tx.commit();
                                    promised[me] = n;
                                    done.incrementAndGet();
                                }
                            }
                        } catch (CrashDisk.PowerCut | DbException e) {
                            return null;                                    // 停电了
                        }
                    }));
                }
                for (CompletableFuture<Object> one : all) {
                    TestDb.finish(one);
                }
                commits += done.get();
                syncs += db.syncs();
            }
        }
        assertTrue(commits > syncs * 1.5, commits + " 次提交，sync 了 " + syncs + " 次");
    }

    /**
     * 真的启动另一个 Java 程序，转账转到一半，用 kill -9 杀掉。
     * 注意：杀掉进程和停电不一样，操作系统的缓存还在。停电的情况由上面的假硬盘来测。
     */
    @Test
    void killedProcess(@TempDir Path folder) throws Exception {
        Random random = new Random(1);
        try (Database db = Database.open(folder)) {
            TestDb.createTable(db);
            db.run(Isolation.READ_COMMITTED, tx -> {
                for (long i = 0; i < 10; i++) {
                    tx.put(T, i, number(1000));
                }
                return null;
            });
        }
        Map<Integer, Long> promised = new HashMap<>();
        for (int round = 0; round < 5; round++) {
            Process child = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                    "-cp", System.getProperty("java.class.path"), Transfers.class.getName(), folder.toString())
                    .redirectError(ProcessBuilder.Redirect.INHERIT).start();
            int enough = 50 + random.nextInt(200);
            int seen = 0;
            try (BufferedReader out = new BufferedReader(new InputStreamReader(child.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = out.readLine()) != null) {       // 杀掉以后，管道里还没读的也要读完，那些也是答应过的
                    String[] words = line.split(" ");
                    if (words.length == 3 && words[2].equals("ok")) {
                        promised.merge(Integer.parseInt(words[0]), Long.parseLong(words[1]), Math::max);
                    }
                    if (++seen == enough) {
                        child.destroyForcibly();                // 就是 kill -9，程序没有机会做任何收尾
                    }
                }
            } catch (IOException e) {
                // 管道被切断，正常
            }
            assertTrue(child.waitFor(10, TimeUnit.SECONDS));
            assertFalse(child.exitValue() == 0, "应该是被杀掉的");
            try (Database db = Database.open(folder); Transaction tx = db.begin(Isolation.READ_COMMITTED)) {
                TreeMap<Long, byte[]> rows = TestDb.all(tx, T);
                assertEquals(10_000, rows.headMap(10L).values().stream().mapToLong(TestDb::number).sum(), "钱的总数变了");
                promised.forEach((thread, n) -> assertTrue(number(rows.get(100L + thread)) >= n,
                        "线程 " + thread + " 说第 " + n + " 次成功了，数据库里没有"));
            }
        }
        assertTrue(promised.values().stream().mapToLong(Long::longValue).sum() >= 250, "转账太少，没有测到什么：" + promised);
    }

    /** 被杀掉的那个程序：4 个线程不停地转账，每成功一次就打印一行。 */
    static final class Transfers {
        public static void main(String[] args) {
            Database db = Database.open(Path.of(args[0]));
            for (int t = 0; t < 4; t++) {
                int me = t;
                new Thread(() -> {
                    Random random = new Random();
                    while (true) {
                        long from = random.nextInt(10);
                        long to = (from + 1 + random.nextInt(9)) % 10;
                        long n = db.run(Isolation.SERIALIZABLE, tx -> {
                            byte[] old = tx.get(T, 100L + me);
                            long next = old == null ? 1 : number(old) + 1;
                            tx.put(T, from, number(number(tx.get(T, from)) - 1));
                            tx.put(T, to, number(number(tx.get(T, to)) + 1));
                            tx.put(T, 100L + me, number(next));
                            return next;
                        });
                        synchronized (System.out) {
                            System.out.println(me + " " + n + " ok");
                            System.out.flush();
                        }
                    }
                }).start();
            }
        }
    }

    @Test
    void sameFolderCannotBeOpenedTwice(@TempDir Path folder) {
        try (Database db = Database.open(folder)) {
            DbException error = assertThrows(DbException.class, () -> Database.open(folder));
            assertTrue(error.getMessage().contains("正在被"));
            TestDb.createTable(db);                             // 第一个还能用
        }
        try (Database db = Database.open(folder)) {             // 关掉以后可以再打开
            assertEquals(List.of("t"), db.tables());
        }
    }
}
