package minidb;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import minidb.LockManager.Mode;
import minidb.LockManager.Target;
import org.junit.jupiter.api.Test;

class LockManagerTest {
    private static final Target ROW = Target.row(1, 1);
    private static final Target OTHER = Target.row(1, 2);
    private static final Target THIRD = Target.row(1, 3);
    private final LockManager locks = new LockManager(5_000);

    private CompletableFuture<Boolean> ask(long tx, Target target, Mode mode) {
        return TestDb.later(() -> {
            locks.lock(tx, target, mode);
            return true;
        });
    }

    /** 哪些锁可以同时存在，和教科书上的表一样。 */
    @Test
    void whichLocksCanLiveTogether() {
        LockManager quick = new LockManager(1);
        List<String> together = new java.util.ArrayList<>();
        for (Mode a : Mode.values()) {
            for (Mode b : Mode.values()) {
                quick.lock(1, ROW, a);
                try {
                    quick.lock(2, ROW, b);
                    together.add(a + "+" + b);
                } catch (DbException.Retry e) {
                    // 不能同时存在
                }
                quick.releaseAll(1);
                quick.releaseAll(2);
            }
        }
        assertEquals(List.of("IS+IS", "IS+IX", "IS+S", "IX+IS", "IX+IX", "S+IS", "S+S"), together);
        assertEquals(0, quick.size());
    }

    @Test
    void writerWaitsForReader() throws Exception {
        locks.lock(1, ROW, Mode.S);
        CompletableFuture<Boolean> writer = ask(2, ROW, Mode.X);
        assertTrue(TestDb.isBlocked(writer));
        long start = System.nanoTime();
        locks.releaseAll(1);
        assertTrue(TestDb.finish(writer));
        assertTrue(System.nanoTime() - start < 1_000_000_000L, "放锁以后要马上叫醒等的人，不是等到超时");
        locks.releaseAll(2);
    }

    /** 有人在排队等着写，后来的读要排在他后面。不然一直有人读，写的人永远等不到。 */
    @Test
    void laterReadersQueueBehindWriter() throws Exception {
        locks.lock(1, ROW, Mode.S);
        CompletableFuture<Boolean> writer = ask(2, ROW, Mode.X);
        assertTrue(TestDb.isBlocked(writer));
        CompletableFuture<Boolean> reader = ask(3, ROW, Mode.S);
        assertTrue(TestDb.isBlocked(reader));
        locks.releaseAll(1);
        TestDb.finish(writer);
        assertTrue(TestDb.isBlocked(reader));
        locks.releaseAll(2);
        TestDb.finish(reader);
    }

    @Test
    void sameTransactionNeverBlocksItself() {
        locks.lock(1, ROW, Mode.S);
        assertDoesNotThrow(() -> locks.lock(1, ROW, Mode.X));
        assertDoesNotThrow(() -> locks.lock(1, ROW, Mode.S));
        locks.lock(1, Target.table(1), Mode.S);
        locks.lock(1, Target.table(1), Mode.IX);
        CompletableFuture<Boolean> other = ask(2, Target.table(1), Mode.IS);
        assertTrue(assertDoesNotThrow(() -> TestDb.isBlocked(other)), "S 加 IX 应该当成 X，别人不能进来");
        locks.releaseAll(1);
    }

    @Test
    void deadlockOfTwoKillsTheYounger() throws Exception {
        locks.lock(1, ROW, Mode.X);
        locks.lock(2, OTHER, Mode.X);
        CompletableFuture<Boolean> older = ask(1, OTHER, Mode.X);
        assertTrue(TestDb.isBlocked(older));
        long start = System.nanoTime();
        assertThrows(DbException.Retry.class, () -> locks.lock(2, ROW, Mode.X));
        assertTrue(System.nanoTime() - start < 1_000_000_000L, "应该马上发现，不是等到超时");
        locks.releaseAll(2);
        TestDb.finish(older);
        assertEquals(1, locks.deadlocks());
    }

    /** 被选中的不一定是最后来的那个人。老的事务最后来，失败的还是年轻的。 */
    @Test
    void deadlockOfThree() throws Exception {
        locks.lock(1, ROW, Mode.X);
        locks.lock(2, OTHER, Mode.X);
        locks.lock(3, THIRD, Mode.X);
        CompletableFuture<Boolean> two = ask(2, THIRD, Mode.X);     // 2 等 3
        assertTrue(TestDb.isBlocked(two));
        CompletableFuture<Boolean> three = ask(3, ROW, Mode.X);     // 3 等 1
        assertTrue(TestDb.isBlocked(three));
        CompletableFuture<Boolean> one = ask(1, OTHER, Mode.X);     // 1 等 2，绕成一圈
        assertThrows(DbException.Retry.class, () -> TestDb.finish(three));
        locks.releaseAll(3);
        TestDb.finish(two);
        locks.releaseAll(2);
        TestDb.finish(one);
        locks.releaseAll(1);
        assertEquals(0, locks.size());
    }

    /** 两个人都在读同一行，又都想改它：典型的死锁。 */
    @Test
    void twoUpgradesDeadlock() throws Exception {
        locks.lock(1, ROW, Mode.S);
        locks.lock(2, ROW, Mode.S);
        CompletableFuture<Boolean> older = ask(1, ROW, Mode.X);
        assertTrue(TestDb.isBlocked(older));
        assertThrows(DbException.Retry.class, () -> locks.lock(2, ROW, Mode.X));
        locks.releaseAll(2);
        TestDb.finish(older);
    }

    /** 我在读，别人排队等着写，这时我也想写：我要先得到，不能排到他后面，不然就变成互相等。 */
    @Test
    void upgradeGoesBeforeTheQueue() throws Exception {
        locks.lock(1, ROW, Mode.S);
        CompletableFuture<Boolean> writer = ask(2, ROW, Mode.X);
        assertTrue(TestDb.isBlocked(writer));
        locks.lock(1, ROW, Mode.X);
        assertTrue(TestDb.isBlocked(writer));
        assertEquals(0, locks.deadlocks());
        locks.releaseAll(1);
        TestDb.finish(writer);
    }

    @Test
    void waitingIsNotDeadlock() throws Exception {
        locks.lock(1, ROW, Mode.X);
        CompletableFuture<Boolean> two = ask(2, ROW, Mode.X);
        CompletableFuture<Boolean> three = ask(3, ROW, Mode.X);
        assertTrue(TestDb.isBlocked(two));
        assertTrue(TestDb.isBlocked(three));
        locks.releaseAll(1);
        CompletableFuture<Object> first = CompletableFuture.anyOf(two, three);
        TestDb.finish(first);
        locks.releaseAll(two.isDone() ? 2 : 3);
        TestDb.finish(two);
        TestDb.finish(three);
        assertEquals(0, locks.deadlocks());
    }

    @Test
    void timeoutGivesUpAndLeavesTheQueue() {
        LockManager quick = new LockManager(50);
        quick.lock(1, ROW, Mode.X);
        assertThrows(DbException.Retry.class, () -> quick.lock(2, ROW, Mode.X));
        quick.releaseAll(1);
        assertDoesNotThrow(() -> quick.lock(3, ROW, Mode.X));
        quick.releaseAll(3);
        assertEquals(0, quick.size());
        assertFalse(quick.deadlocks() > 0);
    }
}
