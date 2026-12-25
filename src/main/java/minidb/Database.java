package minidb;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NavigableMap;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.BooleanSupplier;
import java.util.function.Function;

/**
 * 数据库。把页、B+ 树、日志、锁、多版本放在一起。
 *
 * <pre>
 * 提交一个事务的顺序：
 *   1 拿一个号（lsn），把修改写进日志，排队
 *   2 队伍里选一个组长，替大家 sync 一次日志     ← 过了这一步，停电也不会丢
 *   3 组长按号码顺序，把整组的修改放进 B+ 树，旧的值留给还在读的人
 *   4 每个人放掉自己的锁，告诉用户成功
 * 打开数据库时：
 *   1 数据文件是上一次检查点的样子
 *   2 把检查点以后的日志重放一遍
 * </pre>
 */
public final class Database implements AutoCloseable {
    static final long LATEST = Long.MAX_VALUE;
    private static final int CATALOG_ROOT = 1;                  // 第 1 页：记着有哪些表的那棵树

    /** 可以调的设置。 */
    record Options(int cachePages, int checkpointPages, long checkpointBytes, long lockTimeoutMillis) {
        static final Options DEFAULT = new Options(4096, 4096, 64L << 20, 10_000);
    }

    private final Disk data;
    private final Disk journal;
    private final Disk log;
    private final Options options;
    private final Pager pager;
    private final Wal wal;
    final LockManager locks;
    private final VersionStore versions = new VersionStore();

    /** 保护 B+ 树和旧版本：可以很多人同时读，只能一个人改。 */
    private final ReentrantReadWriteLock store = new ReentrantReadWriteLock(true);

    /** 保护下面几个变量。拿号和写日志要一起做，号码才和日志的顺序一样。 */
    private final Object turn = new Object();
    private final List<Commit> queue = new ArrayList<>();       // 日志写好了，等组长 sync 的事务
    private boolean busy;                                       // 有组长正在干活
    private long lastLogged;
    private volatile RuntimeException failure;                  // 硬盘出过错，就不能再写了
    private volatile long lastApplied;                          // 拿着 store 的写锁才能改
    private boolean closed;

    private final TreeMap<Long, Integer> snapshots = new TreeMap<>();       // 正在用的快照 → 几个人在用
    private final AtomicLong nextTransaction = new AtomicLong(1);
    private final Map<String, Table> tablesByName = new ConcurrentHashMap<>();
    private final Map<Integer, BTree> trees = new ConcurrentHashMap<>();
    long replayed;                                              // 打开时重放了几个事务

    public static Database open(Path folder) {
        return open(folder, Options.DEFAULT);
    }

