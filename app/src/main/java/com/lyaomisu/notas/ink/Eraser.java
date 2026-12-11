package com.lyaomisu.notas.ink;

import java.util.ArrayList;
import java.util.List;

/**
 * Borrador a nivel de punto: elimina los puntos de tinta cercanos al recorrido
 * del borrador y parte las trazas afectadas en segmentos consecutivos.
 * No muta trazas existentes (crea copias solo de las modificadas), por lo que
 * funciona con el deshacer basado en instantaneas de {@link StrokeList}.
 *
 * Recibe el recorrido como pares (x, y) y un radio en pixels.
 */
public final class Eraser {

    private static boolean[] sDeleted = new boolean[1024];

    /**
     * Calcula la nueva lista de trazas tras borrar. Devuelve una lista nueva;
     * el llamador la aplica con {@link StrokeList#replaceAll}.
     */
    public static List<Stroke> erase(List<Stroke> strokes, float[] pathXy, int pathPointCount, float radius) {
        if (pathPointCount == 0 || strokes.isEmpty()) return strokes;

        // Bounding box del recorrido del borrador para saltear trazas lejanas.
        float minX = Float.MAX_VALUE, minY = Float.MAX_VALUE;
        float maxX = -Float.MAX_VALUE, maxY = -Float.MAX_VALUE;
        for (int i = 0; i < pathPointCount; i++) {
            float x = pathXy[i * 2], y = pathXy[i * 2 + 1];
            if (x < minX) minX = x;
            if (y < minY) minY = y;
            if (x > maxX) maxX = x;
            if (y > maxY) maxY = y;
        }

        List<Stroke> result = new ArrayList<>(strokes.size());
        boolean changed = false;

        for (int s = 0; s < strokes.size(); s++) {
            Stroke stroke = strokes.get(s);
            float reach = radius + stroke.width; // radio de borrado + grosor del trazo

            // Saltear trazas cuya caja completa queda fuera del area borrada.
            if (!strokeIntersectsBox(stroke, minX - reach, minY - reach, maxX + reach, maxY + reach)) {
                result.add(stroke);
                continue;
            }

            int n = stroke.pointCount();
            boolean[] deleted = ensureCapacity(n);
            boolean any = false;
            for (int i = 0; i < n; i++) {
                deleted[i] = false;
                float px = stroke.x(i), py = stroke.y(i);
                for (int j = 0; j < pathPointCount; j++) {
                    float dx = px - pathXy[j * 2];
                    if (dx > reach || dx < -reach) continue;
                    float dy = py - pathXy[j * 2 + 1];
                    if (dx * dx + dy * dy <= reach * reach) {
                        deleted[i] = true;
                        any = true;
                        break;
                    }
                }
            }

            if (!any) {
                result.add(stroke); // intacta
                continue;
            }
            changed = true;

            // Partir en tramos consecutivos de puntos vivos (minimo 2 puntos).
            int i = 0;
            while (i < n) {
                if (deleted[i]) { i++; continue; }
                int start = i;
                while (i < n && !deleted[i]) i++;
                int runLen = i - start;
                if (runLen >= 2) {
                    float[] pts = new float[runLen * 3];
                    System.arraycopy(stroke.pts, start * 3, pts, 0, runLen * 3);
                    result.add(new Stroke(pts, stroke.color, stroke.width, stroke.texture));
                }
                // tramos de 1 punto se descartan (sensacion de borrado limpio)
            }
        }
        return changed ? result : strokes;
    }

    private static boolean strokeIntersectsBox(Stroke s, float minX, float minY, float maxX, float maxY) {
        for (int i = 0; i < s.pointCount(); i++) {
            float x = s.x(i), y = s.y(i);
            if (x >= minX && x <= maxX && y >= minY && y <= maxY) return true;
        }
        return false;
    }

    private static boolean[] ensureCapacity(int n) {
        if (sDeleted.length < n) {
            sDeleted = new boolean[Math.max(n, sDeleted.length * 2)];
        }
        return sDeleted;
    }
}
