package com.lyaomisu.notas.config;

import java.util.ArrayList;
import java.util.List;

/**
 * Estado compartido del lapiz (color, grosor, herramienta, textura).
 * La UI y el lienzo lo leen/escriben a traves de este objeto; cambiar la
 * barra de herramientas o el lienzo no requiere tocar el otro.
 */
public final class PenConfig {

    public static final int TOOL_PEN = 0;
    public static final int TOOL_ERASER = 1;
    public static final int TOOL_LASSO = 2;
    public static final int TOOL_TEXT = 3;
    public static final int TOOL_SHAPE = 4;

    // ---- Acciones configurables (boton del lapiz / botones de la barra) ----
    public static final int ACTION_NONE = 0;
    public static final int ACTION_UNDO = 1;
    public static final int ACTION_REDO = 2;
    public static final int ACTION_PEN = 3;
    public static final int ACTION_ERASER = 4;
    public static final int ACTION_LASSO = 5;
    public static final int ACTION_TEXT = 6;
    public static final int ACTION_SHAPE = 7;
    public static final int ACTION_COLOR = 8;
    public static final int ACTION_SIZE = 9;
    public static final int ACTION_BACKGROUND = 10;
    /** Numero de acciones validas (ACTION_NONE..ACTION_BACKGROUND). */
    public static final int ACTION_COUNT = 11;

    // ---- Formas ----
    public static final int SHAPE_LINE = 0;
    public static final int SHAPE_RECT = 1;
    public static final int SHAPE_ELLIPSE = 2;
    public static final int SHAPE_TRIANGLE = 3;
    /** Conectores de puntos: se tocan puntos y se unen con el estilo elegido. */
    public static final int SHAPE_POLYLINE = 4; // rectas
    public static final int SHAPE_CURVE = 5;    // curva suave

    // ---- Texturas de lapiz (alpha + multiplicador de grosor) ----
    public static final int TEX_PEN = 0;       // pluma solida
    public static final int TEX_PENCIL = 1;    // lapiz: semitransparente
    public static final int TEX_MARKER = 2;    // marcador: ancho y semitransparente
    public static final int TEX_HIGHLIGHT = 3; // resaltador: muy ancho, casi translucido

    public static final int[] TEXTURE_ALPHA = { 255, 225, 140, 90 };
    public static final float[] TEXTURE_WIDTH_MULT = { 1f, 0.8f, 1.7f, 2.8f };

    /** Los 5 colores principales (acceso rapido). */
    public static final int[] PALETTE = new int[] {
            0xFF212121, // negro
            0xFFFFFFFF, // blanco (papel oscuro)
            0xFF1565C0, // azul
            0xFFC62828, // rojo
            0xFF2E7D32, // verde
    };

    /** Paleta completa para el menu de color (incluye los 5 principales). */
    public static final int[] PALETTE_FULL = new int[] {
            0xFF212121, // negro
            0xFFFFFFFF, // blanco
            0xFF1565C0, // azul
            0xFFC62828, // rojo
            0xFF2E7D32, // verde
            0xFFEF6C00, // naranja
            0xFFF9A825, // amarillo
            0xFF6A1B9A, // morado
            0xFFD81B60, // rosa
            0xFF00838F, // teal
            0xFF4E342E, // cafe
            0xFF9E9E9E, // gris
            0xFF283593, // indigo
            0xFF00ACC1, // cyan
            0xFF558B2F, // oliva
            0xFF37474F, // gris azulado
    };

    public interface Listener {
        void onConfigChanged();
    }

    private int tool = TOOL_PEN;
    private int shape = SHAPE_LINE;
    private int color = PALETTE[0];
    private int texture = TEX_PEN;
    private float baseWidthPx = 5f; // grosor base sin textura (ajusta la Activity con la densidad)
    private boolean allowFingerDraw = false; // palm rejection activo por defecto
    private float eraserRadiusPx = 0f; // radio del borrador en px de pantalla; 0 = automatico

    private final List<Listener> listeners = new ArrayList<>();

    public void addListener(Listener l) { listeners.add(l); }
    public void removeListener(Listener l) { listeners.remove(l); }
    private void notifyChanged() {
        for (int i = 0; i < listeners.size(); i++) listeners.get(i).onConfigChanged();
    }

    public int getTool() { return tool; }
    public void setTool(int t) {
        if (tool != t) { tool = t; notifyChanged(); }
    }

    public int getShape() { return shape; }
    public void setShape(int s) {
        if (shape != s) { shape = s; notifyChanged(); }
    }

    public int getColor() { return color; }
    public void setColor(int c) {
        if (color != c) { color = c; notifyChanged(); }
    }

    public int getTexture() { return texture; }
    public void setTexture(int t) {
        if (texture != t) { texture = t; notifyChanged(); }
    }

    /** Grosor efectivo = base * multiplicador de la textura. */
    public float getEffectiveWidthPx() { return baseWidthPx * TEXTURE_WIDTH_MULT[texture]; }

    public float getBaseWidthPx() { return baseWidthPx; }
    public void setBaseWidthPx(float px) {
        if (px != baseWidthPx) { baseWidthPx = px; notifyChanged(); }
    }

    public boolean isAllowFingerDraw() { return allowFingerDraw; }
    public void setAllowFingerDraw(boolean v) { allowFingerDraw = v; }

    /** Radio del borrador en px de pantalla. 0 = automatico (segun el trazo). */
    public float getEraserRadiusPx() { return eraserRadiusPx; }
    public void setEraserRadiusPx(float px) {
        if (px != eraserRadiusPx) { eraserRadiusPx = px; notifyChanged(); }
    }
}