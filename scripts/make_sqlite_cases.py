"""用 SQLite 出题：随机生成 SQL，记下 SQLite 的答案。Java 测试 SqlTest 会逐条对照。

为什么这样做：自己写的测试，只能想到自己想得到的情况。SQLite 是用得最多的数据库，
同样的语句，两边的答案应该一样。

用法：python3 scripts/make_sqlite_cases.py > src/test/resources/sqlite_cases.txt
格式：> 语句    < 一行结果    # 修改了几行    ! 出错
"""

import random
import sqlite3
import sys

NAMES = ["小王", "小李", "Ali", "O''Brien", "", "zoo", "A", "a", "张 三", "x-1"]


def condition(rng):
    column = rng.choice(["id", "id", "age", "score", "name"])
    if column == "name":
        return f"name {rng.choice(['=', '<>', '<', '>='])} '{rng.choice(NAMES)}'"
    value = rng.randint(-5, 65) if column == "id" else rng.randint(-3, 30)
    if rng.random() < 0.2:
        return f"{column} BETWEEN {value} AND {value + rng.randint(-2, 20)}"
    return f"{column} {rng.choice(['=', '<>', '<', '<=', '>', '>='])} {rng.choice([value, value, value, 'NULL'])}"


def where(rng):
    count = rng.choice([0, 1, 1, 1, 2, 2, 3])
    return " WHERE " + " AND ".join(condition(rng) for _ in range(count)) if count else ""


def row(rng):
    number = lambda: rng.choice(["NULL", *[str(rng.randint(-3, 30))] * 5])
    name = rng.choice(["NULL", *[f"'{rng.choice(NAMES)}'"] * 6])
    return f"({rng.randint(0, 60)}, {name}, {number()}, {number()})"


def statement(rng):
    kind = rng.random()
    if kind < 0.25:
        return "INSERT INTO t VALUES " + ", ".join(row(rng) for _ in range(rng.choice([1, 1, 2, 3])))
    if kind < 0.28:
        return f"INSERT INTO t (name, id) VALUES ('{rng.choice(NAMES)}', {rng.randint(0, 60)})"
    if kind < 0.42:
        change = rng.choice(["age = age + 1", "age = age - 2, score = age", "score = age", "name = 'Ali'", "age = NULL",
                             "score = score + 3, age = 7", f"name = '{rng.choice(NAMES)}'"])
        return f"UPDATE t SET {change}{where(rng)}"
    if kind < 0.52:
        return f"DELETE FROM t{where(rng) or ' WHERE id > 40'}"
    if kind < 0.62:
        return f"SELECT COUNT(*) FROM t{where(rng)}"
    if kind < 0.72:
        return f"SELECT SUM({rng.choice(['age', 'score', 'id'])}) FROM t{where(rng)}"
    columns = rng.choice(["*", "*", "id", "name, age", "score, id, score"])
    # 按别的列排序时，值一样的行谁先谁后没有规定，所以只按 id 排序
    order = rng.choice(["", " ORDER BY id", " ORDER BY id DESC"])
    limit = rng.choice(["", "", f" LIMIT {rng.randint(0, 12)}"])
    return f"SELECT {columns} FROM t{where(rng)}{order}{limit}"


def main():
    rng = random.Random(20261225)
    for database in range(12):
        db = sqlite3.connect(":memory:", isolation_level=None)
        out = ["CREATE TABLE t (id INT PRIMARY KEY, name TEXT, age INT, score INT)"]
        print(">", out[0])
        db.execute("CREATE TABLE t (id INTEGER PRIMARY KEY, name TEXT, age INT, score INT)")
        print("# 0")
        inside = False
        for _ in range(500):
            sql = statement(rng)
            if rng.random() < 0.06:
                sql = rng.choice(["COMMIT", "ROLLBACK"]) if inside else "BEGIN"
                inside = not inside
            print(">", sql)
            try:
                cursor = db.execute(sql)
            except sqlite3.IntegrityError:
                print("!")
                continue
            if cursor.description:
                for values in cursor.fetchall():
                    print("<", "\t".join("NULL" if v is None else str(v) for v in values))
                print(f"# {0}")
            else:
                print("#", max(cursor.rowcount, 0))
        db.close()


if __name__ == "__main__":
    sys.stdout.reconfigure(encoding="utf-8")
    main()
