package minidb;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.TreeMap;

/**
 * 旧版本。MVCC（多版本并发控制）的核心：改一行的时候，如果还有人在读旧的数据，就把旧的值留下来。
 * 这样读的人不用等写的人，写的人也不用等读的人。
 *
 * <p>B+ 树里永远是最新的值。旧的值记在这里，写着“在第几号提交之前有效”。
 * 快照是 5 的事务，要看“在 5 之后才失效的旧值”里最早失效的那个；没有的话，树里的值就是对的。
 *
 * <p>例子：某一行在 3 号提交写成 A，8 号改成 B，12 号改成 C。
 * <pre>
 *   树里：C    旧版本：A（8 号之前有效）、B（12 号之前有效）
 *   快照 5 → A    快照 9 → B    快照 12 → C
 * </pre>
 */
final class VersionStore {

    /** value 是 null 表示：那时候还没有这一行。 */
    private record Old(byte[] value, long until) {}

    private record Garbage(int table, long key, long until) {}

    /** 一次读取的结果。found 是 false 表示旧版本里没有，要去看树。 */
    record Seen(boolean found, byte[] value) {}

    private static final Seen NOT_HERE = new Seen(false, null);

    private final Map<Integer, TreeMap<Long, List<Old>>> tables = new HashMap<>();
    private final ArrayDeque<Garbage> order = new ArrayDeque<>();       // 按失效的先后排队，方便清理

    /** 第 commit 号提交，把 key 从 old 改成了别的值。 */
    void keep(int table, long key, byte[] old, long commit) {
        tables.computeIfAbsent(table, t -> new TreeMap<>()).computeIfAbsent(key, k -> new ArrayList<>(2)).add(new Old(old, commit));
        order.add(new Garbage(table, key, commit));
    }

    /** 快照能看到的旧值。 */
    Seen read(int table, long key, long snapshot) {
        TreeMap<Long, List<Old>> rows = tables.get(table);
        List<Old> versions = rows == null ? null : rows.get(key);
        return versions == null ? NOT_HERE : pick(versions, snapshot);
    }

    private static Seen pick(List<Old> versions, long snapshot) {
        for (Old old : versions) {                              // 是按提交顺序加进来的，第一个就是最早失效的
            if (old.until > snapshot) {
                return new Seen(true, old.value);
            }
        }
        return NOT_HERE;
    }

    /** 范围里有旧版本的行。值是 null 的表示：对这个快照来说，这一行不存在。 */
    NavigableMap<Long, byte[]> range(int table, long from, long to, long snapshot) {
        TreeMap<Long, byte[]> out = new TreeMap<>();
        TreeMap<Long, List<Old>> rows = tables.get(table);
        if (rows != null && from <= to) {
            rows.subMap(from, true, to, true).forEach((key, versions) -> {
                Seen seen = pick(versions, snapshot);
                if (seen.found) {
                    out.put(key, seen.value);
                }
            });
        }
        return out;
    }

    /** 清理：比所有快照都旧的版本，不会再有人看了。 */
    void clean(long oldestSnapshot) {
        while (!order.isEmpty() && order.peek().until <= oldestSnapshot) {
            Garbage g = order.poll();
            TreeMap<Long, List<Old>> rows = tables.get(g.table);
            List<Old> versions = rows.get(g.key);
            versions.remove(0);
            if (versions.isEmpty()) {
                rows.remove(g.key);
            }
        }
    }

    int size() {
        return order.size();
    }
}
