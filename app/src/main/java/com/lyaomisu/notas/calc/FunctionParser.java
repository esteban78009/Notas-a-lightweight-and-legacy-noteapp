package com.lyaomisu.notas.calc;

import com.lyaomisu.notas.L10n;
import com.lyaomisu.notas.R;

/**
 * Parser de expresiones matematicas (descenso recursivo, cero dependencias
 * externas; los mensajes de error se traducen con L10n).
 * Compila un texto como "sin(x)*x^2 + 3" a un arbol evaluable reutilizable.
 *
 *  - Variables: x siempre; y solo cuando allowY (modo f(x,y)).
 *  - Constantes: pi, e, π (simbolo).
 *  - Funciones: sin cos tan asin acos atan sqrt abs ln log exp floor ceil
 *    gamma (una o dos variables; min/max aceptan dos argumentos).
 *  - Extras: factorial postfix n! (= Gamma(n+1)), Γ(x) = gamma(x),
 *    integral ∫(f, a, b) por Simpson (los limites pueden depender de x).
 *  - Operadores: + - * / ^ (potencia derecha asociativa), × ÷ − como
 *    alternativas ASCII, y multiplicacion implicita (2x, 3sin(x), x y,
 *    (x+1)(x-1)).
 *
 * Los errores lanzan IllegalArgumentException con mensajes traducibles
 * (viven en strings.xml, via L10n), listos para mostrar al usuario.
 */
public final class FunctionParser {

    /** Expresion compilada y evaluable (inmutable: segura en cualquier hilo). */
    public interface Compiled {
        double eval(double x, double y);
    }

    private static final String[] FUNCS = {
            "sin", "cos", "tan", "asin", "acos", "atan",
            "sqrt", "abs", "ln", "log", "exp", "floor", "ceil", "gamma",
    };

    private final String src;
    private final boolean allowY;
    private int pos;
    private char ch; // 0 = fin de texto

    private FunctionParser(String s, boolean allowY) {
        src = s;
        this.allowY = allowY;
        pos = -1; // advance() pasa a pos=0 y lee el PRIMER caracter
        advance();
    }

    /** Compila la expresion; lanza IllegalArgumentException si hay error. */
    public static Compiled compile(String expr, boolean allowY) {
        if (expr == null || expr.trim().isEmpty()) {
            throw new IllegalArgumentException(L10n.str(R.string.err_write_expr));
        }
        if (expr.length() > 300) {
            throw new IllegalArgumentException(L10n.str(R.string.err_expr_too_long));
        }
        FunctionParser p = new FunctionParser(expr, allowY);
        Node root = p.parseExpr();
        p.skipSpaces();
        if (p.ch != 0) {
            throw new IllegalArgumentException(
                    L10n.str(R.string.err_unexpected_symbol, String.valueOf(p.ch)));
        }
        final Node r = root;
        return new Compiled() {
            @Override public double eval(double x, double y) { return r.eval(x, y); }
        };
    }

    /** null si la expresion es valida; si no, el mensaje de error. */
    public static String errorOf(String expr, boolean allowY) {
        try {
            compile(expr, allowY);
            return null;
        } catch (IllegalArgumentException e) {
            return e.getMessage();
        }
    }

    // ---------------------------------------------------------------- lexer

    private void advance() {
        pos++;
        ch = pos < src.length() ? src.charAt(pos) : 0;
    }

    private void skipSpaces() {
        while (ch == ' ' || ch == '\t' || ch == '\n') advance();
    }

    private static boolean isDigit(char c) { return c >= '0' && c <= '9'; }
    private static boolean isAlpha(char c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z');
    }
    private static boolean startsFactor(char c) {
        return isDigit(c) || isAlpha(c) || c == '(' || c == 'π' || c == 'Γ' || c == '∫';
    }

    // ---------------------------------------------------------------- gramatica
    // expr   := term { ('+'|'-') term }
    // term   := factor { ('*'|'/') factor | factor }   (ultimo caso: implícita)
    // factor := ('+'|'-') factor | power
    // power  := primary [ '^' factor ]                (derecha asociativa)
    // primary:= numero | variable | constante | func '(' expr {',' expr} ')'
    //          | '(' expr ')'

