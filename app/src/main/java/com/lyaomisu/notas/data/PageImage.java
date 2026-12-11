package com.lyaomisu.notas.data;

/**
 * Imagen colocada en el lienzo. Coordenadas de mundo (px), esquina superior
 * izquierda. Inmutable: mover o duplicar crea una instancia nueva.
 */
public final class PageImage {

    public final long id;
    public final String file;
    public final float x, y, w, h;

    public PageImage(long id, String file, float x, float y, float w, float h) {
        this.id = id;
        this.file = file;
        this.x = x;
        this.y = y;
        this.w = w;
        this.h = h;
    }

    public PageImage moved(float dx, float dy) {
        return new PageImage(id, file, x + dx, y + dy, w, h);
    }

    public PageImage at(float nx, float ny) {
        return new PageImage(id, file, nx, ny, w, h);
    }

    /** Copia escalada respecto a un ancla fijo (redimensionar con lazo). */
    public PageImage scaled(float ax, float ay, float kx, float ky) {
        return new PageImage(id, file,
                ax + (x - ax) * kx, ay + (y - ay) * ky, w * kx, h * ky);
    }

    public PageImage withId(long newId) {
        return new PageImage(newId, file, x, y, w, h);
    }

    public boolean contains(float px, float py) {
        return px >= x && px <= x + w && py >= y && py <= y + h;
    }
}
