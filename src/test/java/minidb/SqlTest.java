package minidb;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class SqlTest {
    private final Database db = empty();
    private final Session sql = new Session(db);

    private static Database empty() {
        CrashDisk.Power on = new CrashDisk.Power(TestDb.FOREVER);
        return new Database(new CrashDisk(on), new CrashDisk(on), new CrashDisk(on), TestDb.SMALL);
    }

    private List<String> rows(String query) {
        return rows(sql.execute(query));
    }

    private static List<String> rows(Session.Result result) {
        return result.rows().stream()
                .map(row -> Arrays.stream(row).map(v -> v == null ? "NULL" : v.toString()).collect(Collectors.joining("\t"))).toList();
    }

    private void people() {
        sql.execute("CREATE TABLE person (id INT PRIMARY KEY, name TEXT, age INT)");
        sql.execute("INSERT INTO person VALUES (1, '小王', 23), (2, '小李', 31), (3, 'O''Brien', NULL)");
    }

    /** 和 SQLite 逐条对照 6,000 句。题目由 scripts/make_sqlite_cases.py 生成。 */
    @Test
    void sameAnswersAsSqlite() throws IOException {
        List<String> lines;
        try (InputStream in = SqlTest.class.getResourceAsStream("/sqlite_cases.txt")) {
            lines = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8)).lines().toList();
        }
        Session session = null;
        int checked = 0;
        for (int i = 0; i < lines.size(); ) {
            String text = lines.get(i++).substring(2);
            List<String> want = new ArrayList<>();
            while (lines.get(i).startsWith("<")) {
                want.add(lines.get(i++).substring(2));
            }
            String end = lines.get(i++);
            if (text.startsWith("CREATE")) {
                session = new Session(empty());
            }
            Session s = session;
            if (end.equals("!")) {
                assertThrows(DbException.class, () -> s.execute(text), text);
            } else {
                Session.Result result = s.execute(text);
                assertEquals(want, rows(result), text);
                if (text.startsWith("INSERT") || text.startsWith("UPDATE") || text.startsWith("DELETE")) {
                    assertEquals(end.substring(2), result.message().replaceAll("\\D", ""), text);
                }
            }
            checked++;
        }
        assertEquals(6012, checked);
    }

    /** 一句插入 3 行，第 3 行主键重复：前两行也不能留下，但是事务前面的内容还在。 */
    @Test
    void failedStatementLeavesNothingBehind() {
        people();
        sql.execute("BEGIN");
        sql.execute("INSERT INTO person VALUES (10, 'a', 1)");
        assertThrows(DbException.class, () -> sql.execute("INSERT INTO person VALUES (11, 'b', 1), (12, 'c', 1), (1, 'd', 1)"));
        assertEquals(List.of("1", "2", "3", "10"), rows("SELECT id FROM person"));
        sql.execute("COMMIT");
        assertEquals(List.of("4"), rows("SELECT COUNT(*) FROM person"));
        assertThrows(DbException.class, () -> sql.execute("INSERT INTO person VALUES (11, 'b', 1), (1, 'd', 1)"));
        assertEquals(List.of("4"), rows("SELECT COUNT(*) FROM person"));
    }

    @Test
    void numbersThatAreTooBig() {
        sql.execute("CREATE TABLE big (id INT PRIMARY KEY, n INT)");
        sql.execute("INSERT INTO big VALUES (1, 9223372036854775807), (-9223372036854775808, -5)");
        assertThrows(DbException.class, () -> sql.execute("UPDATE big SET n = n + 1 WHERE id = 1"));
        assertThrows(DbException.class, () -> sql.execute("INSERT INTO big VALUES (3, 9223372036854775808)"));
        assertEquals(List.of("-9223372036854775808\t-5", "1\t9223372036854775807"), rows("SELECT * FROM big"));
        assertEquals(List.of(), rows("SELECT * FROM big WHERE id > 9223372036854775807"));
        assertEquals(List.of(), rows("SELECT * FROM big WHERE id < -9223372036854775808"));
        sql.execute("INSERT INTO big VALUES (4, 1)");
        assertThrows(DbException.class, () -> sql.execute("SELECT SUM(n) FROM big WHERE id > 0"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "SELECT * FROM person WHERE id = 2                 | 主键查找",
        "SELECT * FROM person WHERE id >= 2 AND id <= 2    | 主键查找",
        "SELECT * FROM person WHERE id > 1 AND id < 9      | 从 2 到 8",
        "SELECT * FROM person WHERE id BETWEEN 3 AND 5     | 从 3 到 5",
        "SELECT * FROM person WHERE id <> 1                | 全表扫描",
        "SELECT * FROM person WHERE age = 3                | 全表扫描",
        "SELECT * FROM person WHERE id > 5 AND id < 3      | 互相矛盾",
    })
    void explainShowsTheWay(String query, String expected) {
        people();
        String how = sql.execute("EXPLAIN " + query).message();
        assertTrue(how.contains(expected), how);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "", "SELEC 1", "SELECT * FROM", "SELECT * FROM nobody", "SELECT nothing FROM person", "SELECT * FROM person WHERE nothing = 1",
        "SELECT * FROM person WHERE name = 5", "SELECT * FROM person WHERE id = 1 OR id = 2", "SELECT * FROM person extra",
        "SELECT * FROM person WHERE name = 'open", "SELECT SUM(name) FROM person", "SELECT * FROM person ORDER BY nothing",
        "INSERT INTO person VALUES (1, 'x', 1)", "INSERT INTO person VALUES (9, 5, 1)", "INSERT INTO person VALUES (9)",
        "INSERT INTO person VALUES (NULL, 'x', 1)", "INSERT INTO person (name) VALUES ('x')", "UPDATE person SET id = 5",
        "UPDATE person SET name = name + 1", "UPDATE person SET age = 'x'", "DELETE FROM nobody", "COMMIT", "ROLLBACK",
        "CREATE TABLE person (id INT PRIMARY KEY)", "CREATE TABLE x (name TEXT PRIMARY KEY)", "CREATE TABLE x (id INT)",
        "CREATE TABLE x (id INT PRIMARY KEY, a FLOAT)", "CREATE TABLE x (id INT PRIMARY KEY, a INT, A INT)", "SELECT # FROM person",
    })
    void wrongStatementsGiveAClearError(String text) {
        people();
        DbException error = assertThrows(DbException.class, () -> sql.execute(text));
        assertTrue(error.getMessage().length() > 3);
        assertEquals(List.of("3"), rows("SELECT COUNT(*) FROM person"));       // 错误的语句什么都没有改
        assertEquals(0, (int) db.stats().get("现在的锁"));
    }

    @Test
    void rowTooLongAndTooManyColumns() {
        people();
        assertThrows(DbException.class, () -> sql.execute("INSERT INTO person VALUES (9, '" + "长".repeat(400) + "', 1)"));
        String columns = java.util.stream.IntStream.range(0, 200).mapToObj(i -> "column" + i + " INT").collect(Collectors.joining(", "));
        assertThrows(DbException.class, () -> sql.execute("CREATE TABLE wide (id INT PRIMARY KEY, " + columns + ")"));
        assertEquals(List.of("person"), db.tables());
    }

    @Test
    void twoSessions() throws Exception {
        people();
        try (Session other = new Session(db)) {
            sql.execute("BEGIN REPEATABLE READ");
            assertEquals(List.of("23"), rows("SELECT age FROM person WHERE id = 1"));
            other.execute("UPDATE person SET age = 24 WHERE id = 1");
            assertEquals(List.of("23"), rows("SELECT age FROM person WHERE id = 1"));
            DbException.Retry error = assertThrows(DbException.Retry.class, () -> sql.execute("UPDATE person SET age = age + 1 WHERE id = 1"));
            assertTrue(error.getMessage().contains("回滚"));
            assertTrue(!sql.inTransaction());

            sql.execute("BEGIN SERIALIZABLE");
            sql.execute("SELECT * FROM person WHERE id = 1 FOR UPDATE");
            CompletableFuture<Session.Result> waiting = TestDb.later(() -> other.execute("UPDATE person SET age = age + 1 WHERE id = 1"));
            assertTrue(TestDb.isBlocked(waiting));
            sql.execute("UPDATE person SET age = 50 WHERE id = 1");
            sql.execute("COMMIT");
            TestDb.finish(waiting);
            assertEquals(List.of("51"), rows("SELECT age FROM person WHERE id = 1"));
        }
    }

    /** 两个人同时把同一行的数字加 1，各 200 次，不用 BEGIN：结果必须是 400。 */
    @Test
    void singleStatementsNeverLoseUpdates() throws Exception {
        sql.execute("CREATE TABLE counter (id INT PRIMARY KEY, n INT)");
        sql.execute("INSERT INTO counter VALUES (1, 0)");
        List<CompletableFuture<Object>> all = new ArrayList<>();
        for (int t = 0; t < 2; t++) {
            all.add(TestDb.later(() -> {
                try (Session mine = new Session(db)) {
                    for (int i = 0; i < 200; i++) {
                        mine.execute("UPDATE counter SET n = n + 1 WHERE n >= 0");
                    }
                }
                return null;
            }));
        }
        for (CompletableFuture<Object> one : all) {
            TestDb.finish(one);
        }
        assertEquals(List.of("400"), rows("SELECT n FROM counter"));
    }

    /** 只剩 1 件，两个人同时买。第二个人等到锁以后，要重新检查条件，不能卖成 -1。 */
    @Test
    void lastItemIsSoldOnce() throws Exception {
        sql.execute("CREATE TABLE stock (id INT PRIMARY KEY, n INT)");
        sql.execute("INSERT INTO stock VALUES (1, 1)");
        String buy = "UPDATE stock SET n = n - 1 WHERE id = 1 AND n > 0";
        try (Session other = new Session(db)) {
            sql.execute("BEGIN READ COMMITTED");
            assertEquals("修改了 1 行", sql.execute(buy).message());
            CompletableFuture<Session.Result> second = TestDb.later(() -> other.execute(buy));
            assertTrue(TestDb.isBlocked(second));
            sql.execute("COMMIT");
            assertEquals("修改了 0 行", TestDb.finish(second).message());
        }
        assertEquals(List.of("0"), rows("SELECT n FROM stock"));
    }

    @Test
    void sameTableIsCreatedOnce() throws Exception {
        CrashDisk.Power on = new CrashDisk.Power(TestDb.FOREVER);       // 硬盘慢一点，几个人才会真的撞在一起
        Database slow = new Database(new CrashDisk(on), new CrashDisk(on), new WalTest.SlowDisk(new CrashDisk(on), Duration.ofMillis(20)), TestDb.SMALL);
        List<CompletableFuture<Boolean>> all = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            all.add(TestDb.later(() -> {
                try (Session mine = new Session(slow)) {
                    mine.execute("CREATE TABLE race (id INT PRIMARY KEY)");
                    return true;
                } catch (DbException e) {
                    return false;
                }
            }));
        }
        int created = 0;
        for (CompletableFuture<Boolean> one : all) {
            created += TestDb.finish(one) ? 1 : 0;
        }
        assertEquals(1, created);
        assertEquals(List.of("race"), slow.tables());
    }

    @Test
    void everythingIsStillThereAfterReopening(@TempDir Path folder) {
        try (Database first = Database.open(folder); Session s = new Session(first)) {
            s.execute("CREATE TABLE 学生 (编号 INT PRIMARY KEY, 名字 TEXT)");
            s.execute("INSERT INTO 学生 VALUES (1, '王同学')");
            s.execute("BEGIN");
            s.execute("INSERT INTO 学生 VALUES (2, '没有提交')");
        }
        try (Database again = Database.open(folder); Session s = new Session(again)) {
            assertEquals(List.of("1\t王同学"), rows(s.execute("SELECT * FROM 学生")));
            assertEquals(0, again.replayed);                    // 正常关闭会做检查点，不用重放日志
        }
    }

    @Test
    void createTableInsideTransactionIsRefused() {
        sql.execute("BEGIN");
        assertThrows(DbException.class, () -> sql.execute("CREATE TABLE x (id INT PRIMARY KEY)"));
        sql.execute("ROLLBACK");
        assertEquals(List.of(), db.tables());
    }

    // ------------------------------------------------------------ 命令行

    private String shell(String input) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (Session session = new Session(db)) {
            Shell.run(db, session, new BufferedReader(new StringReader(input)), new PrintStream(out, true, StandardCharsets.UTF_8));
        }
        return out.toString(StandardCharsets.UTF_8);
    }

    @Test
    void shellRunsStatementsAcrossLinesAndCommands() throws IOException {
        String out = shell("""
                CREATE TABLE a (id INT PRIMARY KEY,
                  name TEXT); INSERT INTO a VALUES (1, 'x;y');
                SELECT * FROM a;
                .fill a 3000
                .tables
                .tree a
                .check
                .stats
                .help
                .nothing
                .tree nobody
                SELECT oops;
                .quit
                SELECT * FROM a;
                """);
        for (String expected : List.of("建好了表 a", "x;y", "写入了 3000 行", "第 2 层", "a：没有坏，3000 行", "日志 sync 次数", ".quit",
                "不认识的命令：.nothing", "没有这张表：nobody", "这里应该是 FROM")) {
            assertTrue(out.contains(expected), "没有看到“" + expected + "”：\n" + out);
        }
        assertTrue(!out.contains("名字999\n"), ".quit 以后不应该再执行");
    }

    @Test
    void rowsAreCodedCompactly() {
        Table table = new Table(1, "t", List.of(new Table.Column("id", Table.Type.INT), new Table.Column("a", Table.Type.TEXT),
                new Table.Column("b", Table.Type.INT)), 1);
        byte[] bytes = table.encodeRow(new Object[] {7L, "你好", null});
        assertEquals(1 + 4 + 6 + 1, bytes.length);
        assertArrayEquals(new Object[] {7L, "你好", null}, table.decodeRow(7, bytes));
        assertNull(table.decodeRow(7, bytes)[2]);
        assertEquals(table, Table.decode(1, table.encode()));
    }
}
