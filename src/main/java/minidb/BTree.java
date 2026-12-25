package minidb;

import java.util.ArrayList;
import java.util.List;

/**
 * B+ 树：按键排好序的一棵矮胖的树。100 万行大约只有 3 到 4 层，所以找一行只要读 3 到 4 页。
 *
 * <p>根的页号永远不变：根满了，就把内容搬到两个新的孩子里，根自己变高一层。
 * 这样别的地方只要记住一个页号。
 *
 * <p>这个类自己不加锁，由 {@link Database} 保证：可以很多人同时读，只能一个人改。
 */
final class BTree {
    private static final int TOO_SMALL = Node.CAPACITY / 4;     // 少于四分之一满，就找旁边的合并

    private final Pager pager;
    final int root;

    BTree(Pager pager, int root) {
        this.pager = pager;
        this.root = root;
    }

    static BTree create(Pager pager) {
        return new BTree(pager, pager.allocate(true).id);
    }

    // ------------------------------------------------------------ 查

    byte[] get(long key) {
        Node leaf = findLeaf(key);
        int i = leaf.find(key);
        return i >= 0 ? leaf.values.get(i) : null;
    }

    private Node findLeaf(long key) {
        Node node = pager.read(root);
        while (!node.leaf) {
            node = pager.read(node.children.get(node.childIndex(key)));
        }
        return node;
    }

    /** 一行数据。 */
    record Entry(long key, byte[] value) {}

    /** 从 from 开始（包含），按顺序最多取 limit 行，键不超过 to（包含）。 */
    List<Entry> scan(long from, long to, int limit) {
        List<Entry> out = new ArrayList<>();
        Node leaf = findLeaf(from);
        int i = leaf.find(from);
        i = i >= 0 ? i : -(i + 1);
        while (out.size() < limit) {
            if (i >= leaf.keys.size()) {
                if (leaf.next == 0) {
                    break;
                }
                leaf = pager.read(leaf.next);                   // 叶子之间有指针，不用回到上面
                i = 0;
                continue;
            }
            long key = leaf.keys.get(i);
            if (key > to) {
                break;
            }
            out.add(new Entry(key, leaf.values.get(i)));
            i++;
        }
        return out;
    }

    // ------------------------------------------------------------ 增、改

    /** 写入一行，返回旧的值（没有就是 null）。 */
    byte[] put(long key, byte[] value) {
        if (value.length > Node.MAX_VALUE) {
            throw new DbException("一行太长了：" + value.length + " 字节，最多 " + Node.MAX_VALUE);
        }
        byte[][] old = new byte[1][];
        Node top = pager.read(root);
        Split split = insert(top, key, value, old);
        if (split != null) {
            growRoot(top, split);
        }
        return old[0];
    }

    /** 节点分成两半以后，要告诉上一层：多了一个右边的节点，它最小的键是多少。 */
    private record Split(long key, int right) {}

    private Split insert(Node node, long key, byte[] value, byte[][] old) {
        if (node.leaf) {
            pager.markDirty(node);
            int i = node.find(key);
            if (i >= 0) {
                old[0] = node.values.set(i, value);
            } else {
                node.keys.add(-(i + 1), key);
                node.values.add(-(i + 1), value);
            }
            return node.size() > Node.CAPACITY ? splitLeaf(node, key) : null;
        }
        int c = node.childIndex(key);
        Split split = insert(pager.read(node.children.get(c)), key, value, old);
        if (split == null) {
            return null;
        }
        pager.markDirty(node);
        node.keys.add(c, split.key);
        node.children.add(c + 1, split.right);
        return node.size() > Node.CAPACITY ? splitInner(node) : null;
    }

