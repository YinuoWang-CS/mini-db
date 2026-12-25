package minidb;

import java.nio.ByteBuffer;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeMap;
import java.util.zip.CRC32;

/**
 * 管理硬盘上的页：缓存、分配、回收，还有“检查点”。
 *
 * <p>规则很简单：改过的页先只留在内存里，数据文件不动。做检查点时，才一次全部写进去。
 * 所以数据文件永远是“上一次检查点”的完整样子，之后的修改都在预写日志（{@link Wal}）里。
 *
 * <p>检查点写到一半停电怎么办？分两步写（MySQL 里叫 double write）：
 * <ol>
 *   <li>先把所有要改的页完整地写到另一个文件 journal，sync
 *   <li>再写到数据文件，sync，最后清空 journal
 * </ol>
 * 第一步停电：journal 不完整，数据文件没动过，还是旧的样子。第二步停电：重新打开时，用 journal 再写一遍。
 */
final class Pager {
    private static final long MAGIC = 0x4D494E4944420001L;      // 文件开头的记号，写着 MINIDB
    private static final int META_SIZE = 4 + 8 + 4 + 4 + 8;

    private final Disk data;
    private final Disk journal;
    private final int capacity;                                 // 最多缓存几个没改过的页
    private final Map<Integer, Node> dirty = new HashMap<>();   // 改过、还没写回硬盘的页
    private final LinkedHashMap<Integer, Node> clean;           // 没改过的页，最久没用的排在最前面

    private int pageCount = 1;                                  // 第 0 页是文件头
    private int freeHead;                                       // 空闲页链表的第一页，0 表示没有
    private long checkpointLsn;                                 // 数据文件里已经包含到哪一条日志
    long hits;
    long misses;

    Pager(Disk data, Disk journal, int capacity) {
        this.data = data;
        this.journal = journal;
        this.capacity = capacity;
        // accessOrder = true：每次用到一页，就把它移到最后。删最前面的，就是“最久没用的先走”（LRU）
        this.clean = new LinkedHashMap<>(64, 0.75f, true) {
            private static final long serialVersionUID = 1L;

            @Override
            protected boolean removeEldestEntry(Map.Entry<Integer, Node> eldest) {
                return size() > Pager.this.capacity;
            }
        };
        finishInterruptedCheckpoint();
        readMeta();
    }

    long checkpointLsn() {
        return checkpointLsn;
    }

    int pageCount() {
        return pageCount;
    }

    synchronized int dirtyPages() {
        return dirty.size();
    }

    boolean isNew() {
        return pageCount == 1;
    }

    // ------------------------------------------------------------ 读和改

    synchronized Node read(int id) {
        Node node = dirty.get(id);
        if (node == null) {
            node = clean.get(id);
        }
        if (node != null) {
            hits++;
            return node;
        }
        misses++;
        if (id <= 0 || id >= pageCount) {
            throw new DbException("没有第 " + id + " 页");
        }
        byte[] page = new byte[Node.PAGE_SIZE];
        data.read((long) id * Node.PAGE_SIZE, page);
        node = Node.decode(id, page);
        clean.put(id, node);
        return node;
    }

    /** 说明这一页改过了，下次检查点要写回去。改之前就要调用。 */
    synchronized void markDirty(Node node) {
        if (dirty.put(node.id, node) == null) {
            clean.remove(node.id);
        }
    }

    synchronized Node allocate(boolean leaf) {
        int id;
        if (freeHead != 0) {
            id = freeHead;
            freeHead = read(id).next;
            clean.remove(id);
        } else {
            id = pageCount++;
        }
        Node node = new Node(id, leaf);
        dirty.put(id, node);
        return node;
    }

    synchronized void free(Node node) {
        Node empty = new Node(node.id, false);
        empty.free = true;
        empty.next = freeHead;
        freeHead = node.id;
        clean.remove(node.id);
        dirty.put(node.id, empty);
    }

    // ------------------------------------------------------------ 检查点

    /** 把改过的页全部写进数据文件。lsn 是这些修改对应的最后一条日志。 */
    synchronized void checkpoint(long lsn) {
        checkpointLsn = lsn;
        TreeMap<Integer, byte[]> pages = new TreeMap<>();       // 按页号排序，顺序写更快
        for (Node node : dirty.values()) {
            pages.put(node.id, node.encode());
        }
        pages.put(0, encodeMeta());

        ByteBuffer out = ByteBuffer.allocate(16 + pages.size() * (4 + Node.PAGE_SIZE) + 4);
        out.putLong(MAGIC).putInt(pages.size()).putInt(0);
        pages.forEach((id, page) -> out.putInt(id).put(page));
        out.putInt(crc(out.array(), out.position()));
        journal.write(0, out.array());
        journal.sync();                                         // 从这里开始，停电也能补完

        pages.forEach((id, page) -> data.write((long) id * Node.PAGE_SIZE, page));
        data.sync();
        journal.truncate(0);
        journal.sync();

        dirty.values().forEach(node -> clean.put(node.id, node));
        dirty.clear();
    }

    /** 打开数据库时：上次检查点如果停在第二步，就用 journal 再写一遍。写两遍和写一遍，结果一样。 */
    private void finishInterruptedCheckpoint() {
        long size = journal.size();
        if (size < 20) {
            return;
        }
        byte[] bytes = new byte[(int) size];
        journal.read(0, bytes);
        ByteBuffer in = ByteBuffer.wrap(bytes);
        long magic = in.getLong();
        int count = in.getInt();
        in.getInt();
        long expected = 16L + (long) count * (4 + Node.PAGE_SIZE) + 4;
        boolean complete = magic == MAGIC && count > 0 && expected <= size
                && ByteBuffer.wrap(bytes, (int) expected - 4, 4).getInt() == crc(bytes, (int) expected - 4);
        if (complete) {
            for (int i = 0; i < count; i++) {
                int id = in.getInt();
                byte[] page = new byte[Node.PAGE_SIZE];
                in.get(page);
                data.write((long) id * Node.PAGE_SIZE, page);
            }
            data.sync();
        }                                                       // 不完整：说明停在第一步，数据文件还没动过，不用管
        journal.truncate(0);
        journal.sync();
    }

    private byte[] encodeMeta() {
        byte[] page = new byte[Node.PAGE_SIZE];
        ByteBuffer.wrap(page, 4, META_SIZE).putLong(MAGIC).putInt(pageCount).putInt(freeHead).putLong(checkpointLsn);
        ByteBuffer.wrap(page).putInt(Node.checksum(page));
        return page;
    }

    private void readMeta() {
        if (data.size() == 0) {
            return;                                             // 新的数据库
        }
        byte[] page = new byte[Node.PAGE_SIZE];
        data.read(0, page);
        ByteBuffer in = ByteBuffer.wrap(page);
        if (in.getInt() != Node.checksum(page) || in.getLong() != MAGIC) {
            throw new DbException("这不是 mini-db 的数据文件，或者文件头坏了");
        }
        pageCount = in.getInt();
        freeHead = in.getInt();
        checkpointLsn = in.getLong();
    }

    private static int crc(byte[] bytes, int length) {
        CRC32 crc = new CRC32();
        crc.update(bytes, 0, length);
        return (int) crc.getValue();
    }
}
