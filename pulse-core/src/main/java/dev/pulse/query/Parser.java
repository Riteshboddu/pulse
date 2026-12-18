package dev.pulse.query;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.List;

/**
 * A recursive-descent parser: one method per grammar rule, each consuming tokens left to right.
 * It needs one token of lookahead (LL(1)), runs in O(number of tokens), and produces errors
 * that say what was expected and where.
 *
 * <pre>
 * query     := (select | forecast | show) [';'] EOF
 * select    := SELECT target FROM name [WHERE cond {AND cond}] [GROUP BY duration] [LIMIT number]
 * forecast  := FORECAST target FROM name NEXT duration {option}
 * option    := STEP duration | SEASON duration | TRAINING duration | MODEL ident | AS OF time
 * show      := SHOW SERIES [FROM name]
 * target    := ident | ident '(' ident [',' number] ')'          avg(orders), p99(latency), percentile(x, 95)
 * cond      := TIME ('>' | '>=' | '<' | '<=' | '=') time
 * time      := (NOW '(' ')' | number | 'iso-date') {('+' | '-') duration}
 * </pre>
 *
 * {@code now()} is resolved to the {@code nowMs} passed in, so a coordinator can parse once and
 * every node sees the same instant.
 */
public final class Parser {
    private final List<Token> tokens;
    private final long nowMs;
    private int pos;

    private Parser(String text, long nowMs) {
        this.tokens = Lexer.tokenize(text);
        this.nowMs = nowMs;
    }

    public static Query parse(String text, long nowMs) {
        Parser p = new Parser(text, nowMs);
        Query q = p.query();
        if (p.peek().is(Token.Type.SYMBOL, ";")) p.pos++;
        p.expect(Token.Type.EOF, "end of query");
        return q;
    }

    // ------------------------------------------------------------------ rules

    private Query query() {
        Token t = peek();
        if (t.isKeyword("SELECT")) return select();
        if (t.isKeyword("FORECAST")) return forecast();
        if (t.isKeyword("SHOW")) return show();
        throw error("expected SELECT, FORECAST or SHOW", t);
    }

    private Query.Select select() {
        keyword("SELECT");
        Target target = target();
        keyword("FROM");
        String series = name("series name");
        Query.TimeRange range = Query.TimeRange.ALL;
        long groupBy = 0;
        int limit = Integer.MAX_VALUE;
        if (acceptKeyword("WHERE")) {
            range = condition(range);
            while (acceptKeyword("AND")) range = condition(range);
        }
        if (acceptKeyword("GROUP")) {
            keyword("BY");
            if (target.agg == null) throw error("GROUP BY needs an aggregate such as avg(" + target.field + ")", peek());
            groupBy = duration();
        }
        if (acceptKeyword("LIMIT")) limit = (int) number();
        return new Query.Select(target.agg, target.field, series, range, groupBy, limit);
    }

    private Query.Forecast forecast() {
        keyword("FORECAST");
        Target target = target();
        Aggregation agg = target.agg != null ? target.agg : new Aggregation(Aggregation.Fn.AVG, 0);
        keyword("FROM");
        String series = name("series name");
        keyword("NEXT");
        long horizon = duration();
        long step = 3_600_000L, season = 86_400_000L, training = 28 * 86_400_000L, asOf = nowMs;
        String model = "holt_winters";
        while (peek().type() == Token.Type.IDENT) {
            Token t = peek();
            if (acceptKeyword("STEP")) step = duration();
            else if (acceptKeyword("SEASON")) season = duration();
            else if (acceptKeyword("TRAINING")) training = duration();
            else if (acceptKeyword("MODEL")) model = name("model name").toLowerCase();
            else if (acceptKeyword("AS")) { keyword("OF"); asOf = time(); }
            else throw error("expected STEP, SEASON, TRAINING, MODEL or AS OF", t);
        }
        if (!model.equals("holt_winters") && !model.equals("naive")) {
            throw new QueryException("unknown model '" + model + "' (use holt_winters or naive)");
        }
        if (season % step != 0) throw new QueryException("SEASON must be a whole number of STEPs");
        if (season / step < 2) throw new QueryException("SEASON must be at least 2 STEPs");
        if (horizon < step) throw new QueryException("NEXT must be at least one STEP");
        return new Query.Forecast(agg, target.field, series, horizon, step, season, training, asOf, model);
    }

    private Query.ShowSeries show() {
        keyword("SHOW");
        keyword("SERIES");
        String pattern = acceptKeyword("FROM") ? name("series pattern") : "*";
        return new Query.ShowSeries(pattern);
    }

