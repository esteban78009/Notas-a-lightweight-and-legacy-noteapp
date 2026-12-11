package com.lyaomisu.notas.calc;

import java.text.Normalizer;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Normaliza notacion matematica "de libro" a la sintaxis del parser.
 *
 *  - Quita la declaracion: "g(x) = x² + 3" -> "x^2 + 3".
 *  - Superindices: x² -> x^2, x⁻¹ -> x^-1.
 *  - Raiz: √x -> sqrt(x), √(x+1) -> sqrt(x+1).
 *  - Valor absoluto: |x-2| -> abs(x-2).
 *  - Nombres en espanol: sen(x) -> sin(x), tg(x) -> tan(x), etc.
 *  - Simbolos: × ÷ − · se convierten a * / - *.
 *
 * No es un interprete de lenguaje natural: solo traduce notacion. El parser
 * valida despues el resultado.
 */
public final class MathInput {

    private static final Pattern DECL = Pattern.compile(
            "^\\s*([A-Za-z])\\s*\\(\\s*([A-Za-z])\\s*"
                    + "(?:,\\s*([A-Za-z])\\s*)?\\)\\s*=\\s*");
    private static final Pattern EQ = Pattern.compile("^\\s*([A-Za-z])\\s*=\\s*");

    public static final class Result {
        public final String name;      // g en "g(x) = ..."; null si no hay
        public final String expr;      // lado derecho, normalizado
        public final boolean declaredXY;

        Result(String name, String expr, boolean declaredXY) {
            this.name = name;
            this.expr = expr;
            this.declaredXY = declaredXY;
        }
    }

    private MathInput() {}

    public static Result normalize(String raw) {
        String s = raw == null ? "" : raw.trim();
        String name = null;
        boolean xy = false;

        Matcher m = DECL.matcher(s);
        if (m.find() && m.start() == 0) {
            name = m.group(1).toLowerCase(Locale.US);
            if (m.group(3) != null && m.group(3).equalsIgnoreCase("y")) xy = true;
            s = s.substring(m.end());
        } else {
            Matcher e = EQ.matcher(s);
            if (e.find() && e.start() == 0) {
                String lhs = e.group(1).toLowerCase(Locale.US);
                // y = ... y z = ... no son nombres utiles; f = ... si.
                if (!lhs.equals("x") && !lhs.equals("y") && !lhs.equals("z")) {
                    name = lhs;
                }
                s = s.substring(e.end());
            }
        }

        s = stripAccents(s);
        s = asciiLower(s);
        s = s.replace('−', '-').replace('–', '-').replace('—', '-')
                .replace('×', '*').replace('·', '*').replace('⋅', '*')
                .replace('÷', '/').replace(':', '/')
                // inecuaciones: los simbolos de libro pasan a ASCII
                .replace("≤", "<=").replace("≥", ">=")
                .replace("⩽", "<=").replace("⩾", ">=")
                // subindices: x₁ x₂ -> x1 x2 (ejes en R²)
                .replace('₁', '1').replace('₂', '2');
        s = s.replace("**", "^");
        s = aliases(s);
        s = superscripts(s);
        s = roots(s);
        s = bars(s);
        return new Result(name, s.trim(), xy);
    }

    /** Solo la expresion, sin metadatos. */
    public static String exprOf(String raw) {
        return normalize(raw).expr;
    }

    /** true si la expresion usa la variable y como identificador suelto. */
    public static boolean usesY(String expr) {
        if (expr == null) return false;
        int i = 0;
        int n = expr.length();
        while (i < n) {
            char c = expr.charAt(i);
            if (Character.isLetter(c)) {
                int j = i + 1;
                while (j < n && Character.isLetter(expr.charAt(j))) j++;
                if (expr.substring(i, j).equals("y")) return true;
                i = j;
            } else {
                i++;
            }
        }
        return false;
    }

    // ------------------------------------------------------------ texto

    private static String stripAccents(String s) {
        String d = Normalizer.normalize(s, Normalizer.Form.NFD);
        StringBuilder b = new StringBuilder(d.length());
        for (int i = 0; i < d.length(); i++) {
            char c = d.charAt(i);
            if (Character.getType(c) != Character.NON_SPACING_MARK) b.append(c);
        }
        return b.toString();
    }

