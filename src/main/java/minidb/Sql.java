package minidb;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 把一句 SQL 变成程序能执行的结构。分两步：先切成一个个词（{@link #words}），再按语法一个个读。
 *
 * <p>支持的语句：
 * <pre>
 * CREATE TABLE t (id INT PRIMARY KEY, name TEXT, age INT)
 * INSERT INTO t [(id, name)] VALUES (1, 'a'), (2, 'b')
 * SELECT * | 列, … | COUNT(*) | SUM(列) FROM t [WHERE 条件 AND 条件 …] [ORDER BY 列 [DESC]] [LIMIT n] [FOR UPDATE]
 * UPDATE t SET 列 = 值 | 列 + 数字 | 列 - 数字, … [WHERE …]
 * DELETE FROM t [WHERE …]
 * EXPLAIN SELECT …
 * BEGIN [READ COMMITTED | REPEATABLE READ | SERIALIZABLE] / COMMIT / ROLLBACK
 * </pre>
 */
final class Sql {

    // ------------------------------------------------------------ 语句的种类

    /** sealed 表示：只有下面列出的这几种，编译器会检查有没有漏掉。 */
    sealed interface Statement permits CreateTable, Insert, Select, Update, Delete, Explain, Begin, Commit, Rollback {}

    record CreateTable(String table, List<Table.Column> columns) implements Statement {}

    record Insert(String table, List<String> columns, List<List<Object>> rows) implements Statement {}

    /** aggregate 是 null、COUNT 或 SUM。columns 是空的表示 *。 */
    record Select(String table, List<String> columns, String aggregate, List<Condition> where, String orderBy, boolean descending,
                  long limit, boolean forUpdate) implements Statement {}

    record Update(String table, List<Assignment> set, List<Condition> where) implements Statement {}

    record Delete(String table, List<Condition> where) implements Statement {}

    record Explain(Select select) implements Statement {}

    record Begin(Isolation isolation) implements Statement {}

    record Commit() implements Statement {}

    record Rollback() implements Statement {}

    /** 列 比较 值，例如 age >= 18。 */
    record Condition(String column, String operator, Object value) {}

    /** 列 = value，或者 列 = from ± value。from 是 null 表示直接赋值。 */
    record Assignment(String column, String from, Object value) {}

    // ------------------------------------------------------------ 切词

    private enum Kind { NAME, NUMBER, STRING, SIGN, END }

    private record Word(Kind kind, String text) {}

    private static List<Word> words(String sql) {
        List<Word> out = new ArrayList<>();
        int i = 0;
        while (i < sql.length()) {
            char c = sql.charAt(i);
            int start = i;
            if (Character.isWhitespace(c)) {
                i++;
            } else if (Character.isLetter(c) || c == '_') {
                while (i < sql.length() && (Character.isLetterOrDigit(sql.charAt(i)) || sql.charAt(i) == '_')) {
                    i++;
                }
                out.add(new Word(Kind.NAME, sql.substring(start, i)));
            } else if (Character.isDigit(c)) {
                while (i < sql.length() && Character.isDigit(sql.charAt(i))) {
                    i++;
                }
                out.add(new Word(Kind.NUMBER, sql.substring(start, i)));
            } else if (c == '\'') {
                StringBuilder text = new StringBuilder();
                for (i++; ; i++) {
                    if (i >= sql.length()) {
                        throw new DbException("文字没有写完，少了一个单引号");
                    }
                    if (sql.charAt(i) == '\'') {
                        if (i + 1 < sql.length() && sql.charAt(i + 1) == '\'') {
                            i++;                                // 两个单引号表示一个单引号
                        } else {
                            i++;
                            break;
                        }
                    }
                    text.append(sql.charAt(i));
                }
                out.add(new Word(Kind.STRING, text.toString()));
            } else {
                String two = sql.substring(i, Math.min(i + 2, sql.length()));
                String sign = List.of("<=", ">=", "<>", "!=").contains(two) ? two : String.valueOf(c);
                if (sign.length() == 1 && "(),=<>*+-;".indexOf(c) < 0) {
                    throw new DbException("不认识的符号：" + c);
                }
                i += sign.length();
                out.add(new Word(Kind.SIGN, sign.equals("!=") ? "<>" : sign));
            }
        }
        out.add(new Word(Kind.END, "语句结尾"));
        return out;
    }

    // ------------------------------------------------------------ 按语法读

    private final List<Word> words;
    private int at;

    private Sql(String text) {
        this.words = words(text);
    }

    static Statement parse(String text) {
        Sql sql = new Sql(text);
        Statement out = sql.statement();
        sql.accept(";");
        if (sql.peek().kind != Kind.END) {
            throw new DbException("看不懂这里：" + sql.peek().text);
        }
        return out;
    }

    private Statement statement() {
        if (accept("CREATE")) {
            expect("TABLE");
            return createTable();
        }
        if (accept("INSERT")) {
            expect("INTO");
            return insert();
        }
        if (accept("SELECT")) {
            return select();
        }
        if (accept("UPDATE")) {
            return update();
        }
        if (accept("DELETE")) {
            expect("FROM");
            return new Delete(name(), where());
        }
        if (accept("EXPLAIN")) {
            expect("SELECT");
            return new Explain(select());
        }
        if (accept("BEGIN")) {
            return new Begin(isolation());
        }
        if (accept("COMMIT")) {
            return new Commit();
        }
        if (accept("ROLLBACK")) {
            return new Rollback();
        }
        throw new DbException("不支持的语句：" + peek().text);
    }

    private CreateTable createTable() {
        String table = name();
        expect("(");
        List<Table.Column> columns = new ArrayList<>();
        do {
            String column = name();
            String type = name().toUpperCase(Locale.ROOT);
            Table.Type t = switch (type) {
                case "INT", "INTEGER", "BIGINT" -> Table.Type.INT;
                case "TEXT", "VARCHAR" -> Table.Type.TEXT;
                default -> throw new DbException("不支持的类型：" + type + "。只有 INT 和 TEXT");
            };
            if (accept("PRIMARY")) {
                expect("KEY");
                if (!columns.isEmpty() || t != Table.Type.INT) {
                    throw new DbException("主键必须是第一列，类型是 INT");
                }
            } else if (columns.isEmpty()) {
                throw new DbException("第一列要写成主键，例如：id INT PRIMARY KEY");
            }
            for (Table.Column c : columns) {
                if (c.name().equalsIgnoreCase(column)) {
                    throw new DbException("有两列叫同一个名字：" + column);
                }
            }
            columns.add(new Table.Column(column, t));
        } while (accept(","));
        expect(")");
        return new CreateTable(table, columns);
    }

    private Insert insert() {
        String table = name();
        List<String> columns = new ArrayList<>();
        if (accept("(")) {
            do {
                columns.add(name());
            } while (accept(","));
            expect(")");
        }
        expect("VALUES");
        List<List<Object>> rows = new ArrayList<>();
        do {
            expect("(");
            List<Object> row = new ArrayList<>();
            do {
                row.add(value());
            } while (accept(","));
            expect(")");
            rows.add(row);
        } while (accept(","));
        return new Insert(table, columns, rows);
    }

    private Select select() {
        List<String> columns = new ArrayList<>();
        String aggregate = null;
        if (isWord("COUNT") && next(1).text.equals("(")) {
            at += 2;
            expect("*");
            expect(")");
            aggregate = "COUNT";
        } else if (isWord("SUM") && next(1).text.equals("(")) {
            at += 2;
            columns.add(name());
            expect(")");
            aggregate = "SUM";
        } else if (!accept("*")) {
            do {
                columns.add(name());
            } while (accept(","));
        }
        expect("FROM");
        String table = name();
        List<Condition> where = where();
        String orderBy = null;
        boolean descending = false;
        if (accept("ORDER")) {
            expect("BY");
            orderBy = name();
            descending = accept("DESC");
            if (!descending) {
                accept("ASC");
            }
        }
        long limit = Long.MAX_VALUE;
        if (accept("LIMIT")) {
            limit = number();
        }
        boolean forUpdate = accept("FOR");
        if (forUpdate) {
            expect("UPDATE");
        }
        return new Select(table, columns, aggregate, where, orderBy, descending, limit, forUpdate);
    }

    private Update update() {
        String table = name();
        expect("SET");
        List<Assignment> set = new ArrayList<>();
        do {
            String column = name();
            expect("=");
            if (peek().kind == Kind.NAME && !isWord("NULL")) {
                String from = name();
                boolean minus = accept("-");
                if (!minus && !accept("+")) {
                    set.add(new Assignment(column, from, 0L));
                    continue;
                }
                long n = number();
                set.add(new Assignment(column, from, minus ? -n : n));
            } else {
                set.add(new Assignment(column, null, value()));
            }
        } while (accept(","));
        return new Update(table, set, where());
    }

    private List<Condition> where() {
        List<Condition> out = new ArrayList<>();
        if (!accept("WHERE")) {
            return out;
        }
        do {
            String column = name();
            if (accept("BETWEEN")) {
                out.add(new Condition(column, ">=", value()));
                expect("AND");
                out.add(new Condition(column, "<=", value()));
            } else {
                String operator = peek().text;
                if (!List.of("=", "<", ">", "<=", ">=", "<>").contains(operator)) {
                    throw new DbException("这里应该是比较符号，不是：" + operator);
                }
                at++;
                out.add(new Condition(column, operator, value()));
            }
        } while (accept("AND"));
        return out;
    }

    private Isolation isolation() {
        accept("ISOLATION");
        accept("LEVEL");
        if (accept("READ")) {
            expect("COMMITTED");
            return Isolation.READ_COMMITTED;
        }
        if (accept("SERIALIZABLE")) {
            return Isolation.SERIALIZABLE;
        }
        if (accept("REPEATABLE")) {
            expect("READ");
        }
        return Isolation.REPEATABLE_READ;                       // 不写就是可重复读，和 MySQL 一样
    }

    // ------------------------------------------------------------ 小工具

    private Word peek() {
        return words.get(at);
    }

    private Word next(int n) {
        return words.get(Math.min(at + n, words.size() - 1));
    }

    private boolean isWord(String word) {
        Word w = peek();
        return (w.kind == Kind.NAME || w.kind == Kind.SIGN) && w.text.equalsIgnoreCase(word);
    }

    /** 如果现在正好是这个词，就往前走一步，返回 true。 */
    private boolean accept(String word) {
        if (isWord(word)) {
            at++;
            return true;
        }
        return false;
    }

    private void expect(String word) {
        if (!accept(word)) {
            throw new DbException("这里应该是 " + word + "，不是：" + peek().text);
        }
    }

    private String name() {
        if (peek().kind != Kind.NAME) {
            throw new DbException("这里应该是一个名字，不是：" + peek().text);
        }
        return words.get(at++).text;
    }

    private long number() {
        boolean minus = accept("-");
        if (peek().kind != Kind.NUMBER) {
            throw new DbException("这里应该是数字，不是：" + peek().text);
        }
        String text = (minus ? "-" : "") + words.get(at++).text;
        try {
            return Long.parseLong(text);
        } catch (NumberFormatException e) {
            throw new DbException("数字太大了：" + text);
        }
    }

    private Object value() {
        if (peek().kind == Kind.STRING) {
            return words.get(at++).text;
        }
        if (accept("NULL")) {
            return null;
        }
        return number();
    }
}
