package minidb;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Collectors;

/**
 * 一个连接。执行 SQL，返回结果。
 *
 * <p>没有写 BEGIN 时，每一句自己就是一个事务，自动提交，遇到死锁或写冲突会自动重试。
 * 写了 BEGIN 以后，失败了不会自动重试：前面几句是用户自己决定的，要由用户从头再来。
 */
public final class Session implements AutoCloseable {

    /** 结果。columns 是空的，说明这一句不返回表格，只有 message。 */
    public record Result(List<String> columns, List<Object[]> rows, String message) {
        static Result message(String text) {
            return new Result(List.of(), List.of(), text);
        }
    }

    private final Database db;
    private Transaction current;

    public Session(Database db) {
        this.db = db;
    }

    public boolean inTransaction() {
        return current != null;
    }

    public Result execute(String text) {
        Sql.Statement statement = Sql.parse(text);
        return switch (statement) {
            case Sql.Begin b -> begin(b);
            case Sql.Commit c -> end(true);
            case Sql.Rollback r -> end(false);
            case Sql.CreateTable c -> {
                if (current != null) {
                    throw new DbException("建表不能放在事务里，请先 COMMIT 或 ROLLBACK");
                }
                db.createTable(c.table(), c.columns());
                yield Result.message("建好了表 " + c.table());
            }
            case Sql.Explain e -> explain(e.select());
            case Sql.Insert i -> inTransaction(tx -> insert(tx, i));
            case Sql.Select s -> inTransaction(tx -> select(tx, s));
            case Sql.Update u -> inTransaction(tx -> update(tx, u));
            case Sql.Delete d -> inTransaction(tx -> delete(tx, d));
        };
    }

    @Override
    public void close() {
        if (current != null) {
            current.rollback();
            current = null;
        }
    }

    private Result inTransaction(java.util.function.Function<Transaction, Result> work) {
        if (current == null) {
            return db.run(Isolation.READ_COMMITTED, work);
        }
        try {
            current.startStatement();
            return work.apply(current);
        } catch (DbException.Retry e) {
            current = null;                                     // 事务已经回滚了
            throw new DbException.Retry(e.getMessage() + "（整个事务已经回滚，请从 BEGIN 重新开始）");
        } catch (DbException e) {
            current.undoStatement();                            // 比如一次插入 3 行，第 3 行主键重复：前 2 行也不能留下
            throw e;
        }
    }

    private Result begin(Sql.Begin b) {
        if (current != null) {
            throw new DbException("已经在一个事务里了，先 COMMIT 或 ROLLBACK");
        }
        current = db.begin(b.isolation());
        return Result.message("事务开始，隔离级别 " + b.isolation());
    }

    private Result end(boolean commit) {
        if (current == null) {
            throw new DbException("现在没有事务");
        }
        Transaction tx = current;
        current = null;
        if (commit) {
            tx.commit();
        } else {
            tx.rollback();
        }
        return Result.message(commit ? "已提交" : "已回滚");
    }

    // ------------------------------------------------------------ 要看哪些行

    /** 主键的范围。条件里写了主键，就不用看整张表。 */
    private record Range(long from, long to) {
        boolean onePoint() {
            return from == to;
        }

        boolean everything() {
            return from == Long.MIN_VALUE && to == Long.MAX_VALUE;
        }
    }

    private static Range range(Table table, List<Sql.Condition> where) {
        long from = Long.MIN_VALUE;
        long to = Long.MAX_VALUE;
        for (Sql.Condition c : where) {
            if (table.column(c.column()) != Table.PRIMARY_KEY || !(c.value() instanceof Long v)) {
                continue;
            }
            switch (c.operator()) {
                case "=" -> {
                    from = Math.max(from, v);
                    to = Math.min(to, v);
                }
                case ">=" -> from = Math.max(from, v);
                case "<=" -> to = Math.min(to, v);
                case ">" -> {
                    if (v == Long.MAX_VALUE) {
                        return new Range(1, 0);                 // 比最大的还大：没有这样的行
                    }
                    from = Math.max(from, v + 1);
                }
                case "<" -> {
                    if (v == Long.MIN_VALUE) {
                        return new Range(1, 0);
                    }
                    to = Math.min(to, v - 1);
                }
                default -> {
                    // <> 不能缩小范围
                }
            }
        }
        return new Range(from, to);
    }

