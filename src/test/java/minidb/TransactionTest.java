package minidb;

import static minidb.TestDb.number;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

/** 事务。前半部分是教科书里的几种异常：哪个隔离级别会发生，哪个不会。 */
class TransactionTest {
    private static final int T = 1;
    private final Database db = TestDb.inMemory(TestDb.SMALL);

    private void set(long key, long n) {
        db.run(Isolation.READ_COMMITTED, tx -> {
            tx.put(T, key, number(n));
            return null;
        });
    }

    private long read(long key) {
        return db.run(Isolation.READ_COMMITTED, tx -> number(tx.get(T, key)));
    }

    // ------------------------------------------------------------ 各种异常

    @ParameterizedTest
    @EnumSource(value = Isolation.class, names = {"READ_COMMITTED", "REPEATABLE_READ"})
    void noDirtyRead(Isolation isolation) {
        set(1, 10);
        Transaction writer = db.begin(Isolation.READ_COMMITTED);
        writer.put(T, 1, number(99));
        try (Transaction reader = db.begin(isolation)) {
            assertEquals(10, number(reader.get(T, 1)));         // 还没提交的修改，看不到；而且没有被挡住
        }
        writer.rollback();
        assertEquals(10, read(1));
    }

    /** 同一个事务读两次：读已提交会变，可重复读不会变。 */
    @Test
    void repeatableReadKeepsItsPicture() {
        set(1, 10);
        try (Transaction committed = db.begin(Isolation.READ_COMMITTED); Transaction repeatable = db.begin(Isolation.REPEATABLE_READ)) {
            assertEquals(10, number(committed.get(T, 1)));
            assertEquals(10, number(repeatable.get(T, 1)));
            set(1, 20);
            set(2, 5);
            db.run(Isolation.READ_COMMITTED, tx -> {
                tx.delete(T, 1);
                return null;
            });
            set(1, 30);
            assertEquals(30, number(committed.get(T, 1)));
            assertEquals(10, number(repeatable.get(T, 1)));
            assertNull(repeatable.get(T, 2));
            assertEquals(1, TestDb.all(repeatable, T).size());  // 扫描也看不到后来插入的行
            assertEquals(2, TestDb.all(committed, T).size());
        }
        assertEquals(0, db.oldVersions());                      // 没有人看了，旧版本要清理掉
    }

    /** 丢失更新：两个人都读到 10，都加 1，结果应该是 12。 */
    @Test
    void lostUpdate() {
        set(1, 10);
        // 读已提交，而且读的时候没有加锁：后写的把先写的盖掉了，这是会发生的
        Transaction a = db.begin(Isolation.READ_COMMITTED);
        Transaction b = db.begin(Isolation.READ_COMMITTED);
        long seenByA = number(a.get(T, 1));
        long seenByB = number(b.get(T, 1));
        a.put(T, 1, number(seenByA + 1));
        a.commit();
        b.put(T, 1, number(seenByB + 1));
        b.commit();
        assertEquals(11, read(1));

        // 可重复读：第二个人会失败，重新执行就对了
        set(1, 10);
        Transaction c = db.begin(Isolation.REPEATABLE_READ);
        Transaction d = db.begin(Isolation.REPEATABLE_READ);
        c.put(T, 1, number(number(c.get(T, 1)) + 1));
        long seenByD = number(d.get(T, 1));
        c.commit();
        assertThrows(DbException.Retry.class, () -> d.put(T, 1, number(seenByD + 1)));
        assertThrows(DbException.class, d::commit);
        db.run(Isolation.REPEATABLE_READ, tx -> {
            tx.put(T, 1, number(number(tx.get(T, 1)) + 1));
            return null;
        });
        assertEquals(12, read(1));
    }

    /** 读已提交，但是用“读并且锁住”，也不会丢失更新。 */
    @Test
    void selectForUpdatePreventsLostUpdate() throws Exception {
        set(1, 10);
        Transaction a = db.begin(Isolation.READ_COMMITTED);
        long seen = number(a.getForUpdate(T, 1));
        CompletableFuture<Object> other = TestDb.later(() -> db.run(Isolation.READ_COMMITTED, tx -> {
            tx.put(T, 1, number(number(tx.getForUpdate(T, 1)) + 1));
            return null;
        }));
        assertTrue(TestDb.isBlocked(other));
        a.put(T, 1, number(seen + 1));
        a.commit();
        TestDb.finish(other);
        assertEquals(12, read(1));
    }