    private Node parseExpr() {
        Node n = parseTerm();
        while (true) {
            skipSpaces();
            if (ch == '+') { advance(); n = bin(Node.ADD, n, parseTerm()); }
            else if (ch == '-' || ch == '−') { advance(); n = bin(Node.SUB, n, parseTerm()); }
            else break;
        }
        return n;
    }

    private Node parseTerm() {
        Node n = parseFactor();
        while (true) {
            skipSpaces();
            char c = ch;
            if (c == '*' || c == '×' || c == '·') { advance(); n = bin(Node.MUL, n, parseFactor()); }
            else if (c == '/' || c == '÷') { advance(); n = bin(Node.DIV, n, parseFactor()); }
            else if (startsFactor(c)) {
                // multiplicacion implicita: 2x, x y, 3sin(x), (x+1)(x-1)
                n = bin(Node.MUL, n, parseFactor());
            } else break;
        }
        return n;
    }

    private Node parseFactor() {
        skipSpaces();
        if (ch == '-' || ch == '−') { advance(); return Node.neg(parseFactor()); }
        if (ch == '+') { advance(); return parseFactor(); }
        return parsePower();
    }

    private Node parsePower() {
        Node base = parsePrimary();
        skipSpaces();
        if (ch == '^') {
            advance();
            return bin(Node.POW, base, parseFactor());
        }
        return base;
    }

    private Node parsePrimary() {
        skipSpaces();
        if (ch == 0) throw new IllegalArgumentException(
                L10n.str(R.string.err_missing_part));
        Node n;
        if (ch == '(') {
            advance();
            n = parseExpr();
            skipSpaces();
            if (ch != ')') throw new IllegalArgumentException(L10n.str(R.string.err_unclosed_paren));
            advance();
        } else if (isDigit(ch) || ch == '.') {
            n = parseNumber();
        } else if (isAlpha(ch)) {
            n = parseIdentifier();
        } else if (ch == 'π') {
            advance();
            n = new NodeConst(Math.PI);
        } else if (ch == 'Γ') { // gamma(x), misma funcion que gamma()
            advance();
            n = parseGammaCall();
        } else if (ch == '∫') { // integral(expr, a, b)
            advance();
            n = parseIntegralCall();
        } else {
            throw new IllegalArgumentException(
                    L10n.str(R.string.err_unexpected_symbol, String.valueOf(ch)));
        }
        // factorial postfix: x!, (x+1)!, sin(x)!  (n! = Gamma(n+1))
        skipSpaces();
        while (ch == '!') {
            advance();
            n = new NodeFact(n);
            skipSpaces();
        }
        return n;
    }

    /** Gamma despues de un symbolo Γ: exige parentesis. */
    private Node parseGammaCall() {
        skipSpaces();
        if (ch != '(') throw new IllegalArgumentException(
                L10n.str(R.string.err_missing_paren_gamma));
        advance();
        Node a = parseExpr();
        skipSpaces();
        if (ch != ')') throw new IllegalArgumentException(L10n.str(R.string.err_unclosed_paren));
        advance();
        return new NodeFunc(13, a); // 13 = gamma en FUNCS
    }

    /** Integral despues de ∫: integral(expr, desde, hasta). */
    private Node parseIntegralCall() {
        skipSpaces();
        if (ch != '(') throw new IllegalArgumentException(
                L10n.str(R.string.err_missing_paren_integral));
        advance();
        Node a = parseExpr();
        skipSpaces();
        if (ch != ',') throw new IllegalArgumentException(L10n.str(R.string.err_integral_args));
        advance();
        Node b = parseExpr();
        skipSpaces();
        if (ch != ',') throw new IllegalArgumentException(L10n.str(R.string.err_integral_args));
        advance();
        Node c = parseExpr();
        skipSpaces();
        if (ch != ')') throw new IllegalArgumentException(L10n.str(R.string.err_unclosed_paren));
        advance();
        return new NodeIntegral(a, b, c);
    }

