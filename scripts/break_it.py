"""故意改坏代码，一次一处，看测试能不能发现。（这种检查叫变异测试）

测试全部通过，不等于没有错误，也可能是测试太松。所以反过来检查测试：
把代码改坏以后，如果测试还是全部通过，就说明少了一个测试。

用法：
    python3 scripts/break_it.py            # 48 处全部做一遍，大约 15 分钟
    python3 scripts/break_it.py 0 21       # 只做第 0 处和第 21 处

每一处都在临时文件夹里改，不会动到这里的代码。结果写到 results/broken_code.json。
"""
import json
import os
import re
import shutil
import signal
import subprocess
import sys
import tempfile
import time
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
TIME_LIMIT = 120        # 正常不到半分钟。超过两分钟，说明程序卡住了，也算发现

# （文件，原来的代码，改成什么，说明）。原来的代码必须正好出现一次
BREAKS = [
    # ---- 预写日志
    ("Wal.java", "            disk.sync();\n            syncs++;", "            syncs++;", "提交时不 sync"),
    ("Wal.java", "if (crc != crc(body)) {", "if (false) {", "重放时不检查校验码"),
    ("Wal.java", "        if (position < disk.size()) {\n            disk.truncate(position);", "        if (false) {\n            disk.truncate(position);", "不删掉只写了一半的尾巴"),
    ("Wal.java", "再 sync 一次却说成功\n            broken = e;", "再 sync 一次却说成功", "sync 失败以后还继续用"),
    # ---- 页和检查点
    ("Pager.java", "        journal.sync();                                         // 从这里开始，停电也能补完", "", "journal 没有 sync 就改数据文件"),
    ("Pager.java", "        data.sync();\n        journal.truncate(0);\n        journal.sync();\n\n        dirty", "        journal.truncate(0);\n        journal.sync();\n\n        dirty", "数据文件没有 sync 就清空 journal"),
    ("Pager.java", "        if (complete) {", "        if (false) {", "重新打开时不用 journal 补"),
    ("Pager.java", "&& ByteBuffer.wrap(bytes, (int) expected - 4, 4).getInt() == crc(bytes, (int) expected - 4)", "", "不检查 journal 的校验码"),
    ("Pager.java", "            clean.remove(node.id);\n        }\n    }\n\n    synchronized Node allocate", "        }\n    }\n\n    synchronized Node allocate", "改过的页还留在干净的缓存里（内容一样，只是浪费内存）"),
    # ---- 提交和恢复
    ("Database.java", "            waitWhile(() -> busy && !mine.done);\n            if (mine.done) {", "            if (busy) {", "不等组长 sync 完，就说提交成功"),
    ("Database.java", "                for (Commit c : group) {", "                java.util.Collections.reverse(group);\n                for (Commit c : group) {", "组长不按号码的顺序改"),
    ("Database.java", "        if (lsn <= lastApplied) {\n            return;", "        if (false) {\n            return;", "重放已经在数据文件里的日志"),
    ("Database.java", "boolean someoneReading = oldestSnapshot() != LATEST;", "boolean someoneReading = false;", "不保留旧版本"),
    ("Database.java", "                rows.putAll(versions.range(table, from, upTo, snapshot));", "", "扫描时不看旧版本"),
    ("Database.java", "                versions.clean(oldestSnapshot());", "", "不清理旧版本"),
    ("Database.java", "                pager.checkpoint(lastApplied);\n                wal.clear();", "                wal.clear();\n                pager.checkpoint(lastApplied);", "先清空日志，再写数据文件"),
    ("Database.java", "                stop(e);\n                throw e;\n            } finally {\n                store", "                throw e;\n            } finally {\n                store", "检查点失败以后还继续用"),
    ("Database.java", "            locks.lock(tx.id, LockManager.Target.table(0), LockManager.Mode.X);     // 同时只能有一个人建表", "", "建表不加锁"),
    ("Database.java", "        if (failure == null && tooMuchToRedo()) {", "        if (false) {", "从不自动做检查点"),
    # ---- 旧版本
    ("VersionStore.java", "if (old.until > snapshot) {", "if (old.until >= snapshot) {", "旧版本的边界差一"),
    ("VersionStore.java", "order.peek().until <= oldestSnapshot", "order.peek().until <= oldestSnapshot + 1", "旧版本清理得太早"),
    # ---- 事务
    ("Transaction.java", "if (isolation == Isolation.REPEATABLE_READ && db.changedSince(table, key, snapshot)) {", "if (false) {", "不检查写冲突"),
    ("Transaction.java", "            lock(Target.row(table, key), Mode.S);               // 键不存在也锁住，这样别人不能插进来", "", "可串行化：读一行不加锁"),
    ("Transaction.java", "            lock(Target.table(table), Mode.S);                  // 锁整张表，防止“幻读”：别人往范围里插入新的行", "", "可串行化：扫描不加锁"),
    ("Transaction.java", "                rows.putAll(mine.subMap(next, true, batch.upTo(), true));", "", "扫描时看不到自己的修改"),
    ("Transaction.java", "case READ_COMMITTED -> db.openSnapshot();", "case READ_COMMITTED -> { db.openSnapshot(); yield Database.LATEST; }", "读已提交：扫描不用快照"),
    ("Transaction.java", "        lock(Target.row(table, key), Mode.X);\n", "", "写的时候不锁行"),
    ("Transaction.java", "        lock(Target.table(table), Mode.IX);\n", "", "写的时候不加意向锁"),
    # ---- 锁
    ("LockManager.java", "                    breakDeadlock(tx);\n", "", "不检查死锁"),
    ("LockManager.java", ".max().orElse(start)", ".min().orElse(start)", "死锁时让最老的失败"),
    ("LockManager.java", "entry.queue.addFirst(request); ", "entry.queue.addLast(request); ", "升级锁排到队伍最后"),
    ("LockManager.java", "if (earlier.tx != request.tx && !compatible(earlier.mode, request.mode)) {", "if (false) {", "可以插队"),
    ("LockManager.java", "                    removeIfEmpty(target, entry);\n                }\n                changed.signalAll();", "                    removeIfEmpty(target, entry);\n                }", "放锁以后不叫醒别人"),
    ("LockManager.java", "        return Mode.X;\n    }\n\n    private static boolean compatible", "        return Mode.IX;\n    }\n\n    private static boolean compatible", "S 加 IX 只当成 IX"),
    ("LockManager.java", "                victims.remove(tx);                             // 被选中以后，圈可能已经因为别的原因解开了\n", "", "拿到锁以后，不取消“被选中失败”的标记"),
    # ---- B+ 树
    ("BTree.java", "        right.next = left.next;\n", "", "叶子链表断开"),
    ("BTree.java", "            left.keys.add(parent.keys.get(l));                  // 内部节点合并时，上一层的分界键要拿下来", "            left.keys.add(parent.keys.get(l) + 1);", "合并时分界键错了"),
    ("BTree.java", "            if (key > to) {", "            if (key >= to) {", "范围查询少了最后一行"),
    ("BTree.java", "old != null && child.size() < TOO_SMALL", "false", "删除以后不合并"),
    ("BTree.java", "        pager.free(child);\n    }\n\n    // --", "    }\n\n    // --", "树变矮时不回收页"),
    ("BTree.java", "left.next == 0 && left.keys.get(left.keys.size() - 1) == inserted", "false", "编号一直变大时，也对半分"),
    ("Node.java", "return i >= 0 ? i + 1 : -(i + 1);\n    }\n\n    byte", "return i >= 0 ? i : -(i + 1);\n    }\n\n    byte", "等于分界键时走错方向"),
    ("Node.java", "if (in.getInt() != checksum(page)) {", "if (in.getInt() == 0) {", "读页时不检查校验码"),
    # ---- SQL
    ("Session.java", "            current.undoStatement();                            // 比如一次插入 3 行，第 3 行主键重复：前 2 行也不能留下\n", "", "一句失败了，不撤销它已经改的"),
    ("Session.java", "                if (matches(table, row, where)) {\n                    out.add(row);", "                if (true) {\n                    out.add(row);", "锁住以后不重新检查条件"),
    ("Session.java", "from = Math.max(from, v + 1);", "from = Math.max(from, v);", "“大于”多看一行"),
    ("Session.java", "return false;                                   // 和空值比较，结果都是“不知道”，按 SQL 的规则算不符合", "return have == c.value();", "空值等于空值"),
    ("Session.java", "            if (tx.getForUpdate(table.id(), key) != null) {", "            if (false) {", "不检查主键重复"),
]


