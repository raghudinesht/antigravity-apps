package com.raghudinesht.calculator;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.text.DecimalFormat;
import java.text.DecimalFormatSymbols;
import java.util.Locale;

/**
 * Dependency-free recursive-descent math expression evaluator tailored for
 * interactive calculator use (implicit multiplication, auto-closing parens,
 * calculator-style percentages, degree/radian trig, and clean decimal output).
 */
public final class ExpressionEvaluator {

    public static final class Result {
        public final boolean ok;
        public final double value;
        public final String formatted;
        public final String error;

        private Result(boolean ok, double value, String formatted, String error) {
            this.ok = ok;
            this.value = value;
            this.formatted = formatted;
            this.error = error;
        }

        public static Result success(double value, String formatted) {
            return new Result(true, value, formatted, null);
        }

        public static Result failure(String error) {
            return new Result(false, Double.NaN, "", error);
        }
    }

    private static final double EPSILON = 1e-12;

    private ExpressionEvaluator() {}

    public static Result evaluate(String rawExpression, boolean useDegrees) {
        if (rawExpression == null) {
            return Result.failure("Invalid expression");
        }

        String expr = normalize(rawExpression);
        if (expr.isEmpty()) {
            return Result.failure("Empty");
        }

        // Auto-close unmatched opening parentheses so live preview stays helpful.
        expr = autoCloseParentheses(expr);

        try {
            Parser parser = new Parser(expr, useDegrees);
            double value = parser.parseExpression();
            if (parser.pos < parser.length) {
                return Result.failure("Invalid expression");
            }
            if (Double.isNaN(value)) {
                return Result.failure("Math error");
            }
            if (Double.isInfinite(value)) {
                return Result.failure("Divide by zero");
            }
            if (Math.abs(value) < EPSILON) {
                value = 0.0;
            }
            return Result.success(value, formatNumber(value));
        } catch (ArithmeticException e) {
            String msg = e.getMessage();
            return Result.failure(msg != null && !msg.isEmpty() ? msg : "Math error");
        } catch (IllegalArgumentException e) {
            return Result.failure("Invalid expression");
        }
    }

    /**
     * Evaluate for live preview: trims trailing binary operators safely and returns null
     * when the expression is not meaningfully evaluable yet (e.g., a single plain number).
     */
    public static String preview(String rawExpression, boolean useDegrees) {
        if (rawExpression == null) return null;
        String trimmed = rawExpression.trim();
        if (trimmed.isEmpty()) return null;

        // Strip trailing operators for non-jarring preview while typing.
        String candidate = trimmed;
        while (!candidate.isEmpty()) {
            char last = candidate.charAt(candidate.length() - 1);
            if (last == '+' || last == '-' || last == '−' || last == '×' || last == '*'
                    || last == '÷' || last == '/' || last == '^' || last == '(') {
                candidate = candidate.substring(0, candidate.length() - 1).trim();
            } else {
                break;
            }
        }
        if (candidate.isEmpty()) return null;

        // Don't show preview if user only typed a bare number with no operator/func/const.
        if (isBareNumber(candidate)) return null;

        Result res = evaluate(candidate, useDegrees);
        return res.ok ? res.formatted : null;
    }

