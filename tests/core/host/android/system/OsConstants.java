package android.system;

/** Linux errno values needed by the deterministic host filesystem fixture. */
public final class OsConstants {
    public static final int ENOENT = 2;
    public static final int EIO = 5;

    private OsConstants() { }
}
