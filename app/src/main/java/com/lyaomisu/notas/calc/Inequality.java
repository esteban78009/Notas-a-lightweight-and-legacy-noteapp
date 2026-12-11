package com.lyaomisu.notas.calc;

import com.lyaomisu.notas.L10n;
import com.lyaomisu.notas.R;

/**
 * Inecuacion en R²: una relacion "izquierda OP derecha" con OP en
 * &lt;=, &gt;=, &lt; o &gt;. Las variables son x/y (o x1/x2, sinonimos en
 * este modo). Se compila a una funcion d(x,y) = izq - der cuyo signo decide
 * la region sombreada:
 *
 *   izq &lt;= der  ->  d &lt;= 0
 *   izq &gt;= der  ->  d &gt;= 0
 *   izq &lt;  der  ->  d &lt;  0
 *   izq &gt;  der  ->  d &gt;  0
 *
 * El renderizador usa {@link #diff} y {@link #test} por pixel dentro del
 * rango de la grafica. Cero dependencias de Android (probable en escritorio).
 */
public final class Inequality {

    public static final int LE = 0, GE = 1, LT = 2, GT = 3;

    /** Texto normalizado completo, p. ej. "x1+x2<=4". */
    public final String expr;
    public final String left;
    public final String right;
    public final int op;

    private final FunctionParser.Compiled l;
    private final FunctionParser.Compiled r;

    private Inequality(String expr, String left, String right, int op,
                       FunctionParser.Compiled l, FunctionParser.Compiled r) {
        this.expr = expr;
        this.left = left;
        this.right = right;
        this.op = op;
        this.l = l;
        this.r = r;
    }

    /** Compila la inecuacion; lanza IllegalArgumentException con un mensaje
     *  traducible (L10n) listo para el usuario. */
    public static Inequality compile(String raw) {
        String s = MathInput.normalize(raw).expr.trim();
        if (s.isEmpty()) {
            throw new IllegalArgumentException(L10n.str(R.string.err_write_ineq));
        }
        int at = -1;
        int len = 0;
        int op = -1;
        int depth = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '(') depth++;
            else if (c == ')') depth = Math.max(0, depth - 1);
            else if (depth == 0 && (c == '<' || c == '>')) {
                boolean eq = i + 1 < s.length() && s.charAt(i + 1) == '=';
                op = c == '<' ? (eq ? LE : LT) : (eq ? GE : GT);
                at = i;
                len = eq ? 2 : 1;
                break;
            }
        }
        if (at < 0) {
            throw new IllegalArgumentException(
                    L10n.str(R.string.err_missing_relation));
        }
        String left = s.substring(0, at).trim();
        String right = s.substring(at + len).trim();
        if (left.isEmpty() || right.isEmpty()) {
            throw new IllegalArgumentException(L10n.str(R.string.err_missing_side));
        }
        if (indexOfRel(right) >= 0) {
            throw new IllegalArgumentException(
                    L10n.str(R.string.err_one_ineq_per_line));
        }
        FunctionParser.Compiled l;
        FunctionParser.Compiled r;
        try {
            l = FunctionParser.compile(left, true);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(
                    L10n.str(R.string.err_left_side, e.getMessage()));
        }
        try {
            r = FunctionParser.compile(right, true);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(
                    L10n.str(R.string.err_right_side, e.getMessage()));
        }
        return new Inequality(s, left, right, op, l, r);
    }

    /** Mensaje de error listo para la UI, o null si la inecuacion es valida. */
    public static String errorOf(String raw) {
        try {
            compile(raw);
            return null;
        } catch (IllegalArgumentException e) {
            return e.getMessage();
        }
    }

    /** true si el texto contiene un signo de relacion (<, >, <=, >=). */
    public static boolean hasRelation(String s) {
        return s != null && indexOfRel(s) >= 0;
    }

    private static int indexOfRel(String s) {
        int depth = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '(') depth++;
            else if (c == ')') depth = Math.max(0, depth - 1);
            else if (depth == 0 && (c == '<' || c == '>')) return i;
        }
        return -1;
    }

    /** d(x,y) = izquierda - derecha (signo que define la region). */
    public double diff(double x, double y) {
        return l.eval(x, y) - r.eval(x, y);
    }

    /** true si el punto pertenece a la region de la inecuacion. */
    public boolean test(double x, double y) {
        double d = diff(x, y);
        switch (op) {
            case LE: return d <= 0;
            case GE: return d >= 0;
            case LT: return d < 0;
            default: return d > 0;
        }
    }

    /** true si el borde NO se incluye (dibujo punteado). */
    public boolean strict() { return op == LT || op == GT; }

    /** Texto para mostrar: "x1+x2 ≤ 4". */
    public String display() {
        String rel;
        switch (op) {
            case LE: rel = " ≤ "; break;
            case GE: rel = " ≥ "; break;
            case LT: rel = " < "; break;
            default: rel = " > "; break;
        }
        return left + rel + right;
    }
}