    private static boolean matches(Table table, Object[] row, List<Sql.Condition> where) {
        for (Sql.Condition c : where) {
            Object have = row[table.column(c.column())];
            if (have == null || c.value() == null) {
                return false;                                   // 和空值比较，结果都是“不知道”，按 SQL 的规则算不符合
            }
            int order = compare(have, c.value(), c.column());
            boolean ok = switch (c.operator()) {
                case "=" -> order == 0;
                case "<>" -> order != 0;
                case "<" -> order < 0;
                case "<=" -> order <= 0;
                case ">" -> order > 0;
                default -> order >= 0;
            };
            if (!ok) {
                return false;
            }
        }
        return true;
    }

    private static int compare(Object a, Object b, String column) {
        if (a instanceof Long x && b instanceof Long y) {
            return Long.compare(x, y);
        }
        if (a instanceof String x && b instanceof String y) {
            return x.compareTo(y);
        }
        throw new DbException("类型不一样，不能比较：" + column);
    }

    /** 找到符合条件的行，每一行交给 visitor。只有一个主键时直接查，不扫描。 */
    private void find(Transaction tx, Table table, List<Sql.Condition> where, java.util.function.Predicate<Object[]> visitor) {
        where.forEach(c -> table.column(c.column()));           // 列名写错了，就算表是空的也要报错
        Range r = range(table, where);
        if (r.onePoint()) {
            byte[] value = tx.get(table.id(), r.from);
            if (value != null) {
                Object[] row = table.decodeRow(r.from, value);
                if (matches(table, row, where)) {
                    visitor.test(row);
                }
            }
            return;
        }
        tx.scan(table.id(), r.from, r.to, (key, value) -> {
            Object[] row = table.decodeRow(key, value);
            return !matches(table, row, where) || visitor.test(row);
        });
    }

    /**
     * 要修改的行：先找出来，再一行一行锁住，锁住以后重新读一遍、重新检查条件。
     * 因为从“找到”到“锁住”之间，别人可能已经改过它。
     */
    private List<Object[]> findAndLock(Transaction tx, Table table, List<Sql.Condition> where) {
        List<Long> keys = new ArrayList<>();
        find(tx, table, where, row -> keys.add((Long) row[Table.PRIMARY_KEY]));
        List<Object[]> out = new ArrayList<>();
        for (long key : keys) {
            byte[] value = tx.getForUpdate(table.id(), key);
            if (value != null) {
                Object[] row = table.decodeRow(key, value);
                if (matches(table, row, where)) {
                    out.add(row);
                }
            }
        }
        return out;
    }

    // ------------------------------------------------------------ 四种语句

    private Result insert(Transaction tx, Sql.Insert s) {
        Table table = db.table(s.table());
        int[] target = new int[s.columns().isEmpty() ? table.columns().size() : s.columns().size()];
        for (int i = 0; i < target.length; i++) {
            target[i] = s.columns().isEmpty() ? i : table.column(s.columns().get(i));
        }
        for (List<Object> values : s.rows()) {
            if (values.size() != target.length) {
                throw new DbException("要 " + target.length + " 个值，给了 " + values.size() + " 个");
            }
            Object[] row = new Object[table.columns().size()];
            for (int i = 0; i < target.length; i++) {
                row[target[i]] = check(table, target[i], values.get(i));
            }
            if (row[Table.PRIMARY_KEY] == null) {
                throw new DbException("主键不能是空的");
            }
            long key = (Long) row[Table.PRIMARY_KEY];
            if (tx.getForUpdate(table.id(), key) != null) {
                throw new DbException("主键 " + key + " 已经有了");
            }
            tx.put(table.id(), key, table.encodeRow(row));
        }
        return Result.message("插入了 " + s.rows().size() + " 行");
    }

    private static Object check(Table table, int column, Object value) {
        Table.Column c = table.columns().get(column);
        boolean ok = value == null || (c.type() == Table.Type.INT ? value instanceof Long : value instanceof String);
        if (!ok) {
            throw new DbException("列 " + c.name() + " 的类型是 " + c.type() + "，不能放 " + value);
        }
        return value;
    }

