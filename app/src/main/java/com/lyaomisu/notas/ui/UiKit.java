package com.lyaomisu.notas.ui;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * Tokens y ayudas visuales del sistema "Tinta".
 * Paleta calida de papel, superficie flotante y un acento verde tinta.
 * Todo se dibuja con ShapeDrawable/vectoriales nativos: cero dependencias.
 */
public final class UiKit {

    private UiKit() {}

    // ---------------------------------------------------------------- tokens
    public static int paper(boolean dark)      { return dark ? 0xFF16181A : 0xFFFBF9F4; }
    public static int surface(boolean dark)    { return dark ? 0xF2232629 : 0xFAFFFFFF; }
    public static int surfaceSolid(boolean d)  { return d ? 0xFF232629 : 0xFFFFFFFF; }
    public static int onSurface(boolean dark)  { return dark ? 0xFFECEAE4 : 0xFF26282B; }
    public static int soft(boolean dark)       { return dark ? 0xFF9BA0A6 : 0xFF6B6F76; }
    public static int accent(boolean dark)     { return dark ? 0xFF8FC3C4 : 0xFF2E5E63; }
    public static int accentSoft(boolean dark) { return dark ? 0xFF2A3B3C : 0xFFDCE9E8; }
    public static int danger(boolean dark)     { return dark ? 0xFFE08A84 : 0xFFB3423A; }
    public static int outline(boolean dark)    { return dark ? 0xFF34383C : 0xFFE6E1D8; }

    // ---------------------------------------------------------------- medidas
    public static int dp(Context c, float v) {
        return Math.round(v * c.getResources().getDisplayMetrics().density);
    }

    /**
     * Pantalla completa inmersiva: oculta barra de estado (con bateria) y de
     * navegacion. Hay que aplicarla a CADA ventana (activity y cada dialogo),
     * porque al mostrarse un dialogo su ventana toma el foco y la barra
     * reaparece si la ventana del dialogo no lleva los flags.
     */
    public static void immersive(Window w) {
        if (w == null) return;
        w.getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                        | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
    }

    // ---------------------------------------------------------------- dibujos
    public static GradientDrawable roundRect(int color, float radiusPx) {
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.RECTANGLE);
        d.setColor(color);
        d.setCornerRadius(radiusPx);
        return d;
    }

    public static GradientDrawable circle(int color) {
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.OVAL);
        d.setColor(color);
        return d;
    }

    public static Drawable rippleBorderless(Context c) {
        TypedValue tv = new TypedValue();
        c.getTheme().resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, tv, true);
        return tv.resourceId != 0 ? c.getDrawable(tv.resourceId) : null;
    }

    public static RippleDrawable rippleCircle(int rippleColor, int contentColor) {
        return new RippleDrawable(ColorStateList.valueOf(rippleColor),
                contentColor == 0 ? null : circle(contentColor), null);
    }

    // ---------------------------------------------------------------- vistas
    public static ImageButton iconButton(Context c, int iconRes, float sizeDp) {
        ImageButton b = new ImageButton(c);
        b.setImageResource(iconRes);
        b.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        b.setBackground(null);
        b.setForeground(rippleBorderless(c));
        int s = dp(c, sizeDp);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(s, s);
        b.setLayoutParams(lp);
        return b;
    }

    public static void tint(ImageView v, int color) {
        v.setImageTintList(ColorStateList.valueOf(color));
    }

    public static TextView text(Context c, CharSequence s, float sp, int color, boolean serif) {
        TextView t = new TextView(c);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        t.setTypeface(serif ? Typeface.create("serif", Typeface.NORMAL)
                : Typeface.create("sans-serif", Typeface.NORMAL));
        t.setIncludeFontPadding(false);
        return t;
    }

    /** Fila de menu: icono + texto, con ripple, 48dp de alto. */
    public static LinearLayout menuRow(Context c, int iconRes, String label,
                                       int textColor, int iconColor) {
        LinearLayout row = new LinearLayout(c);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(c, 18), 0, dp(c, 18), 0);
        row.setBackground(rippleBorderless(c));
        row.setMinimumHeight(dp(c, 50));
        row.setClickable(true);
        ImageView ic = new ImageView(c);
        ic.setImageResource(iconRes);
        tint(ic, iconColor);
        LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(dp(c, 21), dp(c, 21));
        ilp.setMarginEnd(dp(c, 14));
        row.addView(ic, ilp);
        TextView t = text(c, label, 15f, textColor, false);
        row.addView(t, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        return row;
    }

    public static View divider(Context c, int color) {
        View v = new View(c);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, Math.max(1, dp(c, 0.7f)));
        lp.topMargin = dp(c, 6);
        lp.bottomMargin = dp(c, 6);
        lp.leftMargin = dp(c, 18);
        lp.rightMargin = dp(c, 18);
        v.setLayoutParams(lp);
        v.setBackgroundColor(color);
        return v;
    }
}