    private static boolean isBareNumber(String s) {
        int start = 0;
        if (s.startsWith("-") || s.startsWith("−")) {
            start = 1;
        }
        if (start >= s.length()) return true;
        boolean seenDot = false;
        for (int i = start; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '.') {
                if (seenDot) return false;
                seenDot = true;
            } else if (!Character.isDigit(c)) {
                return false;
            }
        }
        return true;
    }

    static String normalize(String raw) {
        return raw
                .replaceAll("\\s+", "")
                .replace(",", "")
                .replace('×', '*')
                .replace('÷', '/')
                .replace('−', '-')
                .replace('–', '-')
                .replace("π", "p")
                .replace("√", "q");
    }

    private static String autoCloseParentheses(String expr) {
        int balance = 0;
        for (int i = 0; i < expr.length(); i++) {
            char c = expr.charAt(i);
            if (c == '(') balance++;
            else if (c == ')') balance = Math.max(0, balance - 1);
        }
        if (balance == 0) return expr;
        StringBuilder sb = new StringBuilder(expr);
        for (int i = 0; i < balance; i++) {
            sb.append(')');
        }
        return sb.toString();
    }

    public static String formatNumber(double value) {
        if (Double.isNaN(value)) return "Error";
        if (Double.isInfinite(value)) return "∞";

        // Normalize negative zero.
        if (Math.abs(value) < 1e-12) {
            return "0";
        }

        double abs = Math.abs(value);
        // Use scientific notation for very large or very small numbers.
        if (abs >= 1e12 || (abs > 0 && abs < 1e-7)) {
            DecimalFormatSymbols symbols = DecimalFormatSymbols.getInstance(Locale.US);
            DecimalFormat sci = new DecimalFormat("0.########E0", symbols);
            String formatted = sci.format(value);
            return formatted.replace("E-", "×10^-").replace("E", "×10^");
        }

        // Round to 10 significant decimal places to remove artifacts like 0.30000000000000004.
        BigDecimal bd = BigDecimal.valueOf(value)
                .setScale(10, RoundingMode.HALF_UP)
                .stripTrailingZeros();

        // Avoid displaying "-0".
        if (bd.compareTo(BigDecimal.ZERO) == 0) {
            return "0";
        }

        String plain = bd.toPlainString();
        return addGroupingSeparators(plain);
    }

    private static String addGroupingSeparators(String plain) {
        boolean negative = plain.startsWith("-");
        String unsigned = negative ? plain.substring(1) : plain;

        int dotIdx = unsigned.indexOf('.');
        String intPart = dotIdx >= 0 ? unsigned.substring(0, dotIdx) : unsigned;
        String fracPart = dotIdx >= 0 ? unsigned.substring(dotIdx) : "";

        StringBuilder grouped = new StringBuilder();
        int len = intPart.length();
        for (int i = 0; i < len; i++) {
            if (i > 0 && (len - i) % 3 == 0) {
                grouped.append(',');
            }
            grouped.append(intPart.charAt(i));
        }

        return (negative ? "−" : "") + grouped + fracPart;
    }

    private static final class Parser {
        private final String s;
        private final int length;
        private final boolean useDegrees;
        private int pos = 0;

        Parser(String s, boolean useDegrees) {
            this.s = s;
            this.length = s.length();
            this.useDegrees = useDegrees;
        }

        private char peek() {
            return pos < length ? s.charAt(pos) : '\0';
        }

        private boolean match(char c) {
            if (peek() == c) {
                pos++;
                return true;
            }
            return false;
        }

        double parseExpression() {
            double left = parseTerm();
            while (pos < length) {
                char op = peek();
                if (op != '+' && op != '-') {
                    break;
                }
                pos++;
                // Check if the RHS is a bare percentage term (e.g., 100+10% -> 100 + 10% of 100).
                int savedPos = pos;
                PercentageTerm pct = tryParseSimplePercentage();
                if (pct != null) {
                    double delta = left * (pct.value / 100.0);
                    left = (op == '+') ? left + delta : left - delta;
                } else {
                    pos = savedPos;
                    double right = parseTerm();
                    left = (op == '+') ? left + right : left - right;
                }
            }
            return left;
        }

        private static final class PercentageTerm {
            final double value;
            PercentageTerm(double value) {
                this.value = value;
            }
        }

        private PercentageTerm tryParseSimplePercentage() {
            int start = pos;
            boolean hasDigit = false;
            boolean hasDot = false;
            while (pos < length) {
                char c = s.charAt(pos);
                if (Character.isDigit(c)) {
                    hasDigit = true;
                    pos++;
                } else if (c == '.' && !hasDot) {
                    hasDot = true;
                    pos++;
                } else {
                    break;
                }
            }
            if (!hasDigit || peek() != '%') {
                pos = start;
                return null;
            }
            double val = Double.parseDouble(s.substring(start, pos));
            pos++; // consume '%'
            // Only apply calculator add/sub percent rule if the next token is not a higher-precedence operator.
            char next = peek();
            if (next == '*' || next == '/' || next == '^' || next == '('
                    || next == 'p' || next == 'e' || next == 'q' || Character.isLetter(next)) {
                pos = start;
                return null;
            }
            return new PercentageTerm(val);
        }

        double parseTerm() {
            double left = parseUnary();
            while (pos < length) {
                char op = peek();
                if (op == '*') {
                    pos++;
                    left *= parseUnary();
                } else if (op == '/') {
                    pos++;
                    double right = parseUnary();
                    if (Math.abs(right) == 0.0) {
                        throw new ArithmeticException("Divide by zero");
                    }
                    left /= right;
                } else if (startsImplicitMultiplicand(op)) {
                    left *= parseUnary();
                } else {
                    break;
                }
            }
            return left;
        }

        private boolean startsImplicitMultiplicand(char c) {
            return c == '(' || c == 'p' || c == 'e' || c == 'q' || isFuncStart(c);
        }

        private boolean isFuncStart(char c) {
            return c == 's' || c == 'c' || c == 't' || c == 'l';
        }

        double parseUnary() {
            if (match('+')) {
                return parseUnary();
            }
            if (match('-')) {
                return -parseUnary();
            }
            if (match('q')) {
                double arg = parseUnary();
                if (arg < 0) {
                    throw new ArithmeticException("Invalid input");
                }
                return Math.sqrt(arg);
            }
            return parsePower();
        }

        double parsePower() {
            double base = parsePostfix();
            if (match('^')) {
                // Right-associative exponentiation.
                double exponent = parseUnary();
                double res = Math.pow(base, exponent);
                if (Double.isNaN(res)) {
                    throw new ArithmeticException("Invalid input");
                }
                return res;
            }
            return base;
        }

        double parsePostfix() {
            double value = parsePrimary();
            while (pos < length) {
                if (match('%')) {
                    value /= 100.0;
                } else if (match('!')) {
                    value = factorial(value);
                } else {
                    break;
                }
            }
            return value;
        }

        double parsePrimary() {
            if (pos >= length) {
                throw new IllegalArgumentException("Unexpected end");
            }
            char c = peek();

            if (c == '(') {
                pos++;
                if (match(')')) {
                    throw new IllegalArgumentException("Empty parentheses");
                }
                double inner = parseExpression();
                if (!match(')')) {
                    throw new IllegalArgumentException("Missing ')'");
                }
                return inner;
            }

            if (c == 'p') {
                pos++;
                return Math.PI;
            }

            if (c == 'e') {
                pos++;
                return Math.E;
            }

            if (Character.isDigit(c) || c == '.') {
                return parseNumber();
            }

            if (Character.isLetter(c)) {
                return parseFunction();
            }

            throw new IllegalArgumentException("Unexpected char: " + c);
        }

        private double parseNumber() {
            int start = pos;
            boolean hasDot = false;
            boolean hasDigit = false;
            while (pos < length) {
                char c = s.charAt(pos);
                if (Character.isDigit(c)) {
                    hasDigit = true;
                    pos++;
                } else if (c == '.') {
                    if (hasDot) {
                        throw new IllegalArgumentException("Multiple decimals");
                    }
                    hasDot = true;
                    pos++;
                } else {
                    break;
                }
            }
            if (!hasDigit) {
                throw new IllegalArgumentException("Invalid number");
            }
            return Double.parseDouble(s.substring(start, pos));
        }

        private double parseFunction() {
            int start = pos;
            while (pos < length && Character.isLetter(s.charAt(pos))) {
                pos++;
            }
            String name = s.substring(start, pos);

            // Handle cases like "s" -> unknown, or "ln(x)", "sin(x)", "sin30".
            double arg;
            if (match('(')) {
                if (match(')')) {
                    throw new IllegalArgumentException("Empty function arg");
                }
                arg = parseExpression();
                if (!match(')')) {
                    throw new IllegalArgumentException("Missing ')'");
                }
            } else {
                arg = parseUnary();
            }

            switch (name) {
                case "sin": {
                    double rad = useDegrees ? Math.toRadians(arg) : arg;
                    double r = Math.sin(rad);
                    return Math.abs(r) < EPSILON ? 0.0 : r;
                }
                case "cos": {
                    double rad = useDegrees ? Math.toRadians(arg) : arg;
                    double r = Math.cos(rad);
                    return Math.abs(r) < EPSILON ? 0.0 : r;
                }
                case "tan": {
                    if (useDegrees) {
                        double mod = ((arg % 180.0) + 180.0) % 180.0;
                        if (Math.abs(mod - 90.0) < 1e-9) {
                            throw new ArithmeticException("Undefined");
                        }
                    } else {
                        double mod = ((arg % Math.PI) + Math.PI) % Math.PI;
                        if (Math.abs(mod - Math.PI / 2.0) < 1e-9) {
                            throw new ArithmeticException("Undefined");
                        }
                    }
                    double rad = useDegrees ? Math.toRadians(arg) : arg;
                    double r = Math.tan(rad);
                    return Math.abs(r) < EPSILON ? 0.0 : r;
                }
                case "ln":
                    if (arg <= 0) throw new ArithmeticException("Invalid input");
                    return Math.log(arg);
                case "log":
                    if (arg <= 0) throw new ArithmeticException("Invalid input");
                    return Math.log10(arg);
                default:
                    throw new IllegalArgumentException("Unknown function: " + name);
            }
        }

        private double factorial(double value) {
            if (value < 0 || value != Math.floor(value)) {
                throw new ArithmeticException("Invalid input");
            }
            if (value > 170) {
                throw new ArithmeticException("Overflow");
            }
            int n = (int) value;
            double result = 1.0;
            for (int i = 2; i <= n; i++) {
                result *= i;
            }
            return result;
        }
    }
}
