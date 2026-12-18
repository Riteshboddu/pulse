package dev.pulse.query;

import java.util.ArrayList;
import java.util.List;

/**
 * Turns query text into tokens. A hand-written lexer is one loop over the characters with a
 * branch per token kind: O(n) time, no regular expressions, and precise error positions.
 *
 * <pre>
 *   SELECT avg(orders) FROM zone_* WHERE time > now() - 7d GROUP BY 1h
 *   └IDENT┘└IDENT┘(└IDENT┘)└IDENT┘└IDENT┘ ... └SYMBOL>┘ ... └SYMBOL-┘└DURATION┘ ...
 * </pre>
 *
 * Identifiers may contain letters, digits, '_', '.', ':' and the glob '*'. Names with other
 * characters (like '-') can be written in double quotes: "eu-west.cpu".
 */
public final class Lexer {
    private Lexer() {}

    public static List<Token> tokenize(String input) {
        List<Token> out = new ArrayList<>();
        int i = 0, n = input.length();
        while (i < n) {
            char c = input.charAt(i);
            if (Character.isWhitespace(c)) {
                i++;
            } else if (Character.isLetter(c) || c == '_' || c == '*') {
                int start = i;
                while (i < n && isIdentChar(input.charAt(i))) i++;
                out.add(new Token(Token.Type.IDENT, input.substring(start, i), start));
            } else if (Character.isDigit(c)) {
                int start = i;
                while (i < n && (Character.isDigit(input.charAt(i)) || input.charAt(i) == '.')) i++;
                int unitStart = i;
                while (i < n && Character.isLetter(input.charAt(i))) i++;
                if (i > unitStart) {
                    out.add(new Token(Token.Type.DURATION, input.substring(start, i), start));   // 7d, 15m, 500ms
                } else {
                    out.add(new Token(Token.Type.NUMBER, input.substring(start, i), start));
                }
            } else if (c == '\'' || c == '"') {
                int start = i++;
                StringBuilder sb = new StringBuilder();
                while (i < n && input.charAt(i) != c) sb.append(input.charAt(i++));
                if (i >= n) throw new QueryException("unterminated quote", start);
                i++;
                // Single quotes = string literal (a date); double quotes = quoted identifier.
                out.add(new Token(c == '\'' ? Token.Type.STRING : Token.Type.IDENT, sb.toString(), start));
            } else if (c == '>' || c == '<') {
                boolean eq = i + 1 < n && input.charAt(i + 1) == '=';
                out.add(new Token(Token.Type.SYMBOL, eq ? c + "=" : String.valueOf(c), i));
                i += eq ? 2 : 1;
            } else if ("(),-+=;".indexOf(c) >= 0) {
                out.add(new Token(Token.Type.SYMBOL, String.valueOf(c), i++));
            } else {
                throw new QueryException("unexpected character '" + c + "'", i);
            }
        }
        out.add(new Token(Token.Type.EOF, "", n));
        return out;
    }

    private static boolean isIdentChar(char c) {
        return Character.isLetterOrDigit(c) || c == '_' || c == '.' || c == ':' || c == '*';
    }
}
