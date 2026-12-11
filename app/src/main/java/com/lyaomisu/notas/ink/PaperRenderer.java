package com.lyaomisu.notas.ink;

import android.graphics.Canvas;
import android.graphics.Paint;

/**
 * Fondos de papel procedurales: se dibujan en coordenadas de mundo, por lo que
 * se repiten infinitamente sin gastar memoria. No dependen del zoom ni de las
 * hojas: el lienzo es continuo.
 *
 * Estilos: liso, rayas, cuadricula, puntos, columnas y rayas con margen.
 */
public final class PaperRenderer {

    public static final int STYLE_BLANK = 0;
    public static final int STYLE_RULED = 1;
    public static final int STYLE_GRID = 2;
    public static final int STYLE_DOTS = 3;
    public static final int STYLE_COLUMNS = 4;
    public static final int STYLE_MARGIN = 5;
    public static final int STYLE_COUNT = 6;

    private final Paint line = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint dot = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint margin = new Paint(Paint.ANTI_ALIAS_FLAG);
    private float[] dots = new float[0];

    public PaperRenderer() {
        line.setStyle(Paint.Style.STROKE);
        dot.setStyle(Paint.Style.FILL);
        margin.setStyle(Paint.Style.STROKE);
    }

    /** Dibuja el fondo visible en coordenadas de mundo. x0 normalmente es 0.
     *  Admite coordenadas negativas (lienzo libre); el llamador recorta. */
    public void draw(Canvas c, int style, float x0, float top, float x1, float bottom,
                     float spacing, float density, boolean dark) {
        if (style == STYLE_BLANK || spacing <= 1f) return;

        int lineColor = dark ? 0x1FFFFFFF : 0x163A3A3A;
        int marginColor = dark ? 0x38B58C86 : 0x30B3423A;
        float dotR = Math.max(1f, 1.15f * density);
        float lineW = Math.max(1f, 0.65f * density);

        line.setColor(lineColor);
        line.setStrokeWidth(lineW);
        dot.setColor(lineColor);

        if (style == STYLE_RULED || style == STYLE_GRID || style == STYLE_MARGIN) {
            float startY = (float) Math.floor(top / spacing) * spacing;
            for (float y = startY; y <= bottom; y += spacing) {
                c.drawLine(x0, y, x1, y, line);
            }
        }
        if (style == STYLE_GRID) {
            float startX = (float) Math.floor(x0 / spacing) * spacing;
            for (float x = startX; x <= x1; x += spacing) {
                c.drawLine(x, top, x, bottom, line);
            }
        }
        if (style == STYLE_COLUMNS) {
            float step = spacing * 2f;
            float startX = (float) Math.floor(x0 / step) * step;
            for (float x = startX; x <= x1; x += step) {
                c.drawLine(x, top, x, bottom, line);
            }
        }
        if (style == STYLE_DOTS) {
            float startX = (float) Math.floor(x0 / spacing) * spacing;
            float startY = (float) Math.floor(top / spacing) * spacing;
            int cols = Math.max(1, (int) Math.ceil((x1 - startX) / spacing) + 1);
            int rows = Math.max(1, (int) Math.ceil((bottom - startY) / spacing) + 1);
            int need = cols * rows * 2;
            if (dots.length < need) dots = new float[need];
            int n = 0;
            for (int r = 0; r < rows; r++) {
                float y = startY + r * spacing;
                for (int col = 0; col < cols; col++) {
                    float x = startX + col * spacing;
                    dots[n++] = x;
                    dots[n++] = y;
                }
            }
            if (n > 0) c.drawPoints(dots, 0, n, dot);
        }
        if (style == STYLE_MARGIN) {
            margin.setColor(marginColor);
            margin.setStrokeWidth(lineW);
            float mx = 56f * density;
            c.drawLine(mx, top, mx, bottom, margin);
        }
    }
}