    /** Minusculas solo ASCII: conserva Γ, π e ∫. */
    private static String asciiLower(String s) {
        StringBuilder b = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            b.append(c >= 'A' && c <= 'Z' ? (char) (c + 32) : c);
        }
        return b.toString();
    }

    private static String aliases(String s) {
        s = s.replaceAll(
                "(?i)\\b(?:arcoseno|arcsen|asen|arcsin)(?=\\s*\\()", "asin");
        s = s.replaceAll(
                "(?i)\\b(?:arcocoseno|arccos)(?=\\s*\\()", "acos");
        s = s.replaceAll(
                "(?i)\\b(?:arcotangente|arctan|atg)(?=\\s*\\()", "atan");
        s = s.replaceAll("(?i)\\b(?:seno|sen)(?=\\s*\\()", "sin");
        s = s.replaceAll("(?i)\\bcoseno(?=\\s*\\()", "cos");
        s = s.replaceAll("(?i)\\b(?:tangente|tg)(?=\\s*\\()", "tan");
        s = s.replaceAll(
                "(?i)\\b(?:logaritmo\\s+natural|log\\s+natural)(?=\\s*\\()", "ln");
        s = s.replaceAll("(?i)\\blogaritmo(?=\\s*\\()", "log");
        s = s.replaceAll("(?i)\\braiz\\s+cuadrada(?=\\s*\\()", "sqrt");
        s = s.replaceAll("(?i)\\bvalor\\s+absoluto(?=\\s*\\()", "abs");
        s = s.replaceAll("(?i)\\bexponencial(?=\\s*\\()", "exp");
        return s;
    }

    // ------------------------------------------------------------ superindices

    private static String superscripts(String s) {
        if (!hasSuperscript(s)) return s;
        StringBuilder b = new StringBuilder(s.length() + 8);
        int i = 0;
        while (i < s.length()) {
            char c = s.charAt(i);
            char mapped = supChar(c);
            if (mapped == 0) {
                b.append(c);
                i++;
                continue;
            }
            StringBuilder run = new StringBuilder();
            int j = i;
            while (j < s.length() && supChar(s.charAt(j)) != 0) {
                run.append(supChar(s.charAt(j)));
                j++;
            }
            if (lastNonSpace(b) != '^') b.append('^');
            b.append(run);
            i = j;
        }
        return b.toString();
    }

    private static boolean hasSuperscript(String s) {
        for (int i = 0; i < s.length(); i++) {
            if (supChar(s.charAt(i)) != 0) return true;
        }
        return false;
    }

    private static char supChar(char c) {
        switch (c) {
            case '⁰': return '0';
            case '¹': return '1';
            case '²': return '2';
            case '³': return '3';
            case '⁴': return '4';
            case '⁵': return '5';
            case '⁶': return '6';
            case '⁷': return '7';
            case '⁸': return '8';
            case '⁹': return '9';
            case '⁻': return '-';
            case '⁺': return '+';
            default: return 0;
        }
    }

    private static char lastNonSpace(StringBuilder b) {
        for (int i = b.length() - 1; i >= 0; i--) {
            char c = b.charAt(i);
            if (c != ' ' && c != '\t') return c;
        }
        return 0;
    }

    // ------------------------------------------------------------ raiz

    private static String roots(String s) {
        if (s.indexOf('√') < 0) return s;
        StringBuilder b = new StringBuilder(s.length() + 16);
        int i = 0;
        while (i < s.length()) {
            char c = s.charAt(i);
            if (c != '√') {
                b.append(c);
                i++;
                continue;
            }
            int start = skipSpaces(s, i + 1);
            int end = primaryEnd(s, start);
            if (end <= start) {
                b.append("sqrt");
                i++;
                continue;
            }
            b.append("sqrt(");
            b.append(s, start, end);
            b.append(')');
            i = end;
        }
        return b.toString();
    }

    /** Final (exclusivo) del primario que sigue a una raiz: x, 2, x^2,
     *  (x+1), sin(x), π... Sin incluir productos implicitos (√2x = √2·x). */
    private static int primaryEnd(String s, int at) {
        int n = s.length();
        int i = skipSpaces(s, at);
        if (i >= n) return i;
        char c = s.charAt(i);
        int j;
        if (c == '(') {
            j = balancedEnd(s, i);
        } else if (c == 'π') {
            j = i + 1;
        } else if (c == 'Γ' || c == '∫') {
            int k = skipSpaces(s, i + 1);
            j = (k < n && s.charAt(k) == '(') ? balancedEnd(s, k) : i + 1;
        } else if (Character.isDigit(c) || c == '.') {
            boolean dot = false;
            j = i;
            while (j < n) {
                char d = s.charAt(j);
                if (Character.isDigit(d)) {
                    j++;
                } else if (d == '.' && !dot) {
                    dot = true;
                    j++;
                } else {
                    break;
                }
            }
        } else if (Character.isLetter(c)) {
            j = i;
            while (j < n && Character.isLetter(s.charAt(j))) j++;
            String id = s.substring(i, j);
            int k = skipSpaces(s, j);
            if (k < n && s.charAt(k) == '(' && isFuncName(id)) {
                j = balancedEnd(s, k);
            }
        } else {
            j = i + 1;
        }
        // factorial postfijo
        int k = skipSpaces(s, j);
        while (k < n && s.charAt(k) == '!') {
            j = k + 1;
            k = skipSpaces(s, j);
        }
        // potencia: √x^2 = sqrt(x^2)
        k = skipSpaces(s, j);
        if (k < n && s.charAt(k) == '^') {
            int e = primaryEnd(s, skipSpaces(s, k + 1));
            j = e > k + 1 ? e : k + 1;
        }
        return j;
    }

    private static int balancedEnd(String s, int open) {
        int depth = 0;
        for (int i = open; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '(') depth++;
            else if (c == ')') {
                depth--;
                if (depth == 0) return i + 1;
            }
        }
        return s.length();
    }

    private static boolean isFuncName(String id) {
        return id.equals("sin") || id.equals("cos") || id.equals("tan")
                || id.equals("asin") || id.equals("acos") || id.equals("atan")
                || id.equals("sqrt") || id.equals("abs") || id.equals("ln")
                || id.equals("log") || id.equals("exp") || id.equals("floor")
                || id.equals("ceil") || id.equals("gamma")
                || id.equals("min") || id.equals("max");
    }

    private static int skipSpaces(String s, int i) {
        while (i < s.length()) {
            char c = s.charAt(i);
            if (c != ' ' && c != '\t' && c != '\n') break;
            i++;
        }
        return i;
    }

    // ------------------------------------------------------------ |x|

    private static String bars(String s) {
        if (s.indexOf('|') < 0) return s;
        StringBuilder b = new StringBuilder(s.length() + 8);
        boolean open = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '|') {
                if (open) {
                    b.append(')');
                    open = false;
                } else {
                    b.append("abs(");
                    open = true;
                }
            } else {
                b.append(c);
            }
        }
        if (open) b.append(')');
        return b.toString();
    }
}
