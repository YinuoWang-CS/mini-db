package minidb;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/** 命令行。用法：java -jar mini-db.jar 文件夹 */
public final class Shell {
    private static final String HELP = """
            输入 SQL，用分号结束。例子：
              CREATE TABLE person (id INT PRIMARY KEY, name TEXT, age INT);
              INSERT INTO person VALUES (1, '小王', 23), (2, '小李', 31);
              SELECT * FROM person WHERE age > 25;
              EXPLAIN SELECT * FROM person WHERE id = 2;
              BEGIN; UPDATE person SET age = age + 1 WHERE id = 1; COMMIT;
            其他命令：
              .tables      有哪些表
              .tree 表名    画出这张表的 B+ 树
              .stats       缓存、日志、锁的数字
              .check       检查有没有坏
              .fill 表名 n  插入 n 行随机数据（表要有 id INT 主键）
              .help        看这个说明
              .quit        退出
            """;

    private Shell() {}

    public static void main(String[] args) throws IOException {
        PrintStream out = new PrintStream(System.out, true, StandardCharsets.UTF_8);
        if (args.length != 1) {
            out.println("用法：java -jar mini-db.jar 文件夹");
            System.exit(2);
        }
        try (Database db = Database.open(Path.of(args[0])); Session session = new Session(db)) {
            out.println("mini-db 已打开 " + args[0] + (db.replayed > 0 ? "，从日志恢复了 " + db.replayed + " 个事务" : "") + "。输入 .help 看说明");
            run(db, session, new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8)), out);
        } catch (DbException e) {
            out.println("出错了：" + e.getMessage());
            System.exit(1);
        }
    }

    static void run(Database db, Session session, BufferedReader in, PrintStream out) throws IOException {
        StringBuilder sql = new StringBuilder();
        while (true) {
            out.print(sql.isEmpty() ? session.inTransaction() ? "事务中> " : "mini-db> " : "    ...> ");
            out.flush();
            String line = in.readLine();
            if (line == null || line.strip().equals(".quit")) {
                return;
            }
            if (sql.isEmpty() && line.startsWith(".")) {
                try {
                    command(db, line.strip().split("\\s+"), out);
                } catch (DbException | NumberFormatException e) {
                    out.println("出错了：" + e.getMessage());
                }
                continue;
            }
            sql.append(line).append('\n');
            int end;
            while ((end = endOfStatement(sql)) >= 0) {
                String one = sql.substring(0, end);
                sql.delete(0, end + 1);
                if (!one.isBlank()) {
                    execute(session, one, out);
                }
            }
            if (sql.toString().isBlank()) {
                sql.setLength(0);
            }
        }
    }

    /** 找到第一个不在引号里的分号。 */
    private static int endOfStatement(CharSequence sql) {
        boolean quoted = false;
        for (int i = 0; i < sql.length(); i++) {
            char c = sql.charAt(i);
            if (c == '\'') {
                quoted = !quoted;
            } else if (c == ';' && !quoted) {
                return i;
            }
        }
        return -1;
    }

    private static void execute(Session session, String sql, PrintStream out) {
        try {
            long start = System.nanoTime();
            Session.Result result = session.execute(sql);
            double ms = (System.nanoTime() - start) / 1e6;
            if (!result.columns().isEmpty()) {
                print(result, out);
            }
            out.printf("%s（%.1f 毫秒）%n", result.message(), ms);
        } catch (DbException e) {
            out.println("出错了：" + e.getMessage());
        }
    }

    private static void command(Database db, String[] words, PrintStream out) {
        switch (words[0]) {
            case ".help" -> out.print(HELP);
            case ".tables" -> db.tables().forEach(out::println);
            case ".stats" -> db.stats().forEach((k, v) -> out.println(k + "：" + v));
            case ".check" -> db.check().forEach((k, v) -> out.println(k + "：没有坏，" + v + " 行"));
            case ".tree" -> out.print(db.draw(db.table(need(words, 1)).id()));
            case ".fill" -> fill(db, db.table(need(words, 1)), Integer.parseInt(need(words, 2)), out);
            default -> out.println("不认识的命令：" + words[0] + "。输入 .help 看说明");
        }
    }

    private static String need(String[] words, int i) {
        if (words.length <= i) {
            throw new DbException("命令不完整。输入 .help 看说明");
        }
        return words[i];
    }

    private static void fill(Database db, Table table, int n, PrintStream out) {
        java.util.Random random = new java.util.Random(1);
        long start = System.nanoTime();
        for (int from = 0; from < n; from += 1000) {
            int first = from + 1;
            int last = Math.min(from + 1000, n);
            db.run(Isolation.READ_COMMITTED, tx -> {
                for (int id = first; id <= last; id++) {
                    Object[] row = new Object[table.columns().size()];
                    row[0] = (long) id;
                    for (int c = 1; c < row.length; c++) {
                        row[c] = table.columns().get(c).type() == Table.Type.INT ? (Object) (long) random.nextInt(100) : "名字" + random.nextInt(1000);
                    }
                    tx.put(table.id(), id, table.encodeRow(row));
                }
                return null;
            });
        }
        out.printf("写入了 %d 行（%.0f 毫秒）%n", n, (System.nanoTime() - start) / 1e6);
    }

    private static void print(Session.Result result, PrintStream out) {
        List<String[]> lines = new ArrayList<>();
        lines.add(result.columns().toArray(String[]::new));
        for (Object[] row : result.rows()) {
            String[] line = new String[row.length];
            for (int i = 0; i < row.length; i++) {
                line[i] = row[i] == null ? "NULL" : row[i].toString();
            }
            lines.add(line);
        }
        int[] width = new int[result.columns().size()];
        for (String[] line : lines) {
            for (int i = 0; i < width.length; i++) {
                width[i] = Math.max(width[i], width(line[i]));
            }
        }
        for (int n = 0; n < lines.size(); n++) {
            StringBuilder text = new StringBuilder();
            for (int i = 0; i < width.length; i++) {
                String cell = lines.get(n)[i];
                text.append(i == 0 ? "" : " | ").append(cell).append(" ".repeat(width[i] - width(cell)));
            }
            out.println(text.toString().stripTrailing());
            if (n == 0) {
                out.println("-".repeat(java.util.Arrays.stream(width).sum() + 3 * (width.length - 1)));
            }
        }
    }

    /** 一个汉字占两格。 */
    private static int width(String text) {
        return text.codePoints().map(c -> c > 0x2E80 ? 2 : 1).sum();
    }
}
