package dev.pulse.query;

/** One lexical token. {@code pos} is the character offset, used in error messages. */
public record Token(Type type, String text, int pos) {
    public enum Type { IDENT, NUMBER, DURATION, STRING, SYMBOL, EOF }

    public boolean is(Type t, String s) {
        return type == t && text.equalsIgnoreCase(s);
    }

    public boolean isKeyword(String kw) {
        return type == Type.IDENT && text.equalsIgnoreCase(kw);
    }
}
