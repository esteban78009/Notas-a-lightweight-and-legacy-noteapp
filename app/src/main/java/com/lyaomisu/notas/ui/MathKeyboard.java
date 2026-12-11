package com.lyaomisu.notas.ui;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.drawable.RippleDrawable;
import android.text.Editable;
import android.view.Gravity;
import android.view.View;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * Teclado matematico propio para la graficadora (cero dependencias, sin el IME
 * del sistema). Inserta tokens en el campo activo del dialogo, en la cursor o
 * reemplazando la seleccion.
 *
 *  - Modo expresion: panel de calculo tipo calculadora (digitos y operadores)
 *    a la izquierda y panel de funciones a la derecha (sin, cos, tan, asin,
 *    sqrt, ln, log, exp, abs, min, max, gamma, integral), mas una tira inferior
 *    con constantes y atajos (pi, e, x, y, ^, x!, e^x, 1/x ...).
 *  - Modo numerico (dialogo de rango): calculadora basica + chips de valores
 *    frecuentes (10, -10, 0.5, 2pi, pi/2, ...).
 *
 * Los parentesis y las funciones se insertan ya cerrados con la cursor dentro;
 * borrar un "()" lo elimina par completo.
 */
public final class MathKeyboard extends LinearLayout {

    /** El dialogo entrega el campo con foco y avisa tras cada insercion. */
    public interface Field {
        EditText target();
        void onInput();
    }

    private static final String BS = "⌫";

    // panel izquierdo: digitos + operadores (tipo calculadora)
    private static final String[][] CALC_KEYS = {
            { "7", "8", "9", BS },
            { "4", "5", "6", "+" },
            { "1", "2", "3", "−" },
            { "0", ".", "(", ")" },
            { "x", "y", "^", "," },
    };

    // panel derecho: funciones (se insertan con () ya cerradas)
    private static final String[][] FN_KEYS = {
            { "sin", "cos", "tan" },
            { "asin", "acos", "atan" },
            { "sqrt", "ln", "log" },
            { "exp", "abs", "min" },
            { "max", "Γ", "∫" },
    };

    // tira inferior: constantes, flechas de cursor y atajos completos
    private static final String[] STRIP_KEYS = {
            "π", "e", "←", "→", "×", "÷", "≤", "≥", "<", ">", "!", "x!", "e^x", "1/x",
    };

    // modo numerico: calculadora basica (4 filas)
    private static final String[][] NUM_KEYS = {
            { "7", "8", "9", BS },
            { "4", "5", "6", "+" },
            { "1", "2", "3", "−" },
            { "0", ".", "π", "e" },
    };

    // modo numerico: flechas de cursor + valores frecuentes
    private static final String[] NUM_CHIPS = {
            "←", "→", "10", "−10", "0.5", "2π", "π/2", "π/4", "e", "e/2", "100",
    };

    private static final int KEY_H_DP = 36;

    private final boolean dark;
    private final Field field;

