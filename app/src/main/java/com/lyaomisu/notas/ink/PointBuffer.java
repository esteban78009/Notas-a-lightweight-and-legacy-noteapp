package com.lyaomisu.notas.ink;

/**
 * Buffer de puntos (x, y, presion) reutilizable entre trazas para no asignar
 * memoria en cada trazo (importante en tablets lentas).
 * Formato interno: triples consecutivos [x0,y0,p0, x1,y1,p1, ...].
 */
public final class PointBuffer {

    public float[] data = new float[3 * 256];
    public int count; // cantidad de puntos agregados

    public void begin() {
        count = 0;
    }

    public void add(float x, float y, float pressure) {
        if (count == data.length / 3) {
            float[] bigger = new float[data.length * 2];
            System.arraycopy(data, 0, bigger, 0, data.length);
            data = bigger;
        }
        int i = count * 3;
        data[i] = x;
        data[i + 1] = y;
        data[i + 2] = pressure;
        count++;
    }

    public float x(int i) { return data[i * 3]; }
    public float y(int i) { return data[i * 3 + 1]; }
    public float pressure(int i) { return data[i * 3 + 2]; }
}
