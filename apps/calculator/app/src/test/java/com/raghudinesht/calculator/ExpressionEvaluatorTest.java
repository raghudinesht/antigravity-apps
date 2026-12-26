package com.raghudinesht.calculator;

/**
 * Pure JVM unit test runner for ExpressionEvaluator (zero external dependencies).
 */
public final class ExpressionEvaluatorTest {
    private static int passed = 0;
    private static int failed = 0;

    private static void assertEq(String name, String expected, String actual) {
        if (expected.equals(actual)) {
            passed++;
        } else {
            failed++;
            System.err.println("FAIL [" + name + "]: expected <" + expected + "> but got <" + actual + ">");
        }
    }

    private static void assertEval(String expr, boolean deg, String expected) {
        ExpressionEvaluator.Result r = ExpressionEvaluator.evaluate(expr, deg);
        if (!r.ok) {
            failed++;
            System.err.println("FAIL [" + expr + "]: unexpected error <" + r.error + ">");
        } else {
            assertEq(expr, expected, r.formatted);
        }
    }

    private static void assertError(String expr, boolean deg, String expectedSubstr) {
        ExpressionEvaluator.Result r = ExpressionEvaluator.evaluate(expr, deg);
        if (r.ok) {
            failed++;
            System.err.println("FAIL [" + expr + "]: expected error <" + expectedSubstr + "> but got <" + r.formatted + ">");
        } else if (r.error == null || !r.error.contains(expectedSubstr)) {
            failed++;
            System.err.println("FAIL [" + expr + "]: expected error containing <" + expectedSubstr + "> but got <" + r.error + ">");
        } else {
            passed++;
        }
    }

    public static void main(String[] args) {
        // Basic arithmetic & precedence
        assertEval("2+3", true, "5");
        assertEval("2+3×4", true, "14");
        assertEval("(2+3)×4", true, "20");
        assertEval("10−4−3", true, "3");
        assertEval("20÷4×2", true, "10");
        assertEval("0.1+0.2", true, "0.3");
        assertEval("1,000+2,500", true, "3,500");
        assertEval("−5+12", true, "7");
        assertEval("5×(−3)", true, "−15");

        // Implicit multiplication & auto-closing parens
        assertEval("2(3+4)", true, "14");
        assertEval("(2)(3)", true, "6");
        assertEval("2(3+4", true, "14");
        assertEval("2√9", true, "6");

        // Percentages (calculator style)
        assertEval("50%", true, "0.5");
        assertEval("100+10%", true, "110");
        assertEval("200−25%", true, "150");
        assertEval("200×10%", true, "20");
        assertEval("100+10%×2", true, "100.2");

        // Powers, roots, factorial
        assertEval("2^10", true, "1,024");
        assertEval("2^3^2", true, "512");
        assertEval("√81", true, "9");
        assertEval("5!", true, "120");
        assertEval("0!", true, "1");

        // Constants & scientific functions
        assertEval("sin(30)", true, "0.5");
        assertEval("cos(90)", true, "0");
        assertEval("tan(45)", true, "1");
        assertEval("sin(π÷2)", false, "1");
        assertEval("ln(e)", true, "1");
        assertEval("log(1000)", true, "3");

        // Errors
        assertError("5÷0", true, "Divide by zero");
        assertError("√(−4)", true, "Invalid");
        assertError("tan(90)", true, "Undefined");
        assertError("ln(0)", true, "Invalid");
        assertError("()", true, "Invalid");
        assertError("2++", true, "Invalid");

        // Preview behavior
        assertEq("preview plain", "null", String.valueOf(ExpressionEvaluator.preview("123", true)));
        assertEq("preview trailing op", "5", String.valueOf(ExpressionEvaluator.preview("2+3×", true)));
        assertEq("preview full", "14", String.valueOf(ExpressionEvaluator.preview("2+3×4", true)));

        System.out.println("Tests passed: " + passed + ", failed: " + failed);
        if (failed > 0) {
            System.exit(1);
        }
    }
}
