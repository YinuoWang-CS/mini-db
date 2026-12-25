package minidb;

import java.nio.ByteBuffer;
import java.util.List;
import java.util.TreeMap;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** 测试共用的小工具。 */
final class TestDb {
    static final long FOREVER = Long.MAX_VALUE;
    static final Database.Options SMALL = new Database.Options(32, 40, 20_000, 3_000);

    private TestDb() {}

    /** 一个只在内存里的数据库，有一张表 t（id INT, n INT）。 */
    static Database inMemory(Database.Options options) {
        Database db = new Database(disk(), disk(), disk(), options);
        createTable(db);
        return db;
    }

    static int createTable(Database db) {
        return db.createTable("t", List.of(new Table.Column("id", Table.Type.INT), new Table.Column("n", Table.Type.INT))).id();
    }

    private static CrashDisk disk() {
        return new CrashDisk(new CrashDisk.Power(FOREVER));
    }

    static byte[] number(long n) {
        return ByteBuffer.allocate(8).putLong(n).array();
    }

    static long number(byte[] bytes) {
        return ByteBuffer.wrap(bytes).getLong();
    }

    /** 整张表的内容。 */
    static TreeMap<Long, byte[]> all(Transaction tx, int table) {
        TreeMap<Long, byte[]> out = new TreeMap<>();
        tx.scan(table, Long.MIN_VALUE, Long.MAX_VALUE, (key, value) -> {
            out.put(key, value);
            return true;
        });
        return out;
    }

    /** 在另一个线程里做一件事。 */
    static <T> CompletableFuture<T> later(Callable<T> work) {
        CompletableFuture<T> out = new CompletableFuture<>();
        Thread thread = new Thread(() -> {
            try {
                out.complete(work.call());
            } catch (Throwable e) {
                out.completeExceptionally(e);
            }
        });
        thread.setDaemon(true);
        thread.start();
        return out;
    }

    /** 确认它现在被锁挡住了，没有做完。 */
    static boolean isBlocked(CompletableFuture<?> work) throws Exception {
        try {
            work.get(150, TimeUnit.MILLISECONDS);
            return false;
        } catch (TimeoutException e) {
            return true;
        }
    }

    static <T> T finish(CompletableFuture<T> work) throws Exception {
        try {
            return work.get(10, TimeUnit.SECONDS);
        } catch (java.util.concurrent.ExecutionException e) {
            if (e.getCause() instanceof Exception cause) {
                throw cause;
            }
            throw e;
        }
    }
}
