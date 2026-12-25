package minidb;

import java.nio.ByteBuffer;
import java.util.function.Consumer;
import java.util.zip.CRC32;

/**
 * 预写日志（Write-Ahead Log）：先把“要改什么”写进日志并且 sync，才告诉用户“提交成功”。
 *
 * <p>日志只在文件末尾追加，比到处改数据文件快得多。停电以后，把日志重放一遍就能恢复。
 *
 * <p>一个事务正好是一条记录：长度、校验码、内容。写到一半停电的记录，校验码对不上，直接丢掉，
 * 所以一个事务要么全部恢复，要么完全没有。
 *
 * <p>这个类自己不管并发，由 {@link Database} 保证：同时只有一个人 append，同时只有一个人 sync。
 * 一个人 sync 的时候，别人可以继续 append。
 */
final class Wal {
    private static final int HEADER = 8;                        // 长度 4 字节 + 校验码 4 字节

    private final Disk disk;
    private volatile long written;                              // 写到了哪里
    private volatile RuntimeException broken;                   // 写或者 sync 失败过一次，就不能再相信这个文件
    private volatile long syncs;

    Wal(Disk disk) {
        this.disk = disk;
    }

    /** 从头读日志，每条完整的记录交给 each。遇到不完整的就停下，并且把后面的都删掉。 */
    void replay(Consumer<byte[]> each) {
        long position = 0;
        byte[] header = new byte[HEADER];
        while (disk.read(position, header) == HEADER) {
            ByteBuffer in = ByteBuffer.wrap(header);
            int length = in.getInt();
            int crc = in.getInt();
            if (length <= 0 || position + HEADER + length > disk.size()) {
                break;
            }
            byte[] body = new byte[length];
            disk.read(position + HEADER, body);
            if (crc != crc(body)) {
                break;
            }
            each.accept(body);
            position += HEADER + length;
        }
        if (position < disk.size()) {
            disk.truncate(position);
            disk.sync();
        }
        written = position;
    }

    /** 追加一条记录。这时还没有保证写到硬盘上，要再调用 {@link #sync}。 */
    void append(byte[] body) {
        requireHealthy();
        ByteBuffer out = ByteBuffer.allocate(HEADER + body.length);
        out.putInt(body.length).putInt(crc(body)).put(body);
        try {
            disk.write(written, out.array());
        } catch (RuntimeException e) {
            broken = e;
            throw e;
        }
        written += out.capacity();
    }

    /** 到现在为止 append 的内容，全部真正写到硬盘上才返回。 */
    void sync() {
        requireHealthy();
        try {
            disk.sync();
            syncs++;
        } catch (RuntimeException e) {
            // 不能再试一次：操作系统可能已经把那些数据扔掉了，再 sync 一次却说成功
            broken = e;
            throw e;
        }
    }

    long size() {
        return written;
    }

    long syncs() {
        return syncs;
    }

    /** 检查点做完以后，旧的日志不需要了。 */
    void clear() {
        disk.truncate(0);
        disk.sync();
        written = 0;
    }

    private void requireHealthy() {
        if (broken != null) {
            throw new DbException("日志写入失败过，不能再写了。原因：" + broken);
        }
    }

    private static int crc(byte[] body) {
        CRC32 crc = new CRC32();
        crc.update(body, 0, body.length);
        return (int) crc.getValue();
    }
}