    /**
     * 写偏差：规定至少要有一个医生值班。两个医生都看到“现在有两个人”，都请假了。
     * 可重复读会发生，因为他们改的不是同一行；可串行化不会。
     */
    @Test
    void writeSkew() throws Exception {
        set(1, 1);
        set(2, 1);
        Transaction a = db.begin(Isolation.REPEATABLE_READ);
        Transaction b = db.begin(Isolation.REPEATABLE_READ);
        assertEquals(2, number(a.get(T, 1)) + number(a.get(T, 2)));
        assertEquals(2, number(b.get(T, 1)) + number(b.get(T, 2)));
        a.put(T, 1, number(0));
        b.put(T, 2, number(0));
        a.commit();
        b.commit();
        assertEquals(0, read(1) + read(2), "可重复读挡不住写偏差");

        set(1, 1);
        set(2, 1);
        List<CompletableFuture<Object>> doctors = new ArrayList<>();
        for (long me = 1; me <= 2; me++) {
            long doctor = me;
            doctors.add(TestDb.later(() -> db.run(Isolation.SERIALIZABLE, tx -> {
                long onDuty = number(tx.get(T, 1)) + number(tx.get(T, 2));
                sleep(50);                                      // 保证两个人真的同时在看
                if (onDuty > 1) {
                    tx.put(T, doctor, number(0));
                }
                return null;
            })));
        }
        for (CompletableFuture<Object> doctor : doctors) {
            TestDb.finish(doctor);
        }
        assertEquals(1, read(1) + read(2), "可串行化：第二个人重新执行，发现只剩自己了");
    }

    /** 幻读：数两次行数，中间别人插入了一行。可串行化会让插入的人等着。 */
    @Test
    void phantom() throws Exception {
        set(1, 1);
        try (Transaction reader = db.begin(Isolation.SERIALIZABLE)) {
            assertEquals(1, TestDb.all(reader, T).size());
            CompletableFuture<Object> writer = TestDb.later(() -> {
                set(2, 1);
                return null;
            });
            assertTrue(TestDb.isBlocked(writer));
            assertEquals(1, TestDb.all(reader, T).size());
            reader.commit();
            TestDb.finish(writer);
        }
        // 查一个不存在的键，也要锁住，不能让别人插进来
        try (Transaction reader = db.begin(Isolation.SERIALIZABLE)) {
            assertNull(reader.get(T, 3));
            CompletableFuture<Object> writer = TestDb.later(() -> {
                set(3, 1);
                return null;
            });
            assertTrue(TestDb.isBlocked(writer));
            reader.rollback();
            TestDb.finish(writer);
        }
    }

    /** 读已提交：一次扫描的前半段和后半段，看到的要是同一个时刻。 */
    @Test
    void oneScanSeesOneMoment() {
        for (long i = 0; i < 1000; i++) {
            set(i, 0);
        }
        try (Transaction tx = db.begin(Isolation.READ_COMMITTED)) {
            long[] sum = {0};
            tx.scan(T, 0, 999, (key, value) -> {
                if (key == 10) {                                // 扫描到一半，别人把第 0 行的数挪到第 999 行
                    db.run(Isolation.READ_COMMITTED, other -> {
                        other.put(T, 0, number(-7));
                        other.put(T, 999, number(7));
                        return null;
                    });
                }
                sum[0] += number(value);
                return true;
            });
            assertEquals(0, sum[0]);
        }
    }

    // ------------------------------------------------------------ 基本规则

    @Test
    void seesOwnWritesAndRollsBack() {
        set(1, 1);
        set(5, 5);
        try (Transaction tx = db.begin(Isolation.REPEATABLE_READ)) {
            tx.put(T, 1, number(100));
            tx.put(T, 3, number(3));
            tx.delete(T, 5);
            assertEquals(100, number(tx.get(T, 1)));
            assertNull(tx.get(T, 5));
            assertEquals(List.of(1L, 3L), List.copyOf(TestDb.all(tx, T).keySet()));
        }                                                       // 没有提交
        db.run(Isolation.READ_COMMITTED, tx -> {
            assertEquals(List.of(1L, 5L), List.copyOf(TestDb.all(tx, T).keySet()));
            return null;
        });
        assertEquals(1, read(1));
        assertEquals(0, (int) db.stats().get("现在的锁"));
    }

