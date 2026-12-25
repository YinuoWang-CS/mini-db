package minidb;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/**
 * 一个可以读写任意位置的文件。
 *
 * <p>为什么要抽出一个接口：测试的时候，可以换成一块“随时会停电的假硬盘”，
 * 检查停电以后数据对不对。
 */
interface Disk extends AutoCloseable {

    /** 从 position 开始读，读满 out 或读到文件末尾。返回读到了几个字节。 */
    int read(long position, byte[] out);

    /** 从 position 开始写。注意：返回以后，数据可能还在操作系统的缓存里。 */
    void write(long position, byte[] data);

    /** 真正写到硬盘上才返回（操作系统里叫 fsync）。停电以后，只有 sync 过的数据才保证还在。 */
    void sync();

    long size();

    void truncate(long size);

    @Override
    void close();

    /** 真正的文件。 */
    static Disk open(Path path) {
        try {
            FileChannel channel = FileChannel.open(path, StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE);
            FileLock lock;
            try {
                lock = channel.tryLock();       // 同一个数据库不能被两个程序同时打开
            } catch (OverlappingFileLockException e) {
                lock = null;
            }
            if (lock == null) {
                channel.close();
                throw new DbException("数据库正在被另一个程序使用：" + path);
            }
            return new FileDisk(channel);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** 用 Java 自带的 FileChannel 实现。 */
    final class FileDisk implements Disk {
        private final FileChannel channel;

        FileDisk(FileChannel channel) {
            this.channel = channel;
        }

        @Override
        public int read(long position, byte[] out) {
            try {
                ByteBuffer buffer = ByteBuffer.wrap(out);
                while (buffer.hasRemaining()) {
                    int n = channel.read(buffer, position + buffer.position());
                    if (n < 0) {
                        break;
                    }
                }
                return buffer.position();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }

        @Override
        public void write(long position, byte[] data) {
            try {
                ByteBuffer buffer = ByteBuffer.wrap(data);
                while (buffer.hasRemaining()) {     // 一次可能写不完，要循环写完
                    channel.write(buffer, position + buffer.position());
                }
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }

        @Override
        public void sync() {
            try {
                channel.force(true);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }

        @Override
        public long size() {
            try {
                return channel.size();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }

        @Override
        public void truncate(long size) {
            try {
                channel.truncate(size);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }

        @Override
        public void close() {
            try {
                channel.close();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
    }
}
