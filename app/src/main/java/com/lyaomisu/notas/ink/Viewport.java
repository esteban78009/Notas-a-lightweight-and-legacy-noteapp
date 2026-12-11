package com.lyaomisu.notas.ink;

/**
 * Transformacion pantalla<->mundo del lienzo: escala y traslacion.
 * Mundo = coordenadas del lienzo; pantalla = mundo*scale + t.
 * El eje vertical es infinito (hacia abajo); el ancho de la hoja es fijo.
 */
public final class Viewport {

    public static final float MIN_SCALE = 0.3f; // zoom out amplio
    public static final float MAX_SCALE = 4f;

    public float scale = 1f;
    public float tx = 0f;
    public float ty = 0f;
    public float pageW = 1f;
    public float pageH = 1f;
    public float viewW = 1f;
    public float viewH = 1f;

    /** Borde superior visible (debajo de la barra flotante). */
    public float insetTop = 0f;
    /** Si es true no se limita el desplazamiento vertical: lienzo infinito. */
    public boolean infiniteY = true;
    /** Lienzo libre: sin limites en ningun eje (ni horizontal ni hacia arriba). */
    public boolean freeCanvas = false;

    public void setPageSize(float w, float h) {
        pageW = w;
        pageH = h;
    }

    public void setViewSize(float w, float h) {
        viewW = w;
        viewH = h;
    }

    public void setInsetTop(float px) {
        insetTop = Math.max(0f, px);
    }

    /** Zoom manteniendo fijo el punto de pantalla (sx, sy). */
    public void zoomAt(float sx, float sy, float targetScale) {
        float ns = clampScale(targetScale);
        float k = ns / scale;
        tx = sx - (sx - tx) * k;
        ty = sy - (sy - ty) * k;
        scale = ns;
    }

    public void pan(float dx, float dy) {
        tx += dx;
        ty += dy;
    }

    /** Evita perder la hoja horizontalmente y el inicio del lienzo arriba. */
    public void clampTranslation() {
        if (freeCanvas) return; // lienzo libre: se puede explorar en cualquier direccion
        float w = pageW * scale;
        if (w >= viewW) tx = clamp(tx, viewW - w, 0f);
        else tx = (viewW - w) * 0.5f; // hoja centrada al alejar

        if (infiniteY) {
            // Arriba: la primera hoja puede quedar justo bajo la barra superior.
            if (ty > insetTop) ty = insetTop;
            // Abajo no hay limite.
        } else {
            float h = pageH * scale;
            if (h >= viewH) ty = clamp(ty, viewH - h, 0f);
            else ty = clamp(ty, 0f, viewH - h);
        }
    }

    public float worldX(float sx) { return (sx - tx) / scale; }
    public float worldY(float sy) { return (sy - ty) / scale; }

    private static float clampScale(float v) {
        return v < MIN_SCALE ? MIN_SCALE : (v > MAX_SCALE ? MAX_SCALE : v);
    }

    private static float clamp(float v, float a, float b) {
        return v < a ? a : (v > b ? b : v);
    }
}