    @Test
    void finishedTransactionRefusesWork() {
        Transaction tx = db.begin(Isolation.READ_COMMITTED);
        tx.commit();
        assertThrows(DbException.class, () -> tx.get(T, 1));
        assertThrows(DbException.class, tx::commit);
        tx.rollback();                                          // 多回滚一次没有关系
    }

    @Test
    void tooLongRowIsRefusedBeforeLogging() {
        try (Transaction tx = db.begin(Isolation.READ_COMMITTED)) {
            assertThrows(DbException.class, () -> tx.put(T, 1, new byte[Node.MAX_VALUE + 1]));
            tx.put(T, 1, new byte[Node.MAX_VALUE]);
            tx.commit();
        }
        assertEquals(1, db.check().get("t"));
    }

    @Test
    void stopsScanningWhenToldTo() {
        for (long i = 0; i < 1000; i++) {
            set(i, i);
        }
        List<Long> seen = new ArrayList<>();
        try (Transaction tx = db.begin(Isolation.READ_COMMITTED)) {
            tx.scan(T, 100, 900, (key, value) -> {
                seen.add(key);
                return seen.size() < 3;
            });
        }
        assertEquals(List.of(100L, 101L, 102L), seen);
    }

    // ------------------------------------------------------------ 随机测试

    /** 同时开着很多快照，随便改。每个快照看到的，要一直和它开始时的样子完全一样。 */
    @ParameterizedTest
    @ValueSource(longs = {1, 2, 3})
    void oldSnapshotsNeverChange(long seed) {
        Random random = new Random(seed);
        TreeMap<Long, byte[]> now = new TreeMap<>();
        List<Transaction> open = new ArrayList<>();
        List<TreeMap<Long, byte[]>> pictures = new ArrayList<>();
        for (int step = 0; step < 1500; step++) {
            try (Transaction tx = db.begin(Isolation.READ_COMMITTED)) {
                for (int i = random.nextInt(8); i >= 0; i--) {
                    long key = random.nextInt(600);
                    byte[] value = random.nextInt(3) == 0 ? null : number(random.nextLong());
                    if (value == null) {
                        tx.delete(T, key);
                        now.remove(key);
                    } else {
                        tx.put(T, key, value);
                        now.put(key, value);
                    }
                }
                tx.commit();
            }
            if (random.nextInt(20) == 0) {
                open.add(db.begin(Isolation.REPEATABLE_READ));
                pictures.add(new TreeMap<>(now));
            }
            if (!open.isEmpty()) {
                int pick = random.nextInt(open.size());
                long key = random.nextInt(600);
                assertArrayEquals(pictures.get(pick).get(key), open.get(pick).get(T, key));
                if (random.nextInt(10) == 0) {
                    assertSame(pictures.get(pick), TestDb.all(open.get(pick), T));
                }
                if (random.nextInt(25) == 0) {
                    open.remove(pick).close();
                    pictures.remove(pick);
                }
            }
        }
        open.forEach(Transaction::close);
        assertEquals(0, db.oldVersions());
        assertEquals(now.size(), db.check().get("t"));
    }

    private static void assertSame(TreeMap<Long, byte[]> want, TreeMap<Long, byte[]> have) {
        assertEquals(want.keySet(), have.keySet());
        want.forEach((key, value) -> assertArrayEquals(value, have.get(key)));
    }

    /** 8 个线程随机转账。不管哪个隔离级别，钱的总数都不能变，任何时候看都不能变。 */
    @ParameterizedTest
    @EnumSource(Isolation.class)
    void moneyIsNeverCreatedOrLost(Isolation isolation) throws Exception {
        int accounts = 12;
        for (long i = 0; i < accounts; i++) {
            set(i, 1000);
        }
        AtomicBoolean running = new AtomicBoolean(true);
        CompletableFuture<Integer> auditor = TestDb.later(() -> {
            int looks = 0;
            while (running.get() || looks == 0) {
                long total = db.run(Isolation.REPEATABLE_READ, tx -> TestDb.all(tx, T).values().stream().mapToLong(TestDb::number).sum());
                assertEquals(1000 * accounts, total);
                looks++;
            }
            return looks;
        });
        List<CompletableFuture<Object>> people = new ArrayList<>();
        for (int p = 0; p < 8; p++) {
            Random random = new Random(p);
            people.add(TestDb.later(() -> {
                for (int i = 0; i < 150; i++) {
                    long from = random.nextInt(accounts);
                    long to = (from + 1 + random.nextInt(accounts - 1)) % accounts;
                    long amount = random.nextInt(50);
                    db.run(isolation, tx -> {
                        // 读已提交要自己锁住再读；另外两个级别，数据库会发现冲突
                        boolean lock = isolation == Isolation.READ_COMMITTED;
                        long a = number(lock ? tx.getForUpdate(T, from) : tx.get(T, from));
                        long b = number(lock ? tx.getForUpdate(T, to) : tx.get(T, to));
                        tx.put(T, from, number(a - amount));
                        tx.put(T, to, number(b + amount));
                        return null;
                    });
                }
                return null;
            }));
        }
        for (CompletableFuture<Object> person : people) {
            person.get(60, java.util.concurrent.TimeUnit.SECONDS);
        }
        running.set(false);
        assertTrue(TestDb.finish(auditor) > 0);
        long total = db.run(Isolation.READ_COMMITTED, tx -> TestDb.all(tx, T).values().stream().mapToLong(TestDb::number).sum());
        assertEquals(1000 * accounts, total);
        assertEquals(0, (int) db.stats().get("现在的锁"));
        assertEquals(0, db.oldVersions());
        assertNotNull(db.check().get("t"));
    }

