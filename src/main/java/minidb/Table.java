package minidb;

import java.nio.BufferOverflowException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/** 一张表的定义，和“一行数据 ↔ 字节”的互相转换。 */
record Table(int id, String name, List<Column> columns, int root) {

    enum Type { INT, TEXT }

    record Column(String name, Type type) {}

    /** 主键永远是第一列，类型是 INT。它就是 B+ 树里的键，所以整行数据直接放在主键的树里（聚簇索引）。 */
    static final int PRIMARY_KEY = 0;

    int column(String wanted) {
        for (int i = 0; i < columns.size(); i++) {
            if (columns.get(i).name.equalsIgnoreCase(wanted)) {
                return i;
            }
        }
        throw new DbException("表 " + name + " 没有这一列：" + wanted);
    }

    // ------------------------------------------------------------ 一行数据

    /** 每个值前面有一个字节：0 空值，1 整数，2 文字。主键不用存，它就是键。 */
    byte[] encodeRow(Object[] row) {
        int size = 0;
        byte[][] texts = new byte[row.length][];
        for (int i = 1; i < row.length; i++) {
            if (row[i] instanceof String s) {
                texts[i] = s.getBytes(StandardCharsets.UTF_8);
                size += 1 + 4 + texts[i].length;
            } else {
                size += row[i] == null ? 1 : 9;
            }
        }
        ByteBuffer out = ByteBuffer.allocate(size);
        for (int i = 1; i < row.length; i++) {
            if (row[i] == null) {
                out.put((byte) 0);
            } else if (row[i] instanceof Long n) {
                out.put((byte) 1).putLong(n);
            } else {
                out.put((byte) 2).putInt(texts[i].length).put(texts[i]);
            }
        }
        return out.array();
    }

    Object[] decodeRow(long key, byte[] bytes) {
        ByteBuffer in = ByteBuffer.wrap(bytes);
        Object[] row = new Object[columns.size()];
        row[PRIMARY_KEY] = key;
        for (int i = 1; i < row.length; i++) {
            row[i] = switch (in.get()) {
                case 0 -> null;
                case 1 -> in.getLong();
                case 2 -> readText(in);
                default -> throw new DbException("表 " + name + " 里有不认识的数据");
            };
        }
        return row;
    }

    // ------------------------------------------------------------ 表的定义

    byte[] encode() {
        ByteBuffer out = ByteBuffer.allocate(Node.MAX_VALUE);
        try {
            out.putInt(root);
            writeText(out, name);
            out.putInt(columns.size());
            for (Column c : columns) {
                writeText(out, c.name);
                out.put((byte) c.type.ordinal());
            }
        } catch (BufferOverflowException e) {
            throw new DbException("列太多，或者名字太长了");
        }
        byte[] bytes = new byte[out.position()];
        out.flip().get(bytes);
        return bytes;
    }

    static Table decode(int id, byte[] bytes) {
        ByteBuffer in = ByteBuffer.wrap(bytes);
        int root = in.getInt();
        String name = readText(in);
        int count = in.getInt();
        List<Column> columns = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            columns.add(new Column(readText(in), Type.values()[in.get()]));
        }
        return new Table(id, name, List.copyOf(columns), root);
    }

    private static void writeText(ByteBuffer out, String text) {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        out.putInt(bytes.length).put(bytes);
    }

    private static String readText(ByteBuffer in) {
        byte[] bytes = new byte[in.getInt()];
        in.get(bytes);
        return new String(bytes, StandardCharsets.UTF_8);
    }
}
