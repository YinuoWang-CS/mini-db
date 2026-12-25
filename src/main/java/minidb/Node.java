package minidb;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.CRC32;

/**
 * B+ 树的一个节点，正好放进硬盘上的一页（4096 字节）。
 *
 * <pre>
 * 叶子：   键1 值1 | 键2 值2 | ……            next 指向右边的叶子，范围查询可以一路往右走
 * 内部节点：孩子0 | 键1 孩子1 | 键2 孩子2 | …… 键1 是孩子1 里最小的键
 * </pre>
 */
final class Node {
    static final int PAGE_SIZE = 4096;
    private static final int HEADER = 4 + 1 + 2 + 4;            // 校验码、类型、数量、next
    static final int CAPACITY = PAGE_SIZE - HEADER;
    static final int MAX_VALUE = 1000;                          // 一页至少能放下 4 行，树才不会退化
    private static final byte LEAF = 1;
    private static final byte INNER = 2;
    private static final byte FREE = 3;

    final int id;
    boolean leaf;
    boolean free;                                               // 不用的页，串成一条链表，以后重复使用
    int next;                                                   // 0 表示没有（第 0 页是文件头，不会是叶子）
    List<Long> keys = new ArrayList<>();
    List<byte[]> values = new ArrayList<>();                    // 只有叶子有
    List<Integer> children = new ArrayList<>();                 // 只有内部节点有，比键多一个

    Node(int id, boolean leaf) {
        this.id = id;
        this.leaf = leaf;
    }

    /** 写到硬盘上要几个字节（不算页头）。 */
    int size() {
        if (!leaf) {
            return 4 + keys.size() * 12;
        }
        int total = 0;
        for (byte[] value : values) {
            total += entrySize(value);
        }
        return total;
    }

    static int entrySize(byte[] value) {
        return 8 + 2 + value.length;
    }

    /** 二分查找。找到返回位置；没找到返回 -(应该插入的位置) - 1，和 Java 自带的规则一样。 */
    int find(long key) {
        int low = 0;
        int high = keys.size() - 1;
        while (low <= high) {
            int middle = (low + high) >>> 1;
            long k = keys.get(middle);
            if (k < key) {
                low = middle + 1;
            } else if (k > key) {
                high = middle - 1;
            } else {
                return middle;
            }
        }
        return -(low + 1);
    }

    /** 内部节点：这个键应该去第几个孩子那里找。 */
    int childIndex(long key) {
        int i = find(key);
        return i >= 0 ? i + 1 : -(i + 1);
    }

    byte[] encode() {
        ByteBuffer out = ByteBuffer.allocate(PAGE_SIZE);
        out.position(4);
        out.put(free ? FREE : leaf ? LEAF : INNER).putShort((short) keys.size()).putInt(next);
        if (leaf) {
            for (int i = 0; i < keys.size(); i++) {
                byte[] value = values.get(i);
                out.putLong(keys.get(i)).putShort((short) value.length).put(value);
            }
        } else if (!free) {
            out.putInt(children.get(0));
            for (int i = 0; i < keys.size(); i++) {
                out.putLong(keys.get(i)).putInt(children.get(i + 1));
            }
        }
        byte[] page = out.array();
        ByteBuffer.wrap(page).putInt(checksum(page));
        return page;
    }

    static Node decode(int id, byte[] page) {
        ByteBuffer in = ByteBuffer.wrap(page);
        if (in.getInt() != checksum(page)) {
            throw new DbException("第 " + id + " 页坏了：校验码不对");     // 宁可报错，也不返回错的数据
        }
        byte type = in.get();
        int count = in.getShort();
        Node node = new Node(id, type == LEAF);
        node.free = type == FREE;
        node.next = in.getInt();
        if (node.leaf) {
            for (int i = 0; i < count; i++) {
                node.keys.add(in.getLong());
                byte[] value = new byte[in.getShort()];
                in.get(value);
                node.values.add(value);
            }
        } else if (!node.free) {
            node.children.add(in.getInt());
            for (int i = 0; i < count; i++) {
                node.keys.add(in.getLong());
                node.children.add(in.getInt());
            }
        }
        return node;
    }

    /** 整页内容的校验码（跳过最前面放校验码的 4 个字节）。 */
    static int checksum(byte[] page) {
        CRC32 crc = new CRC32();
        crc.update(page, 4, page.length - 4);
        return (int) crc.getValue();
    }
}
