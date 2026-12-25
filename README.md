# Mini Database (mini-db)

English | [中文](README.zh-CN.md)

A small relational database written from scratch in Java: about 3,000 lines and no third-party libraries. I wrote it to understand a few questions:

- Why can a database find one row so fast? (B+ tree)
- Why is no data lost, or left half-written, when the power suddenly goes out? (write-ahead log, checkpoints)
- Why does nothing get mixed up when many people read and write at once? (locks, deadlock detection, multiple versions)

```
$ java -jar target/mini-db.jar mydata
mini-db> CREATE TABLE person (id INT PRIMARY KEY, name TEXT, age INT);
建好了表 person（48.0 毫秒）
mini-db> .fill person 50000
写入了 50000 行（193 毫秒）
mini-db> EXPLAIN SELECT * FROM person WHERE id = 40000;
主键查找：从树根走到叶子，读 3 页（5.6 毫秒）
mini-db> .tree person
第 1 层（1 页）： [21204]
第 2 层（2 页）： [125, 249, …, 21080（170 个键）] [21328, 21452, …, 49964（232 个键）]
第 3 层（404 页）： [1…124 共 124 行] [125…248 共 124 行] [249…372 共 124 行] ……
```

The program prints its messages in Chinese. In the session above: the table was created (48.0 ms); 50,000 rows were inserted (193 ms); `EXPLAIN` shows a primary key lookup that walks from the root to a leaf and reads 3 pages (5.6 ms); and `.tree` prints the three levels of the B+ tree (层 = level, 页 = page, 键 = key, 行 = row).

## Results

**Is it correct?**

| How it was checked | Result |
|---|---|
| Random power cuts: 300 fake machines, each cut 12 times, 131,697 transactions committed in total, with power also cut during recovery. Another 50 machines written by 4 threads at once, each cut 9 times | No transaction reported as "committed" was lost. Those not reported as committed are either fully there or not there at all |
| Start a real second process that transfers money, and kill it with `kill -9` 5 times | The total amount of money stays the same, and everything reported as successful is there |
| 6,012 randomly generated SQL statements, compared one by one with SQLite | All answers are the same |
| 8 threads making random transfers while others keep reading the total, at three isolation levels | The total never changes |
| Break the code on purpose in 48 places and see whether the tests notice (`scripts/break_it.py`) | 46 noticed (of the other 2, one change behaves the same and one is a very rare timing coincidence) |

**Is it fast?** (A cloud computer with 2 CPUs. Numbers differ on other machines, so look at the ratios.)

| | |
|---|---|
| One million rows, find one by primary key | 0.003 ms (a full table scan takes 189 ms) |
| 32 threads committing at once | 45,850 transactions per second (8,971 when committing one by one) |
| The same, with 2 ms extra per sync, closer to an ordinary disk | 6,733 per second (426 when committing one by one) |
| Can others still write while someone runs a 1-second report? | Multiple versions: 8,310 writes per second. Table lock: 1 per second |
| Recover a 23 MB log (200,000 row changes) | 0.23 s |

![Three ways of group commit](docs/images/group_commit.png)

*Commits per second by number of threads. Blue: group commit now (a leader finishes the whole group). Grey: one by one. Orange: my first version. Chart labels are in Chinese.*

Orange is my first version. It got slower with more threads, because each finished transaction woke everyone who was waiting, and they all woke up, found it was not their turn yet, and went back to sleep. Now one "leader" finishes the work for the whole group and wakes them only once: with 32 threads it went from 4,552 to 45,850.

## How to use

You need JDK 21 and Maven.

```bash
mvn package                              # compile and run 99 tests, about half a minute
java -jar target/mini-db.jar mydata      # mydata is the data folder; it is created if missing
```

Type `.help` to see all commands. Supported SQL:

```sql
CREATE TABLE t (id INT PRIMARY KEY, name TEXT, age INT)
INSERT INTO t VALUES (1, 'a', 20), (2, 'b', NULL)
SELECT * | column | COUNT(*) | SUM(column) FROM t WHERE condition AND condition ORDER BY column DESC LIMIT 10 FOR UPDATE
UPDATE t SET age = age + 1 WHERE id BETWEEN 1 AND 5
DELETE FROM t WHERE name = 'a'
BEGIN [READ COMMITTED | REPEATABLE READ | SERIALIZABLE], COMMIT, ROLLBACK
EXPLAIN SELECT …
```

## How it works

```mermaid
flowchart TD
  S[Session: runs SQL] --> T[Transaction: one transaction<br>keeps its changes to itself first]
  T --> L[LockManager<br>table locks, row locks, deadlock detection]
  T --> D[Database<br>commit, recovery, checkpoint]
  D --> W[Wal<br>write-ahead log]
  D --> V[VersionStore<br>old versions]
  D --> B[BTree<br>B+ tree]
  B --> P[Pager<br>4 KB pages, cache, double write]
  W --> F1[(wal.log)]
  P --> F2[(data.db)]
  P --> F3[(journal.db)]
```

Committing a transaction:

