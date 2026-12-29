package android.system;

/** Host replacement for Android's errno carrier used by the core test fixture. */
public class ErrnoException extends Exception {
    public final int errno;

    public ErrnoException(String functionName, int errno) {
        super(functionName + " failed with errno " + errno);
        this.errno = errno;
    }

    public ErrnoException(String functionName, int errno, Throwable cause) {
        super(functionName + " failed with errno " + errno, cause);
        this.errno = errno;
    }
}
