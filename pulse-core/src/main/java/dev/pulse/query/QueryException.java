package dev.pulse.query;

/** A syntax or semantic error, reported to the client as HTTP 400 with the position. */
public class QueryException extends RuntimeException {
    private final int position;

    public QueryException(String message, int position) {
        super(position >= 0 ? message + " (at character " + position + ")" : message);
        this.position = position;
    }

    public QueryException(String message) {
        this(message, -1);
    }

    public int position() {
        return position;
    }
}
