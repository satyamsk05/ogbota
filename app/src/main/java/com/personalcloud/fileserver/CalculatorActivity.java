package com.personalcloud.fileserver;

import android.os.Bundle;
import android.widget.TextView;

import androidx.appcompat.app.AppCompatActivity;

import java.math.BigDecimal;
import java.math.RoundingMode;

public class CalculatorActivity extends AppCompatActivity {

    private static final String STATE_EXPR = "calc_expr";
    private static final String STATE_JUST_EVAL = "calc_just_eval";

    private TextView tvExpression;
    private TextView tvResult;

    private String expression = "";
    private boolean justEvaluated = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_calculator);

        tvExpression = findViewById(R.id.tvCalcExpression);
        tvResult = findViewById(R.id.tvCalcResult);

        if (savedInstanceState != null) {
            expression = savedInstanceState.getString(STATE_EXPR, "");
            justEvaluated = savedInstanceState.getBoolean(STATE_JUST_EVAL, false);
        }

        findViewById(R.id.btnCalcBack).setOnClickListener(v -> finish());

        int[] digitIds = {
                R.id.btnCalc0, R.id.btnCalc1, R.id.btnCalc2, R.id.btnCalc3, R.id.btnCalc4,
                R.id.btnCalc5, R.id.btnCalc6, R.id.btnCalc7, R.id.btnCalc8, R.id.btnCalc9
        };
        for (int i = 0; i < digitIds.length; i++) {
            final String digit = String.valueOf(i);
            findViewById(digitIds[i]).setOnClickListener(v -> appendDigit(digit));
        }

        findViewById(R.id.btnCalcDot).setOnClickListener(v -> appendDot());
        findViewById(R.id.btnCalcAdd).setOnClickListener(v -> appendOperator("+"));
        findViewById(R.id.btnCalcSub).setOnClickListener(v -> appendOperator("−"));
        findViewById(R.id.btnCalcMul).setOnClickListener(v -> appendOperator("×"));
        findViewById(R.id.btnCalcDiv).setOnClickListener(v -> appendOperator("÷"));
        findViewById(R.id.btnCalcPercent).setOnClickListener(v -> appendPercent());
        findViewById(R.id.btnCalcParens).setOnClickListener(v -> appendParen());
        findViewById(R.id.btnCalcClear).setOnClickListener(v -> clearAll());
        findViewById(R.id.btnCalcBackspace).setOnClickListener(v -> backspace());
        findViewById(R.id.btnCalcEquals).setOnClickListener(v -> evaluateFinal());

        updateDisplay(false);
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        outState.putString(STATE_EXPR, expression);
        outState.putBoolean(STATE_JUST_EVAL, justEvaluated);
        super.onSaveInstanceState(outState);
    }

    private void appendDigit(String digit) {
        if (justEvaluated) {
            expression = "";
            justEvaluated = false;
        }
        if (expression.endsWith(")")) {
            expression += "×";
        }
        expression += digit;
        updateDisplay(false);
    }

    private void appendDot() {
        if (justEvaluated) {
            expression = "0";
            justEvaluated = false;
        }
        if (expression.isEmpty() || isOperator(lastChar()) || lastChar() == '(') {
            expression += "0.";
            updateDisplay(false);
            return;
        }
        if (lastChar() == ')') {
            expression += "×0.";
            updateDisplay(false);
            return;
        }
        // Avoid two decimal points in the current number segment
        int i = expression.length() - 1;
        while (i >= 0 && (Character.isDigit(expression.charAt(i)) || expression.charAt(i) == '.')) {
            if (expression.charAt(i) == '.') {
                return;
            }
            i--;
        }
        expression += ".";
        updateDisplay(false);
    }

    private void appendOperator(String op) {
        justEvaluated = false;
        if (expression.isEmpty()) {
            if ("−".equals(op)) {
                expression = "−";
                updateDisplay(false);
            }
            return;
        }
        char last = lastChar();
        if (last == '(') {
            if ("−".equals(op)) {
                expression += "−";
                updateDisplay(false);
            }
            return;
        }
        if (isOperator(last)) {
            expression = expression.substring(0, expression.length() - 1) + op;
        } else {
            expression += op;
        }
        updateDisplay(false);
    }

    private void appendPercent() {
        justEvaluated = false;
        if (expression.isEmpty()) {
            return;
        }
        char last = lastChar();
        if (Character.isDigit(last) || last == ')') {
            expression += "%";
            updateDisplay(false);
        }
    }

    private void appendParen() {
        if (justEvaluated) {
            expression = "";
            justEvaluated = false;
        }
        int openCount = countChar('(') - countChar(')');
        if (expression.isEmpty() || isOperator(lastChar()) || lastChar() == '(') {
            expression += "(";
        } else if (openCount > 0 && (Character.isDigit(lastChar()) || lastChar() == ')' || lastChar() == '%')) {
            expression += ")";
        } else {
            expression += "×(";
        }
        updateDisplay(false);
    }

    private void clearAll() {
        expression = "";
        justEvaluated = false;
        tvResult.setText("");
        updateDisplay(false);
    }

    private void backspace() {
        justEvaluated = false;
        if (!expression.isEmpty()) {
            expression = expression.substring(0, expression.length() - 1);
        }
        updateDisplay(false);
    }

    private void evaluateFinal() {
        if (expression.isEmpty()) {
            return;
        }
        try {
            double val = evaluate(expression);
            String formatted = formatNumber(val);
            expression = formatted;
            justEvaluated = true;
            tvResult.setText("");
            tvExpression.setText(formatted);
            adjustExpressionSize(formatted.length());
        } catch (IllegalArgumentException e) {
            tvResult.setText("Invalid");
        } catch (ArithmeticException e) {
            tvResult.setText("Can't divide by 0");
        }
    }

    private void updateDisplay(boolean hidePreview) {
        String shown = expression.isEmpty() ? "0" : expression;
        tvExpression.setText(shown);
        adjustExpressionSize(shown.length());

        if (hidePreview || expression.isEmpty()) {
            tvResult.setText("");
            return;
        }
        try {
            double val = evaluate(expression);
            String formatted = formatNumber(val);
            tvResult.setText(formatted.equals(expression) ? "" : formatted);
        } catch (Exception ignored) {
            tvResult.setText("");
        }
    }

    private void adjustExpressionSize(int length) {
        if (length > 18) {
            tvExpression.setTextSize(28f);
        } else if (length > 12) {
            tvExpression.setTextSize(36f);
        } else {
            tvExpression.setTextSize(48f);
        }
    }

    private char lastChar() {
        return expression.charAt(expression.length() - 1);
    }

    private int countChar(char target) {
        int count = 0;
        for (int i = 0; i < expression.length(); i++) {
            if (expression.charAt(i) == target) {
                count++;
            }
        }
        return count;
    }

    private static boolean isOperator(char c) {
        return c == '+' || c == '−' || c == '-' || c == '×' || c == '÷';
    }

    private static String formatNumber(double value) {
        if (Double.isNaN(value) || Double.isInfinite(value)) {
            throw new ArithmeticException("Division by zero");
        }
        if (Math.abs(value) < 1e-12) {
            return "0";
        }
        BigDecimal bd = BigDecimal.valueOf(value)
                .setScale(10, RoundingMode.HALF_UP)
                .stripTrailingZeros();
        return bd.toPlainString();
    }

    private static double evaluate(String raw) {
        String s = raw.replace('−', '-')
                .replace('×', '*')
                .replace('÷', '/')
                .replaceAll("\\s+", "");
        if (s.isEmpty()) {
            throw new IllegalArgumentException("Empty");
        }
        Parser parser = new Parser(s);
        double result = parser.parseExpression();
        if (parser.pos != parser.input.length()) {
            throw new IllegalArgumentException("Unexpected trailing input");
        }
        return result;
    }

    private static final class Parser {
        final String input;
        int pos = 0;

        Parser(String input) {
            this.input = input;
        }

        double parseExpression() {
            double x = parseTerm();
            while (pos < input.length()) {
                char c = input.charAt(pos);
                if (c == '+') {
                    pos++;
                    x += parseTerm();
                } else if (c == '-') {
                    pos++;
                    x -= parseTerm();
                } else {
                    break;
                }
            }
            return x;
        }

        double parseTerm() {
            double x = parseFactor();
            while (pos < input.length()) {
                char c = input.charAt(pos);
                if (c == '*') {
                    pos++;
                    x *= parseFactor();
                } else if (c == '/') {
                    pos++;
                    double divisor = parseFactor();
                    if (divisor == 0.0) {
                        throw new ArithmeticException("Division by zero");
                    }
                    x /= divisor;
                } else {
                    break;
                }
            }
            return x;
        }

        double parseFactor() {
            if (pos >= input.length()) {
                throw new IllegalArgumentException("Unexpected end");
            }
            char c = input.charAt(pos);
            if (c == '+') {
                pos++;
                return parseFactor();
            }
            if (c == '-') {
                pos++;
                return -parseFactor();
            }

            double x;
            if (c == '(') {
                pos++;
                x = parseExpression();
                if (pos >= input.length() || input.charAt(pos) != ')') {
                    throw new IllegalArgumentException("Unclosed parenthesis");
                }
                pos++;
            } else if (Character.isDigit(c) || c == '.') {
                int start = pos;
                while (pos < input.length()
                        && (Character.isDigit(input.charAt(pos)) || input.charAt(pos) == '.')) {
                    pos++;
                }
                String numStr = input.substring(start, pos);
                if (".".equals(numStr)) {
                    throw new IllegalArgumentException("Invalid dot");
                }
                x = Double.parseDouble(numStr);
            } else {
                throw new IllegalArgumentException("Unexpected char: " + c);
            }

            while (pos < input.length() && input.charAt(pos) == '%') {
                pos++;
                x /= 100.0;
            }
            return x;
        }
    }
}