def run_tests(folder: Path) -> tuple[str, list[str]]:
    """在 folder 里跑全部测试。返回结果，和失败的测试名字。"""
    junit = Path(os.environ.get("JUNIT", "/usr/share/java")) / "junit-jupiter-api.jar"
    command = ["sh", "run_tests.sh"] if junit.exists() else ["mvn", "-B", "test"]
    # 单独一个进程组：超时的时候，测试启动的其他程序也要一起停掉
    process = subprocess.Popen(command, cwd=folder, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, start_new_session=True)
    try:
        output, _ = process.communicate(timeout=TIME_LIMIT)
    except subprocess.TimeoutExpired:
        os.killpg(process.pid, signal.SIGKILL)
        process.communicate()
        return "发现（卡住了）", []
    if process.returncode == 0:
        return "没有发现", []
    failed = re.findall(r"JUnit Jupiter:(\w+):(\w+)", output) or re.findall(r"^\[ERROR\]\s+(\w+Test)\.(\w+)", output, re.M)
    if not failed:
        raise SystemExit("不是测试失败，是没有编译成功：\n" + output[-2000:])
    return "发现", sorted({f"{a}.{b}" for a, b in failed})


def main() -> None:
    chosen = [int(a) for a in sys.argv[1:]] or range(len(BREAKS))
    results = []
    for i in chosen:
        name, old, new, what = BREAKS[i]
        with tempfile.TemporaryDirectory(ignore_cleanup_errors=True) as temp:
            copy = Path(temp) / "mini-db"
            shutil.copytree(ROOT, copy, ignore=shutil.ignore_patterns("target", ".git", "*.db", "*.log"))
            file = copy / "src/main/java/minidb" / name
            code = file.read_text(encoding="utf-8")
            if code.count(old) != 1:
                raise SystemExit(f"第 {i} 处：原来的代码出现了 {code.count(old)} 次，应该正好 1 次（{name}，{what}）")
            file.write_text(code.replace(old, new), encoding="utf-8")
            start = time.time()
            result, tests = run_tests(copy)
        print(f"{i:2} {result}  {name}：{what}  {', '.join(tests[:3])}  {time.time() - start:.0f} 秒", flush=True)
        results.append({"文件": name, "改坏了什么": what, "结果": result, "发现它的测试": tests})
    found = sum(r["结果"] != "没有发现" for r in results)
    print(f"一共 {len(results)} 处，发现 {found} 处")
    if len(results) == len(BREAKS):
        (ROOT / "results/broken_code.json").write_text(json.dumps(results, ensure_ascii=False, indent=1) + "\n", encoding="utf-8")


if __name__ == "__main__":
    main()