    /** sync 很慢的时候，16 个线程一起提交，应该一次 sync 完成好几个事务。 */
    @Test
    void manyCommitsShareOneSync() throws Exception {
        CrashDisk.Power on = new CrashDisk.Power(TestDb.FOREVER);
        Database slow = new Database(new CrashDisk(on), new CrashDisk(on), new WalTest.SlowDisk(new CrashDisk(on), Duration.ofMillis(5)), Database.Options.DEFAULT);
        TestDb.createTable(slow);
        List<CompletableFuture<Object>> all = new ArrayList<>();
        for (int t = 0; t < 16; t++) {
            long row = t;
            all.add(TestDb.later(() -> {
                for (long n = 0; n < 20; n++) {
                    try (Transaction tx = slow.begin(Isolation.READ_COMMITTED)) {
                        tx.put(T, row, number(n));
                        tx.commit();
                    }
                }
                return null;
            }));
        }
        for (CompletableFuture<Object> one : all) {
            TestDb.finish(one);
        }
        assertEquals(16, slow.check().get("t"));
        assertTrue(slow.syncs() < 100, "321 次提交，sync 了 " + slow.syncs() + " 次");
    }

    /**
     * 很多事务一起提交的时候，必须按日志的顺序改 B+ 树。
     * 不然后面的号码先改完，新开的快照会以为前面的也改完了，读两次就会不一样。
     */
    @Test
    void snapshotsStayTheSameWhileManyCommitTogether() throws Exception {
        CrashDisk.Power on = new CrashDisk.Power(TestDb.FOREVER);
        Database slow = new Database(new CrashDisk(on), new CrashDisk(on), new WalTest.SlowDisk(new CrashDisk(on), Duration.ofMillis(1)), Database.Options.DEFAULT);
        TestDb.createTable(slow);
        AtomicBoolean running = new AtomicBoolean(true);
        List<CompletableFuture<Object>> writers = new ArrayList<>();
        for (int w = 0; w < 12; w++) {
            long row = w * 10L;
            writers.add(TestDb.later(() -> {
                for (long n = 1; running.get(); n++) {
                    try (Transaction tx = slow.begin(Isolation.READ_COMMITTED)) {
                        tx.put(T, row, number(n));
                        tx.put(T, row + 1, number(n));
                        tx.commit();
                    }
                    try (Transaction look = slow.begin(Isolation.REPEATABLE_READ)) {
                        assertEquals(n, number(look.get(T, row)), "刚提交成功，自己却看不到");
                    }
                }
                return null;
            }));
        }
        long end = System.nanoTime() + 1_500_000_000L;
        int looks = 0;
        while (System.nanoTime() < end) {
            try (Transaction tx = slow.begin(Isolation.REPEATABLE_READ)) {
                TreeMap<Long, byte[]> first = TestDb.all(tx, T);
                Thread.sleep(2);
                assertSame(first, TestDb.all(tx, T));
                for (long row = 0; row < 120; row += 10) {
                    assertArrayEquals(first.get(row), first.get(row + 1), "一个事务只看到了一半");
                }
                looks++;
            }
        }
        running.set(false);
        for (CompletableFuture<Object> writer : writers) {
            TestDb.finish(writer);
        }
        assertTrue(looks > 50, "看的次数太少：" + looks);
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }
}