    private record Target(Aggregation agg, String field) {}

    private Target target() {
        Token fnOrField = expect(Token.Type.IDENT, "a field or function");
        if (!peek().is(Token.Type.SYMBOL, "(")) return new Target(null, fnOrField.text());
        pos++;
        Aggregation agg = Aggregation.byName(fnOrField.text());
        boolean isPercentile = fnOrField.text().equalsIgnoreCase("percentile");
        if (agg == null && !isPercentile) {
            throw error("unknown function '" + fnOrField.text() + "' (count, sum, avg, min, max, first, last, stddev, p50..p99, percentile)", fnOrField);
        }
        String field = name("field name");
        if (isPercentile) {
            expectSymbol(",");
            double p = number();
            if (p <= 0 || p > 100) throw error("percentile must be in (0, 100]", peek());
            agg = new Aggregation(Aggregation.Fn.PERCENTILE, p);
        }
        expectSymbol(")");
        return new Target(agg, field);
    }

    private Query.TimeRange condition(Query.TimeRange r) {
        keyword("TIME");
        Token op = expect(Token.Type.SYMBOL, "a comparison (> >= < <= =)");
        long t = time();
        long from = r.from(), to = r.to();
        switch (op.text()) {
            case ">" -> from = Math.max(from, t + 1);
            case ">=" -> from = Math.max(from, t);
            case "<" -> to = Math.min(to, t);
            case "<=" -> to = Math.min(to, t + 1);
            case "=" -> { from = Math.max(from, t); to = Math.min(to, t + 1); }
            default -> throw error("expected a comparison (> >= < <= =)", op);
        }
        return new Query.TimeRange(from, to);
    }

    private long time() {
        Token t = peek();
        long base;
        if (acceptKeyword("NOW")) {
            expectSymbol("(");
            expectSymbol(")");
            base = nowMs;
        } else if (t.type() == Token.Type.NUMBER) {
            base = (long) number();
        } else if (t.type() == Token.Type.STRING) {
            pos++;
            base = parseInstant(t);
        } else {
            throw error("expected now(), epoch milliseconds or 'YYYY-MM-DD[THH:MM:SSZ]'", t);
        }
        while (peek().is(Token.Type.SYMBOL, "-") || peek().is(Token.Type.SYMBOL, "+")) {
            boolean minus = tokens.get(pos++).text().equals("-");
            long d = duration();
            base = minus ? base - d : base + d;
        }
        return base;
    }

    private static long parseInstant(Token t) {
        try {
            return t.text().length() == 10
                    ? LocalDate.parse(t.text()).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
                    : Instant.parse(t.text()).toEpochMilli();
        } catch (DateTimeParseException e) {
            throw new QueryException("bad date '" + t.text() + "' (use 2026-12-01 or 2026-12-01T10:00:00Z)", t.pos());
        }
    }

    /** 500ms, 30s, 15m, 1h, 7d, 2w → milliseconds. */
    private long duration() {
        Token t = expect(Token.Type.DURATION, "a duration like 15m, 1h or 7d");
        return Durations.parse(t.text(), t.pos());
    }

    private double number() {
        Token t = expect(Token.Type.NUMBER, "a number");
        try {
            return Double.parseDouble(t.text());
        } catch (NumberFormatException e) {
            throw error("bad number", t);
        }
    }

    private String name(String what) {
        return expect(Token.Type.IDENT, what).text();
    }

    // ------------------------------------------------------------------ token helpers

    private Token peek() {
        return tokens.get(pos);
    }

    private Token expect(Token.Type type, String what) {
        Token t = peek();
        if (t.type() != type) throw error("expected " + what, t);
        pos++;
        return t;
    }

    private void expectSymbol(String s) {
        Token t = peek();
        if (!t.is(Token.Type.SYMBOL, s)) throw error("expected '" + s + "'", t);
        pos++;
    }

    private void keyword(String kw) {
        Token t = peek();
        if (!t.isKeyword(kw)) throw error("expected " + kw, t);
        pos++;
    }

    private boolean acceptKeyword(String kw) {
        if (peek().isKeyword(kw)) {
            pos++;
            return true;
        }
        return false;
    }

    private static QueryException error(String msg, Token at) {
        String found = at.type() == Token.Type.EOF ? "end of query" : "'" + at.text() + "'";
        return new QueryException(msg + ", found " + found, at.pos());
    }
}