    public MathKeyboard(Context c, boolean dark, Field field, boolean numeric) {
        super(c);
        this.dark = dark;
        this.field = field;
        setOrientation(VERTICAL);
        setPadding(UiKit.dp(c, 4), UiKit.dp(c, 6), UiKit.dp(c, 4), UiKit.dp(c, 2));
        setBackground(UiKit.roundRect(dark ? 0xFF1E2124 : 0xFFF3F0E8,
                UiKit.dp(c, 14)));

        if (numeric) {
            addView(keyPanel(NUM_KEYS, 1f, 16f, false), rowLp(0));
            addView(chipRow(NUM_CHIPS), rowLp(UiKit.dp(c, 2)));
        } else {
            // calculadora a la izquierda, funciones al lado
            LinearLayout split = new LinearLayout(c);
            split.setOrientation(HORIZONTAL);
            split.addView(keyPanel(CALC_KEYS, 1.12f, 16f, false),
                    new LinearLayout.LayoutParams(0,
                            LayoutParams.WRAP_CONTENT, 1.12f));
            View gap = new View(c);
            gap.setLayoutParams(new LinearLayout.LayoutParams(
                    UiKit.dp(c, 4), 1));
            split.addView(gap);
            split.addView(keyPanel(FN_KEYS, 1f, 13.5f, true),
                    new LinearLayout.LayoutParams(0,
                            LayoutParams.WRAP_CONTENT, 1f));
            addView(split, rowLp(0));
            // tira inferior de constantes y atajos
            LinearLayout strip = new LinearLayout(c);
            strip.setOrientation(HORIZONTAL);
            for (String s : STRIP_KEYS) {
                TextView t = chip(s);
                t.setTextSize(13f);
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                        0, UiKit.dp(c, KEY_H_DP), 1f);
                lp.setMargins(UiKit.dp(c, 2), UiKit.dp(c, 2),
                        UiKit.dp(c, 2), UiKit.dp(c, 2));
                t.setLayoutParams(lp);
                strip.addView(t);
            }
            addView(strip, rowLp(UiKit.dp(c, 2)));
        }
    }

    // ---------------------------------------------------------------- armar

    private LinearLayout.LayoutParams rowLp(int topMargin) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
        lp.topMargin = topMargin;
        return lp;
    }

    /** Panel de teclas: filas con celdas de igual peso. */
    private LinearLayout keyPanel(String[][] rows, float unusedWeight,
                                  float textSize, boolean accentKeys) {
        Context c = getContext();
        LinearLayout p = new LinearLayout(c);
        p.setOrientation(VERTICAL);
        for (String[] row : rows) {
            LinearLayout r = new LinearLayout(c);
            r.setOrientation(HORIZONTAL);
            for (String s : row) {
                TextView t = UiKit.text(c, s, textSize,
                        accentKeys ? UiKit.accent(dark)
                                : UiKit.onSurface(dark), false);
                t.setGravity(Gravity.CENTER);
                t.setSingleLine(true);
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                        0, UiKit.dp(c, KEY_H_DP), 1f);
                lp.setMargins(UiKit.dp(c, 2), UiKit.dp(c, 2),
                        UiKit.dp(c, 2), UiKit.dp(c, 2));
                t.setLayoutParams(lp);
                t.setFocusable(false);
                int bg = dark ? 0xFF2E3236 : 0xFFEFECE3;
                if (accentKeys) bg = dark ? 0xFF26393A : 0xFFD8E6E5;
                t.setBackground(ripple(bg));
                t.setOnClickListener(v -> onKey(s));
                r.addView(t);
            }
            LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                    LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
            rlp.topMargin = UiKit.dp(c, 2);
            r.setLayoutParams(rlp);
            p.addView(r);
        }
        return p;
    }

    private View chipRow(String[] labels) {
        Context c = getContext();
        HorizontalScrollView hsv = new HorizontalScrollView(c);
        hsv.setHorizontalScrollBarEnabled(false);
        LinearLayout row = new LinearLayout(c);
        row.setOrientation(HORIZONTAL);
        row.setPadding(UiKit.dp(c, 2), 0, UiKit.dp(c, 2), 0);
        for (String s : labels) row.addView(chip(s));
        hsv.addView(row);
        return hsv;
    }

    private TextView chip(String label) {
        Context c = getContext();
        TextView t = UiKit.text(c, label, 12.5f, UiKit.accent(dark), false);
        t.setGravity(Gravity.CENTER);
        t.setSingleLine(true);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LayoutParams.WRAP_CONTENT, UiKit.dp(c, 30));
        lp.setMargins(UiKit.dp(c, 2), UiKit.dp(c, 2), UiKit.dp(c, 2),
                UiKit.dp(c, 2));
        t.setLayoutParams(lp);
        t.setPadding(UiKit.dp(c, 10), 0, UiKit.dp(c, 10), 0);
        t.setFocusable(false);
        int bg = dark ? 0xFF26393A : 0xFFD8E6E5;
        t.setBackground(ripple(bg));
        t.setOnClickListener(v -> onKey(label));
        return t;
    }

    private RippleDrawable ripple(int bgColor) {
        int rip = dark ? 0x33FFFFFF : 0x22000000;
        return new RippleDrawable(ColorStateList.valueOf(rip),
                UiKit.roundRect(bgColor, UiKit.dp(getContext(), 9)), null);
    }

    // ---------------------------------------------------------------- logica

    private void onKey(String label) {
        EditText e = field.target();
        if (e == null) return;
        Editable ed = e.getText();
        int s = Math.max(0, e.getSelectionStart());
        int t = Math.max(0, e.getSelectionEnd());
        if (s > t) { int tmp = s; s = t; t = tmp; }
        if ("←".equals(label) || "→".equals(label)) {
            // mover la cursor sin alterar el texto (con selección, colapsa al
            // borde hacia donde apuntas); el campo se desplaza para que la
            // cursor siempre sea visible
            boolean left = "←".equals(label);
            int pos = s == t
                    ? Math.max(0, Math.min(ed.length(), s + (left ? -1 : 1)))
                    : (left ? s : t);
            e.setSelection(pos);
            e.bringPointIntoView(pos);
            e.requestFocus();
            return;
        }
        if (BS.equals(label)) {
            if (s == t) {
                if (s > 0) {
                    char prev = ed.charAt(s - 1);
                    if (prev == '(' && s < ed.length() && ed.charAt(s) == ')') {
                        ed.delete(s - 1, s + 1); // par auto-cerrado completo
                    } else {
                        ed.delete(s - 1, s);
                    }
                }
            } else {
                ed.delete(s, t);
            }
        } else {
            String ins = label;
            int cursor = label.length();
            if ("(".equals(label)) {
                ins = "()";
                cursor = 1;
            } else if (isFunc(label)) {
                if ("∫".equals(label)) {
                    ins = "∫(,,)"; // integral(f, desde, hasta)
                    cursor = 2;
                } else {
                    ins = label + "()";
                    cursor = label.length() + 1;
                }
            }
            ed.replace(s, t, ins);
            int pos = s + cursor;
            e.setSelection(pos);
            // desplaza el texto horizontalmente para que la cursor nunca se
            // salga del campo: siempre se ve donde se esta escribiendo. Si el
            // layout esta sucio, el TextView difiere el scroll hasta el
            // siguiente onLayout (comportamiento de API 23).
            e.bringPointIntoView(pos);
        }
        e.requestFocus();
        field.onInput();
    }

    private static boolean isFunc(String label) {
        for (String[] row : FN_KEYS) {
            for (String f : row) {
                if (f.equals(label)) return true;
            }
        }
        return false;
    }
}