    static Database open(Path folder, Options options) {
        List<Disk> files = new ArrayList<>();
        try {
            Files.createDirectories(folder);
            for (String name : List.of("data.db", "journal.db", "wal.log")) {
                files.add(Disk.open(folder.resolve(name)));
            }
            syncFolder(folder);
            return new Database(files.get(0), files.get(1), files.get(2), options);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (RuntimeException e) {
            files.forEach(Disk::close);                         // 打开失败，要放掉文件，不然下次说“正在使用”
            throw e;
        }
    }

    /** 新建的文件，名字是写在文件夹里的。文件夹也要 sync，不然停电以后可能连文件都找不到。 */
    private static void syncFolder(Path folder) {
        try (FileChannel channel = FileChannel.open(folder, StandardOpenOption.READ)) {
            channel.force(true);
        } catch (IOException e) {
            // Windows 不允许这样打开文件夹，只能跳过
        }
    }

    Database(Disk data, Disk journal, Disk log, Options options) {
        this.data = data;
        this.journal = journal;
        this.log = log;
        this.options = options;
        this.locks = new LockManager(options.lockTimeoutMillis);
        this.pager = new Pager(data, journal, options.cachePages);
        this.wal = new Wal(log);
        if (pager.isNew()) {
            BTree.create(pager);                                // 一定是第 1 页
        }
        BTree catalog = new BTree(pager, CATALOG_ROOT);
        trees.put(0, catalog);
        for (BTree.Entry e : catalog.scan(Long.MIN_VALUE, Long.MAX_VALUE, Integer.MAX_VALUE)) {
            remember(Table.decode((int) e.key(), e.value()));
        }
        lastApplied = pager.checkpointLsn();
        wal.replay(this::redo);
        lastLogged = lastApplied;
    }

    // ------------------------------------------------------------ 表

    public List<String> tables() {
        return tablesByName.values().stream().map(Table::name).sorted().toList();
    }

    Table table(String name) {
        Table table = tablesByName.get(name.toLowerCase(Locale.ROOT));
        if (table == null) {
            throw new DbException("没有这张表：" + name);
        }
        return table;
    }

    int height(int table) {
        store.readLock().lock();
        try {
            return trees.get(table).height();
        } finally {
            store.readLock().unlock();
        }
    }

    String draw(int table) {
        store.readLock().lock();
        try {
            return trees.get(table).draw();
        } finally {
            store.readLock().unlock();
        }
    }

    Table createTable(String name, List<Table.Column> columns) {
        Transaction tx = begin(Isolation.READ_COMMITTED);
        try (tx) {
            locks.lock(tx.id, LockManager.Target.table(0), LockManager.Mode.X);     // 同时只能有一个人建表
            if (tablesByName.containsKey(name.toLowerCase(Locale.ROOT))) {
                throw new DbException("已经有这张表了：" + name);
            }
            int id = trees.size();
            byte[] definition = new Table(id, name, columns, 0).encode();
            tx.writes.put(0, new TreeMap<>(Map.of((long) id, definition)));
            tx.commit();
            return table(name);
        }
    }

    private void remember(Table table) {
        tablesByName.put(table.name().toLowerCase(Locale.ROOT), table);
        trees.put(table.id(), new BTree(pager, table.root()));
    }

    // ------------------------------------------------------------ 事务

    public Transaction begin(Isolation isolation) {
        requireHealthy();
        long id = nextTransaction.getAndIncrement();
        return new Transaction(this, id, isolation, isolation == Isolation.REPEATABLE_READ ? openSnapshot() : LATEST);
    }

    /** 执行一个事务，成功就提交。遇到死锁或写冲突，等一小会儿自动重试。 */
    public <T> T run(Isolation isolation, Function<Transaction, T> work) {
        for (int attempt = 1; ; attempt++) {
            try (Transaction tx = begin(isolation)) {
                T result = work.apply(tx);
                tx.commit();
                return result;
            } catch (DbException.Retry e) {
                if (attempt >= 100) {
                    throw e;
                }
                try {                                           // 随机等一会儿，不然两个事务会一直撞在一起
                    Thread.sleep(ThreadLocalRandom.current().nextInt(1, Math.min(50, 2 + attempt * 2)));
                } catch (InterruptedException stop) {
                    Thread.currentThread().interrupt();
                    throw e;
                }
            }
        }
    }

    /** 拍一张“照片”：之后只看现在已经提交的内容。用完要关掉，旧版本才能清理。 */
    long openSnapshot() {
        store.readLock().lock();                                // 和“应用修改”不能同时进行，不然会漏掉旧版本
        try {
            synchronized (snapshots) {
                snapshots.merge(lastApplied, 1, Integer::sum);
                return lastApplied;
            }
        } finally {
            store.readLock().unlock();
        }
    }

    void closeSnapshot(long snapshot) {
        boolean oldest;
        synchronized (snapshots) {
            oldest = snapshots.firstKey() == snapshot;
            snapshots.computeIfPresent(snapshot, (k, n) -> n == 1 ? null : n - 1);
            oldest &= !snapshots.containsKey(snapshot);
        }
        if (oldest) {
            store.writeLock().lock();
            try {
                versions.clean(oldestSnapshot());
            } finally {
                store.writeLock().unlock();
            }
        }
    }

    private long oldestSnapshot() {
        synchronized (snapshots) {
            return snapshots.isEmpty() ? LATEST : snapshots.firstKey();
        }
    }

    /** 一个正在提交的事务。 */
    private static final class Commit {
        final long lsn;
        final Map<Integer, TreeMap<Long, byte[]>> writes;
        boolean done;

        Commit(long lsn, Map<Integer, TreeMap<Long, byte[]>> writes) {
            this.lsn = lsn;
            this.writes = writes;
        }
    }

    /**
     * 组提交。sync 很慢（真实的硬盘要几毫秒），所以很多人同时提交时，只让一个人（组长）去 sync。
     * 组长 sync 的时候，后面来的人继续写日志、排队，下一个组长再把他们一起做完。
     */
    void commit(Transaction tx) {
        if (tx.writes.isEmpty()) {
            return;                                             // 只读的事务，不用写日志
        }
        synchronized (turn) {
            requireHealthy();
            Commit mine = new Commit(lastLogged + 1, tx.writes);
            try {
                wal.append(encode(mine.lsn, mine.writes));
            } catch (RuntimeException e) {
                stop(e);
                throw e;
            }
            lastLogged = mine.lsn;
            queue.add(mine);
            waitWhile(() -> busy && !mine.done);
            if (mine.done) {
                return;                                         // 别的组长已经替我做完了
            }
            requireHealthy();
            busy = true;                                        // 没有组长，我来当
        }
        try {
            flush();
        } finally {
            endTurn();
        }
    }

    /** 组长做的事：一次 sync，然后按顺序把整组的修改放进 B+ 树。 */
    private void flush() {
        List<Commit> group;
        synchronized (turn) {
            group = new ArrayList<>(queue);
            queue.clear();
        }
        if (group.isEmpty()) {
            return;
        }
        try {
            wal.sync();
            store.writeLock().lock();
            try {
                boolean someoneReading = oldestSnapshot() != LATEST;
                for (Commit c : group) {
                    c.writes.forEach((table, rows) -> rows.forEach((key, value) -> {
                        byte[] old = apply(table, key, value);
                        if (someoneReading && table != 0) {
                            versions.keep(table, key, old, c.lsn);
                        }
                    }));
                    lastApplied = c.lsn;
                }
            } finally {
                store.writeLock().unlock();
            }
        } catch (RuntimeException e) {
            stop(e);                                            // sync 失败，或者读到一个坏了的页，树只改了一半
            throw e;
        }
        synchronized (turn) {
            group.forEach(c -> c.done = true);
        }
    }

    private void endTurn() {
        synchronized (turn) {
            busy = false;
            turn.notifyAll();                                   // 一组只叫醒一次，不是每个事务都叫醒所有人
        }
    }

    /** 调用的人要拿着 turn。出了严重的错误也会醒过来，所以醒来以后要检查 failure。 */
    private void waitWhile(BooleanSupplier condition) {
        boolean interrupted = false;
        while (condition.getAsBoolean() && failure == null) {
            try {
                turn.wait();
            } catch (InterruptedException e) {
                interrupted = true;                             // 日志已经写了，不能半路离开。先记下来，做完再说
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    /** 出了严重的错误：不再接受新的事务，并且叫醒正在等的人。重新打开时会从日志恢复。 */
    private void stop(RuntimeException e) {
        synchronized (turn) {
            if (failure == null) {
                failure = e;
            }
            turn.notifyAll();
        }
    }

    private void requireHealthy() {
        if (failure != null) {
            throw new DbException("数据库出过错，已经停止。请重新打开，会自动恢复。原因：" + failure);
        }
    }

    /** 事务结束：放掉锁和快照。改得太多时，顺便做检查点。 */
    void finish(Transaction tx) {
        locks.releaseAll(tx.id);
        if (tx.isolation() == Isolation.REPEATABLE_READ) {
            closeSnapshot(tx.snapshot);
        }
        if (failure == null && tooMuchToRedo()) {
            try {
                checkpoint(true);
            } catch (RuntimeException e) {
                // 这个事务已经提交成功了，不能因为检查点失败，就让用户以为提交失败。
                // checkpoint 已经让数据库停下来，下一个事务会收到错误
            }
        }
    }

    private boolean tooMuchToRedo() {
        return pager.dirtyPages() > options.checkpointPages || wal.size() > options.checkpointBytes;
    }

    /** 把内存里的修改全部写进数据文件，然后清空日志。 */
    public void checkpoint() {
        checkpoint(false);
    }

    private void checkpoint(boolean onlyIfNeeded) {
        synchronized (turn) {                                   // 一直拿着 turn，新的日志写不进来
            waitWhile(() -> busy);
            requireHealthy();
            if (onlyIfNeeded && !tooMuchToRedo()) {
                return;                                         // 等的时候，别人已经做过了
            }
            flush();                                            // 已经写进日志的，先全部做完
            store.writeLock().lock();
            try {
                pager.checkpoint(lastApplied);
                wal.clear();
            } catch (RuntimeException e) {
                // 不能再试一次：数据文件可能只写了一半，这时 journal 是唯一完整的一份，不能覆盖它
                stop(e);
                throw e;
            } finally {
                store.writeLock().unlock();
                turn.notifyAll();                               // flush 可能替别人做完了
            }
        }
    }

    // ------------------------------------------------------------ 读（给 Transaction 用）

    byte[] read(int table, long key, long snapshot) {
        store.readLock().lock();
        try {
            if (snapshot != LATEST) {
                VersionStore.Seen old = versions.read(table, key, snapshot);
                if (old.found()) {
                    return old.value();
                }
            }
            return trees.get(table).get(key);
        } finally {
            store.readLock().unlock();
        }
    }

    boolean changedSince(int table, long key, long snapshot) {
        store.readLock().lock();
        try {
            return versions.read(table, key, snapshot).found();
        } finally {
            store.readLock().unlock();
        }
    }

    /** 一批数据：rows 里是 from 到 upTo 之间的行。值是 null 表示这一行对快照来说不存在。 */
    record Batch(NavigableMap<Long, byte[]> rows, long upTo) {}

    Batch scan(int table, long from, long to, long snapshot, int limit) {
        store.readLock().lock();
        try {
            List<BTree.Entry> found = trees.get(table).scan(from, to, limit);
            long upTo = found.size() < limit ? to : found.get(found.size() - 1).key();
            TreeMap<Long, byte[]> rows = new TreeMap<>();
            for (BTree.Entry e : found) {
                rows.put(e.key(), e.value());
            }
            if (snapshot != LATEST) {
                rows.putAll(versions.range(table, from, upTo, snapshot));       // 用旧的值盖住新的值
            }
            return new Batch(rows, upTo);
        } finally {
            store.readLock().unlock();
        }
    }

    // ------------------------------------------------------------ 应用修改

    /** 改 B+ 树，返回旧的值。 */
    private byte[] apply(int table, long key, byte[] value) {
        if (table == 0) {                                       // 新建一张表：先分配一棵空树，再登记
            Table t = Table.decode((int) key, value);
            Table ready = new Table(t.id(), t.name(), t.columns(), BTree.create(pager).root);
            trees.get(0).put(key, ready.encode());
            remember(ready);
            return null;
        }
        return value == null ? trees.get(table).delete(key) : trees.get(table).put(key, value);
    }

    // ------------------------------------------------------------ 日志的格式

    private static byte[] encode(long lsn, Map<Integer, TreeMap<Long, byte[]>> writes) {
        int size = 8;
        for (TreeMap<Long, byte[]> rows : writes.values()) {
            for (byte[] value : rows.values()) {
                size += 4 + 8 + 4 + (value == null ? 0 : value.length);
            }
        }
        ByteBuffer out = ByteBuffer.allocate(size).putLong(lsn);
        writes.forEach((table, rows) -> rows.forEach((key, value) -> {
            out.putInt(table).putLong(key).putInt(value == null ? -1 : value.length);
            if (value != null) {
                out.put(value);
            }
        }));
        return out.array();
    }

    private void redo(byte[] record) {
        ByteBuffer in = ByteBuffer.wrap(record);
        long lsn = in.getLong();
        if (lsn <= lastApplied) {
            return;                                             // 检查点做完了、日志还没来得及清空就停电：数据文件里已经有了
        }
        if (lsn != lastApplied + 1) {
            throw new DbException("日志不连续：缺少第 " + (lastApplied + 1) + " 条");
        }
        while (in.hasRemaining()) {
            int table = in.getInt();
            long key = in.getLong();
            int length = in.getInt();
            byte[] value = length < 0 ? null : new byte[length];
            if (value != null) {
                in.get(value);
            }
            apply(table, key, value);
        }
        lastApplied = lsn;
        replayed++;
    }

    // ------------------------------------------------------------ 其他

    /** 给命令行看的数字。 */
    public Map<String, Object> stats() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("数据页", pager.pageCount());
        out.put("还没写回硬盘的页", pager.dirtyPages());
        out.put("缓存命中率", String.format("%.1f%%", 100.0 * pager.hits / Math.max(1, pager.hits + pager.misses)));
        out.put("日志大小（字节）", wal.size());
        out.put("日志 sync 次数", wal.syncs());
        out.put("提交到第几号", lastApplied);
        out.put("还留着的旧版本", oldVersions());
        out.put("现在的锁", locks.size());
        out.put("发生过的死锁", locks.deadlocks());
        out.put("打开时重放的事务", replayed);
        return out;
    }

    /** 检查每一棵树有没有坏。返回每张表几行。 */
    Map<String, Long> check() {
        Map<String, Long> out = new TreeMap<>();
        store.readLock().lock();
        try {
            trees.get(0).check();
            for (Table t : new ArrayList<>(tablesByName.values())) {
                out.put(t.name(), trees.get(t.id()).check());
            }
        } finally {
            store.readLock().unlock();
        }
        return out;
    }

    long syncs() {
        return wal.syncs();
    }

    int oldVersions() {
        store.readLock().lock();
        try {
            return versions.size();
        } finally {
            store.readLock().unlock();
        }
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        try {
            if (failure == null) {
                checkpoint();
            }
        } finally {
            data.close();
            journal.close();
            log.close();
        }
    }
}