    private Node parseNumber() {
        int start = pos;
        boolean dot = false;
        while (isDigit(ch) || (ch == '.' && !dot)) {
            if (ch == '.') dot = true;
            advance();
        }
        String num = src.substring(start, pos);
        if (num.equals(".")) {
            throw new IllegalArgumentException(L10n.str(R.string.err_bad_number));
        }
        return new NodeConst(Double.parseDouble(num));
    }

    private Node parseIdentifier() {
        int start = pos;
        while (isAlpha(ch)) advance();
        String id = src.substring(start, pos);
        if (id.equals("x")) {
            // En modo R² (f(x,y) e inecuaciones) x1/x2 son los dos ejes.
            // Sin allowY, "x1" sigue siendo x·1 (multiplicacion implicita).
            if (allowY && (ch == '1' || ch == '2')) {
                boolean second = ch == '2';
                advance();
                return second ? Node.Y : Node.X;
            }
            return Node.X;
        }
        if (id.equals("y")) {
            if (!allowY) {
                throw new IllegalArgumentException(L10n.str(R.string.err_y_only_fxy));
            }
            return Node.Y;
        }
        if (id.equals("pi")) return new NodeConst(Math.PI);
        if (id.equals("e")) return new NodeConst(Math.E);
        if (id.equals("min") || id.equals("max")) {
            skipSpaces();
            if (ch != '(') throw new IllegalArgumentException(L10n.str(R.string.err_missing_paren_after, id));
            advance();
            Node a = parseExpr();
            skipSpaces();
            if (ch != ',') throw new IllegalArgumentException(
                    L10n.str(R.string.err_needs_two_args, id));
            advance();
            Node b = parseExpr();
            skipSpaces();
            if (ch != ')') throw new IllegalArgumentException(L10n.str(R.string.err_unclosed_paren));
            advance();
            return new NodeMinMax(id.equals("min"), a, b);
        }
        int fn = -1;
        for (int i = 0; i < FUNCS.length; i++) {
            if (FUNCS[i].equals(id)) { fn = i; break; }
        }
        if (fn < 0) throw new IllegalArgumentException(
                L10n.str(R.string.err_unknown_id, id));
        skipSpaces();
        if (ch != '(') throw new IllegalArgumentException(L10n.str(R.string.err_missing_paren_after, id));
        advance();
        Node a = parseExpr();
        skipSpaces();
        if (ch != ')') throw new IllegalArgumentException(L10n.str(R.string.err_unclosed_paren));
        advance();
        return new NodeFunc(fn, a);
    }

    private static Node bin(int op, Node a, Node b) {
        Node n = new NodeBin(op, a, b);
        n.usesY = a.usesY || b.usesY;
        return n;
    }

    // ---------------------------------------------------------------- arbol

    private abstract static class Node {
        static final int ADD = 0, SUB = 1, MUL = 2, DIV = 3, POW = 4;
        static final Node X = new NodeVar(0);
        static final Node Y = new NodeVar(1);

        boolean usesY;
        abstract double eval(double x, double y);

        static Node neg(Node inner) {
            NodeBin n = new NodeBin(SUB, new NodeConst(0), inner);
            n.usesY = inner.usesY;
            return n;
        }

        static double apply(int fn, double a) {
            switch (fn) {
                case 0: return Math.sin(a);
                case 1: return Math.cos(a);
                case 2: return Math.tan(a);
                case 3: return Math.asin(a);
                case 4: return Math.acos(a);
                case 5: return Math.atan(a);
                case 6: return Math.sqrt(a);
                case 7: return Math.abs(a);
                case 8: return Math.log(a);      // ln
                case 9: return Math.log10(a);    // log
                case 10: return Math.exp(a);
                case 11: return Math.floor(a);
                case 12: return Math.ceil(a);
                case 13: return gamma(a);
                default: return Double.NaN;
            }
        }

