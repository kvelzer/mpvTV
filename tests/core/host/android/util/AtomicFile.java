package android.util;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;

/** Small host AtomicFile with Android's base/backup/new naming and replacement flow. */
public class AtomicFile {
    private final File base;
    private final File backup;
    private final File pending;

    public AtomicFile(File base) {
        this.base = base;
        backup = new File(base.getPath() + ".bak");
        pending = new File(base.getPath() + ".new");
    }

    public File getBaseFile() { return base; }

    public FileInputStream openRead() throws FileNotFoundException {
        if (!base.exists() && backup.exists() && !backup.renameTo(base))
            throw new FileNotFoundException("Cannot restore " + backup);
        return new FileInputStream(base);
    }

    public FileOutputStream startWrite() throws IOException {
        File parent = base.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs() && !parent.isDirectory())
            throw new IOException("Cannot create " + parent);
        if (base.exists() && !base.renameTo(backup)) throw new IOException("Cannot back up " + base);
        return new FileOutputStream(pending);
    }

    public void finishWrite(FileOutputStream stream) {
        try {
            stream.getFD().sync();
            stream.close();
            Files.move(pending.toPath(), base.toPath(), StandardCopyOption.REPLACE_EXISTING);
            Files.deleteIfExists(backup.toPath());
        } catch (IOException failure) {
            throw new IllegalStateException("Cannot finish " + base, failure);
        }
    }

    public void failWrite(FileOutputStream stream) {
        try { stream.close(); } catch (IOException ignored) { }
        pending.delete();
        if (!base.exists() && backup.exists()) backup.renameTo(base);
    }

    public void delete() {
        base.delete();
        backup.delete();
        pending.delete();
    }
}
