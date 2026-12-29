package android.system;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Paths;
import java.nio.file.attribute.BasicFileAttributes;

/** Host lstat backed by no-follow filesystem metadata; callers ignore StructStat here. */
public final class Os {
    private Os() { }

    public static StructStat lstat(String path) throws ErrnoException {
        try {
            Files.readAttributes(Paths.get(path), BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            return null;
        } catch (NoSuchFileException missing) {
            throw new ErrnoException("lstat", OsConstants.ENOENT, missing);
        } catch (IOException unavailable) {
            throw new ErrnoException("lstat", OsConstants.EIO, unavailable);
        }
    }
}
