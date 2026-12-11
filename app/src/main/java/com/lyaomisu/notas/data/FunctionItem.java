package com.lyaomisu.notas.data;

/**
 * Funcion graficada en el lienzo. Tres modos:
 *  - MODE_CURVE: f(x) -> curva muestreada en el plano comun.
 *  - MODE_IMPLICIT: f(x,y) -> superficie 3D z = f(x,y).
 *  - MODE_INEQ: inecuacion en R² ("x1+x2<=4") -> region sombreada.
 * Para la superficie hay controles de vista: yaw (rotacion alrededor del
 * eje z, grados), elev (inclinacion de la camara, -90 abajo .. 90 arriba)
 * y style (solida / malla / ambas).
 * Modelo inmutable como {@link TextItem}: las ediciones crean una copia.
 */
public final class FunctionItem {

    public static final int MODE_CURVE = 0;
    public static final int MODE_IMPLICIT = 1;
    public static final int MODE_INEQ = 2;

    /** Estilos de la superficie 3D. */
    public static final int STYLE_SOLID = 0;
    public static final int STYLE_MESH = 1;
    public static final int STYLE_BOTH = 2;

    /** Vista por defecto: isometrica suave, solida. */
    public static final float DEF_YAW = 45f;
    public static final float DEF_ELEV = 32f;

    public final long id;
    public final String expr;
    public final int mode;
    public final int color;
    public final float yaw;
    public final float elev;
    public final int style;

    public FunctionItem(long id, String expr, int mode, int color) {
        this(id, expr, mode, color, DEF_YAW, DEF_ELEV, STYLE_SOLID);
    }

    public FunctionItem(long id, String expr, int mode, int color,
                        float yaw, float elev, int style) {
        this.id = id;
        this.expr = expr;
        this.mode = mode;
        this.color = color;
        this.yaw = yaw;
        this.elev = elev;
        this.style = style;
    }

    public FunctionItem edited(String newExpr, int newMode, int newColor) {
        return new FunctionItem(id, newExpr, newMode, newColor, yaw, elev, style);
    }

    public FunctionItem edited(String newExpr, int newMode, int newColor,
                               float newYaw, float newElev, int newStyle) {
        return new FunctionItem(id, newExpr, newMode, newColor,
                newYaw, newElev, newStyle);
    }
}