package minidb;

/** 数据库的错误。消息写给使用的人看。 */
public class DbException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    public DbException(String message) {
        super(message);
    }

    /** 事务被中止，重新执行一次就可能成功：死锁、写冲突、等锁超时。 */
    public static final class Retry extends DbException {
        private static final long serialVersionUID = 1L;

        public Retry(String message) {
            super(message);
        }
    }
}
