package android.net;

import java.io.File;

/** Minimal host fixture for value-only URI use in core algorithm tests. */
public final class Uri {
    private final String value;
    private final java.net.URI parsed;

    private Uri(String value) {
        this.value = value;
        this.parsed = java.net.URI.create(value);
    }

    public static Uri parse(String value) { return new Uri(value); }
    public static Uri fromFile(File file) { return parse(file.toURI().toString()); }
    public String getScheme() { return parsed.getScheme(); }
    public String getAuthority() { return parsed.getAuthority(); }
    public String getPath() { return parsed.getPath(); }
    public String getLastPathSegment() {
        String path = getPath();
        if (path == null) return null;
        int slash = path.lastIndexOf('/');
        return path.substring(slash + 1);
    }
    @Override public String toString() { return value; }
    @Override public boolean equals(Object other) { return other instanceof Uri && value.equals(other.toString()); }
    @Override public int hashCode() { return value.hashCode(); }
}