        // Aproximacion de Lanczos (g=7) para Gamma(z), valida z >= 0.5.
        // Para z < 0.5 se usa la reflexion: Gamma(z) = pi / (sen(pi z) * Gamma(1-z)).
        private static final double[] LANCZOS = {
                0.99999999999980993,
                676.5203681218851, -1259.1392167224028,
                771.32342877765313, -176.61502916214059,
                12.507343278686905, -0.13857109526572012,
                9.9843695780195716e-6, 1.5056327351493116e-7,
        };

        static double gamma(double z) {
            if (z < 0.5) {
                return Math.PI / (Math.sin(Math.PI * z) * gamma(1 - z));
            }
            z -= 1;
            double x = LANCZOS[0];
            for (int i = 1; i < LANCZOS.length; i++) x += LANCZOS[i] / (z + i);
            double t = z + 7.5; // g + 0.5 con g = 7
            return Math.sqrt(2 * Math.PI) * Math.pow(t, z + 0.5) * Math.exp(-t) * x;
        }

        /** Factorial extendido: n! = Gamma(n+1) (enteros >= 0 dan el clasico). */
        static double fact(double n) { return gamma(n + 1); }
    }

    private static final class NodeConst extends Node {
        private final double v;
        NodeConst(double v) { this.v = v; }
        @Override double eval(double x, double y) { return v; }
    }

    private static final class NodeVar extends Node {
        private final int which;
        NodeVar(int which) { this.which = which; usesY = which == 1; }
        @Override double eval(double x, double y) { return which == 0 ? x : y; }
    }

    private static final class NodeBin extends Node {
        private final int op;
        private final Node a, b;
        NodeBin(int op, Node a, Node b) { this.op = op; this.a = a; this.b = b; }
        @Override double eval(double x, double y) {
            double va = a.eval(x, y), vb = b.eval(x, y);
            switch (op) {
                case ADD: return va + vb;
                case SUB: return va - vb;
                case MUL: return va * vb;
                case DIV: return va / vb;
                default: return Math.pow(va, vb);
            }
        }
    }

    private static final class NodeFunc extends Node {
        private final int fn;
        private final Node a;
        NodeFunc(int fn, Node a) { this.fn = fn; this.a = a; usesY = a.usesY; }
        @Override double eval(double x, double y) { return Node.apply(fn, a.eval(x, y)); }
    }

    private static final class NodeMinMax extends Node {
        private final boolean min;
        private final Node a, b;
        NodeMinMax(boolean min, Node a, Node b) {
            this.min = min; this.a = a; this.b = b;
            usesY = a.usesY || b.usesY;
        }
        @Override double eval(double x, double y) {
            double va = a.eval(x, y), vb = b.eval(x, y);
            return min ? Math.min(va, vb) : Math.max(va, vb);
        }
    }

    /** Factorial postfix: x! = Gamma(x+1). */
    private static final class NodeFact extends Node {
        private final Node a;
        NodeFact(Node a) { this.a = a; usesY = a.usesY; }
        @Override double eval(double x, double y) { return Node.fact(a.eval(x, y)); }
    }

    /** Integral definida numerica (Simpson): ∫(f, a, b); a y b pueden
     *  depender de x, de modo que ∫(t^2, 0, x) se grafca como funcion de x. */
    private static final class NodeIntegral extends Node {
        private final Node f, a, b;
        NodeIntegral(Node f, Node a, Node b) {
            this.f = f; this.a = a; this.b = b;
            usesY = f.usesY || a.usesY || b.usesY;
        }
        @Override double eval(double x, double y) {
            double lo = a.eval(x, y), hi = b.eval(x, y);
            if (lo > hi) { double t = lo; lo = hi; hi = t; }
            final int n = 64; // intervals pares para Simpson
            double h = (hi - lo) / n;
            double s = f.eval(lo, y) + f.eval(hi, y);
            for (int i = 1; i < n; i++) {
                s += (i % 2 == 0 ? 2.0 : 4.0) * f.eval(lo + i * h, y);
            }
            return s * h / 3.0;
        }
    }
}
