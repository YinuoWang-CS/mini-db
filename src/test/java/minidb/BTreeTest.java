package minidb;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class BTreeTest {
    private static final long FOREVER = Long.MAX_VALUE;
    private final CrashDisk data = new CrashDisk(new CrashDisk.Power(FOREVER));
    private final CrashDisk journal = new CrashDisk(new CrashDisk.Power(FOREVER));
    private final Pager pager = new Pager(data, journal, 64);
    private final BTree tree = BTree.create(pager);

    private static byte[] value(Random random, int max) {
        byte[] out = new byte[random.nextInt(max + 1)];
        random.nextBytes(out);
        return out;
    }

    /** 随机增、改、删 4 万次，每一步都和 Java 自带的有序表比较。 */
    @ParameterizedTest
    @ValueSource(longs = {1, 2, 3, 4})
    void sameAsTreeMap(long seed) {
        Random random = new Random(seed);
        TreeMap<Long, byte[]> model = new TreeMap<>();
        int range = 200 + random.nextInt(4000);
        for (int step = 0; step < 40_000; step++) {
            long key = random.nextInt(range) - range / 2;
            // 一阵子主要是加，一阵子主要是删，这样树会长高也会变矮
            boolean growing = step / 8000 % 2 == 0;
            if (random.nextInt(10) < (growing ? 7 : 3)) {
                byte[] v = value(random, random.nextInt(20) == 0 ? Node.MAX_VALUE : 60);
                assertArrayEquals(model.put(key, v), tree.put(key, v));
            } else {
                assertArrayEquals(model.remove(key), tree.delete(key));
            }
            if (step % 2000 == 0) {
                assertEquals(model.size(), tree.check());
                pager.checkpoint(step);                     // 经常写到硬盘再读回来，检查编码对不对
            }
            if (step % 50 == 0) {
                long q = random.nextInt(range) - range / 2;
                assertArrayEquals(model.get(q), tree.get(q));
                long to = q + random.nextInt(300);
                List<BTree.Entry> found = tree.scan(q, to, 1000);
                Map<Long, byte[]> want = model.subMap(q, true, to, true);
                assertEquals(List.copyOf(want.keySet()), found.stream().map(BTree.Entry::key).toList());
            }
        }
        assertEquals(model.size(), tree.check());
    }

    @Test
    void treeGrowsAndShrinksBack() {
        for (long i = 0; i < 60_000; i++) {
            tree.put(i, new byte[50]);
        }
        assertEquals(3, tree.height());
        assertEquals(60_000, tree.check());
        int pages = pager.pageCount();
        for (long i = 0; i < 60_000; i++) {
            tree.delete(i);
        }
        assertEquals(1, tree.height());
        assertEquals(0, tree.check());
        for (long i = 0; i < 60_000; i++) {
            tree.put(i, new byte[50]);
        }
        assertEquals(pages, pager.pageCount(), "删掉的页应该重复使用，文件不会一直变大");
    }

    /** 三层的大树，按随机的顺序删光。中间的节点也会合并和匀，每一行都要还能找到。 */
    @Test
    void bigTreeDeletedInRandomOrder() {
        List<Long> keys = new java.util.ArrayList<>();
        for (long i = 0; i < 60_000; i++) {
            tree.put(i * 3, new byte[50]);
            keys.add(i * 3);
        }
        java.util.Collections.shuffle(keys, new Random(5));
        for (int i = 0; i < keys.size(); i++) {
            assertTrue(tree.delete(keys.get(i)) != null, "第 " + i + " 次删除：找不到 " + keys.get(i));
            if (i % 3000 == 0) {
                assertEquals(keys.size() - i - 1, tree.check());
            }
        }
        assertEquals(0, tree.check());
        assertEquals(1, tree.height());
    }

    @Test
    void growingNumbersFillPagesCompletely() {
        for (long i = 0; i < 10_000; i++) {
            tree.put(i, new byte[50]);
        }
        double full = 10_000.0 * 60 / ((pager.pageCount() - 1) * (double) Node.CAPACITY);
        assertTrue(full > 0.9, "编号一直变大时，页应该几乎是满的，现在是 " + full);
    }

    @Test
    void smallestAndLargestKeys() {
        for (long key : new long[] {Long.MIN_VALUE, -1, 0, 1, Long.MAX_VALUE}) {
            tree.put(key, new byte[] {1});
        }
        assertEquals(5, tree.scan(Long.MIN_VALUE, Long.MAX_VALUE, 100).size());
        assertEquals(5, tree.check());
    }

    @Test
    void missingKeysAndTooLongRows() {
        assertNull(tree.get(5));
        assertNull(tree.delete(5));
        assertThrows(DbException.class, () -> tree.put(1, new byte[Node.MAX_VALUE + 1]));
        assertEquals(0, tree.check());
    }

    @Test
    void damagedPageIsReportedNotReturned() {
        tree.put(1, new byte[] {42});
        pager.checkpoint(1);
        data.write((long) tree.root * Node.PAGE_SIZE + 20, new byte[] {99});        // 硬盘上坏了一个字节
        Pager again = new Pager(data, journal, 64);
        DbException error = assertThrows(DbException.class, () -> new BTree(again, tree.root).get(1));
        assertTrue(error.getMessage().contains("校验码"));
    }

    /** 在检查点的每一步都停一次电。重新打开后，要么是旧的样子，要么是新的样子，不能是一半。 */
    @Test
    void powerCutAtEveryStepOfACheckpoint() {
        Random random = new Random(7);
        int finished = 0;
        int cuts = 0;
        while (finished < 20) {                             // 连续 20 次都没有停电，说明每一步都试过了
            CrashDisk.Power on = new CrashDisk.Power(FOREVER);
            CrashDisk d = new CrashDisk(on);
            CrashDisk j = new CrashDisk(on);
            Pager p = new Pager(d, j, 64);
            BTree t = BTree.create(p);
            for (long i = 0; i < 500; i++) {
                t.put(i, new byte[] {1});
            }
            p.checkpoint(1);
            for (long i = 0; i < 700; i++) {
                t.put(i, new byte[] {2, 2});
            }
            on.left = cuts;                                 // 再做几步就停电
            boolean done = false;
            try {
                p.checkpoint(2);
                done = true;
                finished++;
            } catch (CrashDisk.PowerCut e) {
                // 停电了，下面重新打开
            }
            cuts++;
            CrashDisk.Power next = new CrashDisk.Power(FOREVER);
            Pager after = new Pager(d.restart(random, next), j.restart(random, next), 64);
            BTree again = new BTree(after, t.root);
            long rows = again.check();
            boolean old = after.checkpointLsn() == 1;
            assertEquals(old ? 500 : 700, rows);
            assertEquals(old ? 1 : 2, again.get(499).length);
            assertTrue(!done || !old, "检查点做完了，就不能再变回旧的");
        }
        assertTrue(cuts > 25, "应该试过很多个停电的位置：" + cuts);
    }
}
