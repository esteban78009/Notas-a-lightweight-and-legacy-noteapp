package com.lyaomisu.notas.data;

/**
 * Texto real (editable) colocado en el lienzo. x,y = esquina superior
 * izquierda en coordenadas de mundo; width = ancho de envoltura.
 */
public final class TextItem {

    public static final int FONT_SANS = 0;
    public static final int FONT_SERIF = 1;
    public static final int FONT_MONO = 2;

    public static final int STYLE_NORMAL = 0;
    public static final int STYLE_BOLD = 1;
    public static final int STYLE_ITALIC = 2;
    public static final int STYLE_BOLD_ITALIC = 3;

    public final long id;
    public final String text;
    public final float x, y, width, size;
    public final int color;
    public final int font;
    public final int style;

    public TextItem(long id, String text, float x, float y, float width, float size,
                    int color, int font, int style) {
        this.id = id;
        this.text = text;
        this.x = x;
        this.y = y;
        this.width = width;
        this.size = size;
        this.color = color;
        this.font = font;
        this.style = style;
    }

    public TextItem edited(String newText, float newSize, int newColor,
                           int newFont, int newStyle) {
        return new TextItem(id, newText, x, y, width, newSize, newColor, newFont, newStyle);
    }

    public TextItem moved(float dx, float dy) {
        return new TextItem(id, text, x + dx, y + dy, width, size, color, font, style);
    }

    /** Copia escalada respecto a un ancla fijo: ancho con kx, tamano de fuente
     *  con el promedio de kx/ky (mantiene el texto legible). */
    public TextItem scaled(float ax, float ay, float kx, float ky) {
        float k = (Math.abs(kx) + Math.abs(ky)) * 0.5f;
        return new TextItem(id, text,
                ax + (x - ax) * kx, ay + (y - ay) * ky,
                width * kx, Math.max(6f, size * k), color, font, style);
    }

    public TextItem withId(long newId, float dx, float dy) {
        return new TextItem(newId, text, x + dx, y + dy, width, size, color, font, style);
    }
}