1. Take a number, write the changes to the log, and queue.
2. One in the queue is chosen as leader and syncs the log once for everyone. **After this step, a power cut cannot lose the changes.**
3. The leader applies the whole group's changes to the B+ tree in number order. Old values are kept for those still reading.
4. Each transaction releases its locks and tells the user it succeeded.

| Problem | Approach | Why |
|---|---|---|
| Finding a row | B+ tree, with one node per page (4 KB) | A page holds more than three hundred keys, so a million rows need only 3 levels and 3 page reads. A binary tree would need 20 |
| Power cut | Write the log first, then change the data. The data file changes only at a checkpoint | The log is only appended to, which is fast. The data file is always the complete state of the last checkpoint, so recovery only has to replay, never undo |
| Power cut in the middle of a checkpoint | Write all pages completely to another file first (double write), then to the data file | A half-written page cannot be repaired from the log. MySQL does the same |
| The disk writes wrong data | Every page and every log record has a checksum | Better to report an error than to return wrong data |
| Readers and writers waiting for each other | Multiple versions: keep the old value on change, and each transaction sees a "snapshot" from when it began | Readers do not wait for writers, and writers do not wait for readers |
| Two people change the same row | A row lock, held until the transaction ends | Simple, and nobody reads a half-changed value |
| Everyone waits for each other | Before waiting, follow "who is waiting for whom" and look for a cycle. If there is one, the youngest transaction fails and retries automatically | It is found at once, with no timeout to wait for |
| A sync fails | Stop the whole database and ask the user to open it again | The operating system may already have thrown the data away, yet a second sync would report success (PostgreSQL found this problem in 2018) |

Three isolation levels, and every cell below has a test:

| Possible problem | Read committed | Repeatable read | Serializable |
|---|---|---|---|
| Seeing another transaction's uncommitted changes | No | No | No |
| Reading the same row twice gives different results | Yes | No | No |
| Two people each add 1, but the result goes up by only 1 | Yes, `FOR UPDATE` avoids it | No, the later one fails and retries | No |
| Counting rows twice, and a new row appears in between | Yes | No | No |
| Two doctors each see "someone else is still on duty" and both take leave | Yes | Yes | No |

## Bugs found by testing

- **A commit succeeded but the user was told it failed.** A commit sometimes also runs a checkpoint. When the checkpoint failed, the error came out of "commit", so the user would think it had failed, do it again, and get it twice. The random power cut test found this.
- **With many threads, group commit got slower.** This is the chart above; the speed test found it.
- **The fake disk was too well behaved.** At first it only simulated "the last part was not fully written", and removing one checksum check made no test fail. A real disk can miss a piece in the middle. Only after making the fake disk nastier could the tests find it.
- **The tests did not keep up with the code.** After rewriting group commit, I ran the "break it on purpose" check again and two breaks went unnoticed: in the power cut test with several threads committing, almost every sync had only one transaction, and no writing continued after a cut. After fixing the test (a slower sync, 9 cuts per machine, sometimes cutting right after startup), they are noticed.

## Limitations

- Only the primary key has an index; other columns need a full table scan. There is no JOIN, GROUP BY or OR.
- Everyone waits during a checkpoint (about 0.12 s for 7,028 pages). Real databases write slowly while they keep working.
- All uncommitted changes stay in memory, so one transaction cannot be very large.
- A serializable scan locks the whole table. Locking only a range would be better.
- Only one program can open the database at a time, and there is no network server.
- Power cuts are simulated with a fake disk; the plug was never really pulled. It has not been tried on Windows.

## Run it all yourself

```bash
mvn test                                 # or sh run_tests.sh (without Maven; needs the JUnit 5 jar)
python3 scripts/break_it.py              # break the code in 48 places and see if the tests notice, about 15 minutes
javac -d target/bench src/main/java/minidb/*.java src/bench/java/minidb/*.java
java -cp target/bench minidb.Benchmark /tmp/mini-db-bench > results/benchmark.json
```

The speed test takes more than two minutes, and the folder `/tmp/mini-db-bench` must be empty.

## Files

```
src/main/java/minidb/
  Node.java          how a page turns into bytes
  BTree.java         B+ tree: search, insert, delete, split, merge
  Pager.java         cache, page allocation, checkpoint and double write
  Wal.java           write-ahead log
  LockManager.java   locks and deadlock detection
  VersionStore.java  old versions
  Transaction.java   transactions and the three isolation levels
  Database.java      puts the above together: commit, recovery
  Sql.java           turns a SQL statement into a structure the program can run
  Session.java       runs SQL
  Shell.java         command line
src/test/            99 tests (CrashDisk.java is the fake disk that loses power)
src/bench/           speed tests
scripts/             make questions with SQLite, draw charts, break the code to check the tests
```

## Credits

- The idea comes from [viviannnl/db-visualizer](https://github.com/viviannnl/db-visualizer) (drawing the inside of a database). I wrote my own code and used none of theirs.
- Public designs I referred to: SQLite (pages, log file), MySQL InnoDB (double write, group commit, clustered index), PostgreSQL (snapshots, first updater wins).

License: MIT
