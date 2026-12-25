package minidb;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.NavigableMap;
import java.util.TreeMap;
import minidb.LockManager.Mode;
import minidb.LockManager.Target;

/**
 * 一个事务：一组操作，要么全部成功，要么全部不算。
 *
 * <p>修改先只记在自己的 writes 里，别人看不到。提交时才写日志、改 B+ 树。
 * 所以回滚非常简单：把 writes 扔掉就行。
 *
 * <p>一个事务只能给一个线程用。
 */
public final class Transaction implements AutoCloseable {

    /** 扫描时，每看到一行就调用一次。返回 false 表示不用再往下看了。 */
    interface Visitor {
        boolean row(long key, byte[] value);
    }

    private static final int BATCH = 256;

    final long id;
    final long snapshot;                                        // 只有可重复读才用
    private final Isolation isolation;
    private final Database db;
    /** 我改过的行：表 → 键 → 新的值。值是 null 表示删除。 */
    final Map<Integer, TreeMap<Long, byte[]>> writes = new TreeMap<>();
    /** 现在这一句改了什么。一句执行到一半失败时，按相反的顺序改回去。 */
    private Deque<Runnable> undo;
    private boolean open = true;

    Transaction(Database db, long id, Isolation isolation, long snapshot) {
        this.db = db;
        this.id = id;
        this.isolation = isolation;
        this.snapshot = snapshot;
    }

    public Isolation isolation() {
        return isolation;
    }

    public boolean isOpen() {
        return open;
    }

    // ------------------------------------------------------------ 读

    byte[] get(int table, long key) {
        requireOpen();
        TreeMap<Long, byte[]> mine = writes.get(table);
        if (mine != null && mine.containsKey(key)) {
            return mine.get(key);                               // 自己改过的，先看自己的
        }
        if (isolation == Isolation.SERIALIZABLE) {
            lock(Target.table(table), Mode.IS);
            lock(Target.row(table, key), Mode.S);               // 键不存在也锁住，这样别人不能插进来
        }
        return db.read(table, key, isolation == Isolation.REPEATABLE_READ ? snapshot : Database.LATEST);
    }

    /** 读一行并且锁住它，准备修改。读到的一定是最新的，不会把别人刚改的值覆盖掉。 */
    byte[] getForUpdate(int table, long key) {
        requireOpen();
        lockForWrite(table, key);
        TreeMap<Long, byte[]> mine = writes.get(table);
        return mine != null && mine.containsKey(key) ? mine.get(key) : db.read(table, key, Database.LATEST);
    }

    /** 按主键从小到大，看 from 到 to（都包含）的每一行。 */
    void scan(int table, long from, long to, Visitor visitor) {
        requireOpen();
        if (from > to) {
            return;
        }
        if (isolation == Isolation.SERIALIZABLE) {
            lock(Target.table(table), Mode.S);                  // 锁整张表，防止“幻读”：别人往范围里插入新的行
        }
        // 读已提交：这一次扫描期间也用同一张照片，不然一次查询的前半段和后半段会对不上
        boolean temporary = isolation == Isolation.READ_COMMITTED;
        long seen = switch (isolation) {
            case REPEATABLE_READ -> snapshot;
            case READ_COMMITTED -> db.openSnapshot();
            case SERIALIZABLE -> Database.LATEST;
        };
        try {
            NavigableMap<Long, byte[]> mine = writes.getOrDefault(table, new TreeMap<>());
            long next = from;
            while (true) {                                      // 一批一批地读，不会长时间挡住别人提交
                Database.Batch batch = db.scan(table, next, to, seen, BATCH);
                NavigableMap<Long, byte[]> rows = batch.rows();
                rows.putAll(mine.subMap(next, true, batch.upTo(), true));
                for (Map.Entry<Long, byte[]> row : rows.entrySet()) {
                    if (row.getValue() != null && !visitor.row(row.getKey(), row.getValue())) {
                        return;
                    }
                }
                if (batch.upTo() >= to) {
                    return;
                }
                next = batch.upTo() + 1;
            }
        } finally {
            if (temporary) {
                db.closeSnapshot(seen);
            }
        }
    }

    // ------------------------------------------------------------ 写

    void put(int table, long key, byte[] value) {
        requireOpen();
        if (value != null && value.length > Node.MAX_VALUE) {   // 要在写日志之前检查，日志写了就不能反悔了
            throw new DbException("一行太长了：" + value.length + " 字节，最多 " + Node.MAX_VALUE);
        }
        lockForWrite(table, key);
        TreeMap<Long, byte[]> rows = writes.computeIfAbsent(table, t -> new TreeMap<>());
        boolean had = rows.containsKey(key);
        byte[] before = rows.put(key, value);
        if (undo != null) {
            undo.push(had ? () -> rows.put(key, before) : () -> rows.remove(key));
        }
    }

    void delete(int table, long key) {
        put(table, key, null);
    }

    /** 一句 SQL 开始。 */
    void startStatement() {
        undo = new ArrayDeque<>();
    }

    /** 这一句失败了，它改的都不算。前面几句还在，事务可以继续。 */
    void undoStatement() {
        undo.forEach(Runnable::run);
        undo.clear();
    }

    private void lockForWrite(int table, long key) {
        lock(Target.table(table), Mode.IX);
        lock(Target.row(table, key), Mode.X);
        if (isolation == Isolation.REPEATABLE_READ && db.changedSince(table, key, snapshot)) {
            rollback();
            throw new DbException.Retry("写冲突：这一行在事务开始以后被别人改过，请重新执行");
        }
    }

    private void lock(Target target, Mode mode) {
        try {
            db.locks.lock(id, target, mode);
        } catch (DbException e) {
            rollback();                                         // 失败的事务要马上放掉锁，不然别人还在等我
            throw e;
        }
    }

    // ------------------------------------------------------------ 结束

    /** 提交。方法正常返回，就保证停电也不会丢。 */
    public void commit() {
        requireOpen();
        open = false;
        try {
            db.commit(this);
        } finally {
            db.finish(this);
        }
    }

    public void rollback() {
        if (open) {
            open = false;
            db.finish(this);
        }
    }

    /** 没有提交就关闭，等于回滚。 */
    @Override
    public void close() {
        rollback();
    }

    private void requireOpen() {
        if (!open) {
            throw new DbException("事务已经结束了");
        }
    }
}