    private Split splitLeaf(Node left, long inserted) {
        Node right = pager.allocate(true);
        int cut;
        if (left.next == 0 && left.keys.get(left.keys.size() - 1) == inserted) {
            cut = left.keys.size() - 1;                         // 编号一直变大时，左边保持装满，省一半空间
        } else {
            int bytes = 0;
            cut = 0;
            while (bytes < left.size() / 2) {                   // 按字节数分成两半，不是按行数，因为每行长短不同
                bytes += Node.entrySize(left.values.get(cut++));
            }
            cut = Math.min(cut, left.keys.size() - 1);
        }
        moveTail(left.keys, right.keys, cut);
        moveTail(left.values, right.values, cut);
        right.next = left.next;
        left.next = right.id;
        return new Split(right.keys.get(0), right.id);
    }

    private Split splitInner(Node left) {
        Node right = pager.allocate(false);
        int middle = left.keys.size() / 2;
        long up = left.keys.get(middle);                        // 中间的键移到上一层，两边都不留
        moveTail(left.keys, right.keys, middle + 1);
        moveTail(left.children, right.children, middle + 1);
        left.keys.remove(middle);
        return new Split(up, right.id);
    }

    private static <T> void moveTail(List<T> from, List<T> to, int start) {
        List<T> tail = from.subList(start, from.size());
        to.addAll(tail);
        tail.clear();
    }

    /** 根分成两半：左半边搬到新的页，根变成它们的上一层。 */
    private void growRoot(Node top, Split split) {
        Node left = pager.allocate(top.leaf);
        left.keys = top.keys;
        left.values = top.values;
        left.children = top.children;
        left.next = top.next;
        top.leaf = false;
        top.next = 0;
        top.keys = new ArrayList<>(List.of(split.key));
        top.values = new ArrayList<>();
        top.children = new ArrayList<>(List.of(left.id, split.right));
    }

    // ------------------------------------------------------------ 删

    /** 删除一行，返回它的值（没有就是 null）。 */
    byte[] delete(long key) {
        Node top = pager.read(root);
        byte[] old = remove(top, key);
        if (!top.leaf && top.children.size() == 1) {
            shrinkRoot(top);
        }
        return old;
    }

    private byte[] remove(Node node, long key) {
        if (node.leaf) {
            int i = node.find(key);
            if (i < 0) {
                return null;
            }
            pager.markDirty(node);
            node.keys.remove(i);
            return node.values.remove(i);
        }
        int c = node.childIndex(key);
        Node child = pager.read(node.children.get(c));
        byte[] old = remove(child, key);
        if (old != null && child.size() < TOO_SMALL) {
            fixSmallChild(node, c);
        }
        return old;
    }

    /** 第 c 个孩子太空了：能和旁边的放进一页就合并，放不下就匀一些过来。 */
    private void fixSmallChild(Node parent, int c) {
        int l = c > 0 ? c - 1 : c;                              // 左右两个孩子里，左边那个的位置
        if (l + 1 >= parent.children.size()) {
            return;
        }
        Node left = pager.read(parent.children.get(l));
        Node right = pager.read(parent.children.get(l + 1));
        pager.markDirty(parent);
        pager.markDirty(left);
        pager.markDirty(right);

        // 先都倒进左边
        if (!left.leaf) {
            left.keys.add(parent.keys.get(l));                  // 内部节点合并时，上一层的分界键要拿下来
        }
        left.keys.addAll(right.keys);
        left.values.addAll(right.values);
        left.children.addAll(right.children);
        right.keys.clear();
        right.values.clear();
        right.children.clear();

        if (left.size() <= Node.CAPACITY) {
            left.next = left.leaf ? right.next : 0;
            parent.keys.remove(l);
            parent.children.remove(l + 1);
            pager.free(right);
        } else if (left.leaf) {                                 // 一页放不下，再平均分成两半
            int bytes = 0;
            int cut = 0;
            while (bytes < left.size() / 2) {
                bytes += Node.entrySize(left.values.get(cut++));
            }
            moveTail(left.keys, right.keys, cut);
            moveTail(left.values, right.values, cut);
            parent.keys.set(l, right.keys.get(0));
        } else {
            int middle = left.keys.size() / 2;
            parent.keys.set(l, left.keys.get(middle));
            moveTail(left.keys, right.keys, middle + 1);
            moveTail(left.children, right.children, middle + 1);
            left.keys.remove(middle);
        }
    }

