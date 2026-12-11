package com.lyaomisu.notas.ink;

/**
 * Trazo inmutable ya comprometido: arreglo exacto de triples (x, y, presion),
 * color ARGB, grosor base en pixels (a presion = 1) y textura de lapiz.
 * Al ser inmutable, copiar referencias para deshacer/esborrar es barato.
 * Incluye bounds precalculados para filtrar por hoja en O(1).
 */
public final class Stroke {

    public final float[] pts; // [x0,y0,p0, x1,y1,p1, ...] tamano exacto
    public final int color;
    public final float width;
    public final int texture; // PenConfig.TEX_*

    public final float minX, minY, maxX, maxY;

    /** Marca de render (dedup en el dibujo directo). No es parte del estado
     *  del trazo ni se serializa. */
    public long renderStamp;

    /** Copia los primeros count puntos del buffer scratch en un arreglo exacto. */
    public Stroke(PointBuffer src, int color, float width, int texture) {
        int n = src.count;
        this.pts = new float[n * 3];
        System.arraycopy(src.data, 0, this.pts, 0, n * 3);
        this.color = color;
        this.width = width;
        this.texture = texture;
        float[] b = bounds(this.pts);
        this.minX = b[0]; this.minY = b[1]; this.maxX = b[2]; this.maxY = b[3];
    }

    /** Copia directa de un arreglo ya compacto (usado por el borrador al dividir trazos). */
    public Stroke(float[] ptsExact, int color, float width, int texture) {
        this.pts = ptsExact;
        this.color = color;
        this.width = width;
        this.texture = texture;
        float[] b = bounds(ptsExact);
        this.minX = b[0]; this.minY = b[1]; this.maxX = b[2]; this.maxY = b[3];
    }

    public int pointCount() {
        return pts.length / 3;
    }

    /** Copia desplazada (mover seleccion con el lazo). */
    public Stroke translated(float dx, float dy) {
        float[] copy = new float[pts.length];
        for (int i = 0; i + 2 < pts.length; i += 3) {
            copy[i] = pts[i] + dx;
            copy[i + 1] = pts[i + 1] + dy;
            copy[i + 2] = pts[i + 2];
        }
        return new Stroke(copy, color, width, texture);
    }

    /** Copia escalada respecto a un ancla fijo (redimensionar con lazo). */
    public Stroke scaled(float ax, float ay, float kx, float ky) {
        float[] copy = new float[pts.length];
        for (int i = 0; i + 2 < pts.length; i += 3) {
            copy[i] = ax + (pts[i] - ax) * kx;
            copy[i + 1] = ay + (pts[i + 1] - ay) * ky;
            copy[i + 2] = pts[i + 2];
        }
        float k = (Math.abs(kx) + Math.abs(ky)) * 0.5f;
        return new Stroke(copy, color, Math.max(0.5f, width * k), texture);
    }

    public float x(int i) { return pts[i * 3]; }
    public float y(int i) { return pts[i * 3 + 1]; }
    public float pressure(int i) { return pts[i * 3 + 2]; }

    private static float[] bounds(float[] p) {
        if (p.length < 3) return new float[] { 0f, 0f, 0f, 0f };
        float x0 = p[0], y0 = p[1];
        float minX = x0, minY = y0, maxX = x0, maxY = y0;
        for (int i = 3; i + 2 < p.length; i += 3) {
            float x = p[i], y = p[i + 1];
            if (x < minX) minX = x;
            if (x > maxX) maxX = x;
            if (y < minY) minY = y;
            if (y > maxY) maxY = y;
        }
        return new float[] { minX, minY, maxX, maxY };
    }
}
