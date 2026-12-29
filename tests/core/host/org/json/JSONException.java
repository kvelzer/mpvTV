package org.json;

/** Checked JSON failure compatible with the Android API used by core production code. */
public class JSONException extends Exception {
    public JSONException(String message) { super(message); }
    public JSONException(Throwable cause) { super(cause); }
    public JSONException(String message, Throwable cause) { super(message, cause); }
}
