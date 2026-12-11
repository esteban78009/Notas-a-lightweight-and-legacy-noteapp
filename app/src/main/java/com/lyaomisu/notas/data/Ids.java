package com.lyaomisu.notas.data;

/** Identificadores unicos para elementos insertados (imagenes, texto). */
public final class Ids {

    private static long last = Math.max(System.currentTimeMillis(), 1L);

    private Ids() {}

    public static synchronized long next() {
        long now = System.currentTimeMillis();
        if (now <= last) now = last + 1;
        last = now;
        return now;
    }
}
