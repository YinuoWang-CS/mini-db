package minidb;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 锁管理。两层：表锁和行锁。
 *
 * <pre>
 * S  共享锁：我在读，别人可以读，不能改
 * X  排他锁：我在改，别人不能读也不能改
 * IS 意向共享、IX 意向排他：只用在表上，意思是“我锁了这张表里的某几行”。
 *    有了它，想锁整张表的人不用一行一行检查
 * </pre>
 *
 * <p>死锁：甲等乙，乙等甲，谁也走不动。每次要等之前，先看“谁在等谁”有没有绕成一个圈。
 * 有的话，让圈里最年轻的事务失败（它做的事最少，重来的代价最小）。
 */
final class LockManager {

    enum Mode { IS, IX, S, X }

    /** 能不能同时存在。行是已经有的锁，列是想要的锁，顺序都是 IS、IX、S、X。 */
    private static final boolean[][] COMPATIBLE = {
        {true, true, true, false},
        {true, true, false, false},
        {true, false, true, false},
        {false, false, false, false},
    };

    /** 被锁的东西：一张表，或者一张表里的一个键。锁的是键，所以还不存在的行也能锁住。 */
    record Target(int table, Long key) {
        static Target table(int table) {
            return new Target(table, null);
        }

        static Target row(int table, long key) {
            return new Target(table, key);
        }
    }

    private static final class Request {
        final long tx;
        final Mode mode;
        final Target target;
        final boolean upgrade;

        Request(long tx, Mode mode, Target target, boolean upgrade) {
            this.tx = tx;
            this.mode = mode;
            this.target = target;
            this.upgrade = upgrade;
        }
    }

    private static final class Entry {
        final Map<Long, Mode> holders = new LinkedHashMap<>();
        final Deque<Request> queue = new ArrayDeque<>();        // 先来先得，不然一直有人读，写的人永远等不到
    }

    private final ReentrantLock latch = new ReentrantLock();
    private final Condition changed = latch.newCondition();
    private final Map<Target, Entry> table = new HashMap<>();
    private final Map<Long, Set<Target>> held = new HashMap<>();
    private final Map<Long, Request> waiting = new HashMap<>();
    private final Set<Long> victims = new HashSet<>();
    private final long timeoutMillis;
    private long deadlocks;

    LockManager(long timeoutMillis) {
        this.timeoutMillis = timeoutMillis;
    }

    void lock(long tx, Target target, Mode mode) {
        latch.lock();
        try {
            Entry entry = table.computeIfAbsent(target, t -> new Entry());
            Mode have = entry.holders.get(tx);
            Mode want = combine(have, mode);
            if (want == have) {
                return;                                         // 已经有足够强的锁了
            }
            Request request = new Request(tx, want, target, have != null);
            if (request.upgrade) {
                entry.queue.addFirst(request);                  // 升级排在最前面，不然会和后面的人互相等
            } else {
                entry.queue.addLast(request);
            }
            waiting.put(tx, request);
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
            try {
                while (!canGrant(entry, request)) {
                    breakDeadlock(tx);
                    if (victims.remove(tx)) {
                        deadlocks++;
                        throw new DbException.Retry("死锁：这个事务被选中失败，请重新执行");
                    }
                    long left = deadline - System.nanoTime();
                    if (left <= 0) {
                        throw new DbException.Retry("等锁超过 " + timeoutMillis + " 毫秒，请重新执行");
                    }
                    changed.await(left, TimeUnit.NANOSECONDS);
                }
                victims.remove(tx);                             // 被选中以后，圈可能已经因为别的原因解开了
                entry.holders.put(tx, want);
                held.computeIfAbsent(tx, t -> new HashSet<>()).add(target);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new DbException.Retry("等锁时被打断");
            } finally {
                entry.queue.remove(request);
                waiting.remove(tx);
                removeIfEmpty(target, entry);
                changed.signalAll();                            // 我离开了队伍，后面的人可能可以往前走
            }
        } finally {
            latch.unlock();
        }
    }

    /** 事务结束时，一次放掉所有的锁（严格两阶段锁：中间只加不放）。 */
    void releaseAll(long tx) {
        latch.lock();
        try {
            Set<Target> targets = held.remove(tx);
            if (targets != null) {
                for (Target target : targets) {
                    Entry entry = table.get(target);
                    entry.holders.remove(tx);
                    removeIfEmpty(target, entry);
                }
                changed.signalAll();
            }
            victims.remove(tx);
        } finally {
            latch.unlock();
        }
    }

    private void removeIfEmpty(Target target, Entry entry) {
        if (entry.holders.isEmpty() && entry.queue.isEmpty()) {
            table.remove(target);
        }
    }

    /** 已经有 a，又想要 b，合起来需要多强的锁。S 加 IX 直接当成 X，少一种锁，简单一些。 */
    private static Mode combine(Mode a, Mode b) {
        if (a == null || a == b) {
            return b;
        }
        if (a == Mode.X || b == Mode.X) {
            return Mode.X;
        }
        if (a == Mode.IS) {
            return b;
        }
        if (b == Mode.IS) {
            return a;
        }
        return Mode.X;
    }

    private static boolean compatible(Mode have, Mode want) {
        return COMPATIBLE[have.ordinal()][want.ordinal()];
    }

    private boolean canGrant(Entry entry, Request request) {
        return blockers(entry, request).isEmpty();
    }

    /** 这个请求在等谁：拿着冲突的锁的人，和排在前面、而且冲突的人。 */
    private static List<Long> blockers(Entry entry, Request request) {
        List<Long> out = new ArrayList<>();
        entry.holders.forEach((tx, mode) -> {
            if (tx != request.tx && !compatible(mode, request.mode)) {
                out.add(tx);
            }
        });
        for (Request earlier : entry.queue) {
            if (earlier == request) {
                break;
            }
            if (earlier.tx != request.tx && !compatible(earlier.mode, request.mode)) {
                out.add(earlier.tx);
            }
        }
        return out;
    }

    /** 从 start 出发，沿着“谁在等谁”往下走。走回 start，就是死锁。 */
    private void breakDeadlock(long start) {
        List<Long> path = new ArrayList<>();
        if (findCycle(start, start, path, new HashSet<>())) {
            long youngest = path.stream().mapToLong(Long::longValue).max().orElse(start);
            victims.add(youngest);
            changed.signalAll();
        }
    }

    private boolean findCycle(long current, long start, List<Long> path, Set<Long> seen) {
        if (!seen.add(current) || victims.contains(current)) {
            return false;
        }
        Request request = waiting.get(current);
        if (request == null) {
            return false;                                       // 他没有在等别人，路到头了
        }
        path.add(current);
        for (long next : blockers(table.get(request.target), request)) {
            if (next == start || findCycle(next, start, path, seen)) {
                return true;
            }
        }
        path.remove(path.size() - 1);
        return false;
    }

    long deadlocks() {
        latch.lock();
        try {
            return deadlocks;
        } finally {
            latch.unlock();
        }
    }

    /** 现在一共有几把锁。事务都结束以后应该是 0。 */
    int size() {
        latch.lock();
        try {
            return table.size();
        } finally {
            latch.unlock();
        }
    }
}
