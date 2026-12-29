package org.json;

/** Minimal host-test checked exception matching the Android JSON API used by the provider. */
public class JSONException extends Exception {
    public JSONException(String message) { super(message); }
    public JSONException(String message, Throwable cause) { super(message, cause); }
}