    /** 根只剩一个孩子：把孩子的内容搬上来，树变矮一层。 */
    private void shrinkRoot(Node top) {
        Node child = pager.read(top.children.get(0));
        pager.markDirty(top);
        top.leaf = child.leaf;
        top.next = child.next;
        top.keys = child.keys;
        top.values = child.values;
        top.children = child.children;
        pager.free(child);
    }

    // ------------------------------------------------------------ 检查和展示

    int height() {
        int h = 1;
        for (Node n = pager.read(root); !n.leaf; n = pager.read(n.children.get(0))) {
            h++;
        }
        return h;
    }

    /** 检查整棵树：顺序、分界、每个叶子一样深、叶子链表不断。测试用。返回一共几行。 */
    long check() {
        List<Integer> leaves = new ArrayList<>();
        long rows = check(pager.read(root), Long.MIN_VALUE, Long.MAX_VALUE, 1, height(), leaves);
        for (int i = 0; i < leaves.size(); i++) {
            int next = pager.read(leaves.get(i)).next;
            require(next == (i + 1 < leaves.size() ? leaves.get(i + 1) : 0), "叶子链表断了");
        }
        return rows;
    }

    private long check(Node node, long low, long high, int depth, int height, List<Integer> leaves) {
        require(!node.free, "树里有空闲页");
        require(node.size() <= Node.CAPACITY, "一页装太多了");
        for (int i = 0; i < node.keys.size(); i++) {
            long key = node.keys.get(i);
            require(key >= low && key <= high, "键跑到别的节点里了");
            require(i == 0 || node.keys.get(i - 1) < key, "键没有排好序");
        }
        if (node.leaf) {
            require(depth == height, "叶子不在同一层");
            require(node.keys.size() == node.values.size(), "键和值数量不一样");
            leaves.add(node.id);
            return node.keys.size();
        }
        require(node.children.size() == node.keys.size() + 1, "孩子数量不对");
        long rows = 0;
        for (int i = 0; i < node.children.size(); i++) {
            long from = i == 0 ? low : node.keys.get(i - 1);
            long to = i == node.keys.size() ? high : node.keys.get(i) - 1;
            rows += check(pager.read(node.children.get(i)), from, to, depth + 1, height, leaves);
        }
        return rows;
    }

    private static void require(boolean ok, String message) {
        if (!ok) {
            throw new IllegalStateException("B+ 树坏了：" + message);
        }
    }

    /** 画出这棵树，每层一行。命令行里的 .tree 用它。 */
    String draw() {
        StringBuilder out = new StringBuilder();
        List<Integer> level = List.of(root);
        for (int depth = 1; !level.isEmpty(); depth++) {
            List<Integer> below = new ArrayList<>();
            out.append("第 ").append(depth).append(" 层（").append(level.size()).append(" 页）：");
            for (int i = 0; i < level.size(); i++) {
                Node n = pager.read(level.get(i));
                below.addAll(n.children);
                if (i < 8) {
                    out.append(" [").append(n.leaf
                            ? n.keys.isEmpty() ? "空" : n.keys.get(0) + "…" + n.keys.get(n.keys.size() - 1) + " 共 " + n.keys.size() + " 行"
                            : shorten(n.keys)).append("]");
                }
            }
            out.append(level.size() > 8 ? " ……\n" : "\n");
            level = below;
        }
        return out.toString();
    }

    private static String shorten(List<Long> keys) {
        return keys.size() <= 6 ? keys.toString().replaceAll("[\\[\\]]", "")
                : keys.get(0) + ", " + keys.get(1) + ", …, " + keys.get(keys.size() - 1) + "（" + keys.size() + " 个键）";
    }
}