    private Result select(Transaction tx, Sql.Select s) {
        Table table = db.table(s.table());
        List<Object[]> rows = new ArrayList<>();
        // 不用排序时，够了 LIMIT 就停，不用看完
        boolean stopEarly = s.orderBy() == null && s.aggregate() == null;
        if (s.forUpdate()) {
            rows.addAll(findAndLock(tx, table, s.where()));
        } else if (s.limit() > 0 || s.aggregate() != null) {
            find(tx, table, s.where(), row -> {
                rows.add(row);
                return !stopEarly || rows.size() < s.limit();
            });
        }
        if ("COUNT".equals(s.aggregate())) {
            return new Result(List.of("COUNT(*)"), List.<Object[]>of(new Object[] {(long) rows.size()}), "");
        }
        if ("SUM".equals(s.aggregate())) {
            int c = table.column(s.columns().get(0));
            if (table.columns().get(c).type() != Table.Type.INT) {
                throw new DbException("只有 INT 能求和：" + s.columns().get(0));
            }
            Long sum = null;                                    // 一行都没有时，SQL 规定结果是空值，不是 0
            for (Object[] row : rows) {
                if (row[c] != null) {
                    sum = add(sum == null ? 0 : sum, (Long) row[c]);
                }
            }
            return new Result(List.of("SUM(" + s.columns().get(0) + ")"), List.<Object[]>of(new Object[] {sum}), "");
        }
        if (s.orderBy() != null) {
            int c = table.column(s.orderBy());
            Comparator<Object[]> order = (a, b) -> a[c] == null ? (b[c] == null ? 0 : -1) : b[c] == null ? 1 : compare(a[c], b[c], s.orderBy());
            rows.sort(s.descending() ? order.reversed() : order);
        }
        List<String> names = s.columns().isEmpty() ? table.columns().stream().map(Table.Column::name).toList() : s.columns();
        int[] pick = names.stream().mapToInt(table::column).toArray();
        List<Object[]> out = rows.stream().limit(s.limit()).map(row -> {
            Object[] picked = new Object[pick.length];
            for (int i = 0; i < pick.length; i++) {
                picked[i] = row[pick[i]];
            }
            return picked;
        }).toList();
        return new Result(names, out, out.size() + " 行");
    }

    private Result update(Transaction tx, Sql.Update s) {
        Table table = db.table(s.table());
        for (Sql.Assignment a : s.set()) {
            if (table.column(a.column()) == Table.PRIMARY_KEY) {
                throw new DbException("不能修改主键。请删掉这一行，再插入新的");
            }
        }
        List<Object[]> rows = findAndLock(tx, table, s.where());
        for (Object[] row : rows) {
            Object[] changed = row.clone();
            for (Sql.Assignment a : s.set()) {
                int c = table.column(a.column());
                Object value = a.value();
                if (a.from() != null) {
                    Object old = row[table.column(a.from())];
                    boolean copy = a.value().equals(0L);
                    if (!copy && old != null && !(old instanceof Long)) {
                        throw new DbException("只有 INT 能加减：" + a.from());
                    }
                    value = old == null || copy ? old : (Object) add((Long) old, (Long) a.value());
                }
                changed[c] = check(table, c, value);
            }
            tx.put(table.id(), (Long) row[Table.PRIMARY_KEY], table.encodeRow(changed));
        }
        return Result.message("修改了 " + rows.size() + " 行");
    }

    private static long add(long a, long b) {
        try {
            return Math.addExact(a, b);
        } catch (ArithmeticException e) {
            throw new DbException("数字太大，超出了范围");
        }
    }

    private Result delete(Transaction tx, Sql.Delete s) {
        Table table = db.table(s.table());
        List<Object[]> rows = findAndLock(tx, table, s.where());
        rows.forEach(row -> tx.delete(table.id(), (Long) row[Table.PRIMARY_KEY]));
        return Result.message("删除了 " + rows.size() + " 行");
    }

    private Result explain(Sql.Select s) {
        Table table = db.table(s.table());
        s.where().forEach(c -> table.column(c.column()));
        Range r = range(table, s.where());
        String how = r.from > r.to ? "条件互相矛盾，不用查"
                : r.onePoint() ? "主键查找：从树根走到叶子，读 " + db.height(table.id()) + " 页"
                : r.everything() ? "全表扫描：每一行都要看"
                : "主键范围扫描：从 " + (r.from == Long.MIN_VALUE ? "最小" : r.from) + " 到 " + (r.to == Long.MAX_VALUE ? "最大" : r.to);
        String filter = s.where().stream().filter(c -> table.column(c.column()) != Table.PRIMARY_KEY)
                .map(c -> c.column() + " " + c.operator() + " " + c.value()).collect(Collectors.joining(" 并且 "));
        return Result.message(how + (filter.isEmpty() ? "" : "\n再检查：" + filter)
                + (s.orderBy() == null ? "" : "\n最后按 " + s.orderBy() + " 排序"));
    }
}
