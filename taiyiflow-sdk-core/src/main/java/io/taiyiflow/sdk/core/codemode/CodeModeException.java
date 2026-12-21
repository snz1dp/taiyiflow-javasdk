package io.taiyiflow.sdk.core.codemode;

/** A code mode protocol failure (discovery, server tool call, unserializable value). */
public class CodeModeException extends Exception {
    public CodeModeException(String message) {
        super(message);
    }

    public CodeModeException(String message, Throwable cause) {
        super(message, cause);
    }
}
