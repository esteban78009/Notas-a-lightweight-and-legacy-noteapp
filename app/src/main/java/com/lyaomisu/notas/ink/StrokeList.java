package com.lyaomisu.notas.ink;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;

/**
 * Lista de trazas comprometidas. El historial es compartido con imagenes y
 * texto ({@link EditHistory}): cada operacion queda marcada con la pagina en
 * que se hizo y deshacer/redo solo afectan a la pagina visible.
 * No conoce nada de UI ni de dibujo: el lienzo se entera por {@link Listener}.
 *
 * Ademas de avisar del cambio, calcula las cotas de mundo de las trazas que
 * quedaron distintas ({@link #lastChangedBounds()}), para que el lienzo
 * invalidar solo las caches afectadas en vez de reconstruir todo (clave para
 * el rendimiento en notas grandes).
 */
public final class StrokeList {

    public interface Listener {
        /** La coleccion de trazas cambio (agregar, borrar, deshacer...). */
        void onInkChanged();
    }

    private final ArrayList<Stroke> strokes = new ArrayList<>();
    /** Copia de referencias despues de la ultima notificacion (para el diff). */
    private final ArrayList<Stroke> snapshot = new ArrayList<>();
    private float[] changedBounds;
    private final EditHistory history = new EditHistory();
    private Listener listener;

    /** Cotas de mundo de lo que cambio en la ultima notificacion, o null. */
    public float[] lastChangedBounds() { return changedBounds; }

    public void setListener(Listener l) { listener = l; }

    public EditHistory getHistory() { return history; }

    /** Undo por pagina: el historial solo afecta a la hoja visible. */
    public void setPageProvider(EditHistory.PageProvider p) {
        history.setPageProvider(p);
    }

    public int size() { return strokes.size(); }
    public Stroke get(int i) { return strokes.get(i); }

    /** Solo lectura para recorrido intensivo (render, PDF). */
    public List<Stroke> asUnmodifiableList() { return strokes; }

    public void clearSilent() {
        strokes.clear();
        snapshot.clear();
        changedBounds = null;
        history.clear();
    }

    /** Carga inicial desde disco: reemplaza sin historial ni eventos. */
    public void loadAll(List<Stroke> next) {
        strokes.clear();
        strokes.addAll(next);
        snapshot.clear();
        snapshot.addAll(strokes);
        changedBounds = null;
        history.clear();
    }

    /** Agrega una traza nueva (operacion reversible). */
    public void add(Stroke s) {
        history.execute(new EditOp() {
            int index = -1;
            @Override public void redo() {
                // Al rehacer una operacion ya deshecha se conserva su posicion
                // original (el orden de dibujo); si es nueva, al final.
                int at = index >= 0 ? Math.min(index, strokes.size())
                                    : strokes.size();
                strokes.add(at, s);
                index = at;
            }
            @Override public void undo() {
                // Se busca por identidad, no por indice: con el undo por pagina
                // las operaciones pueden revertirse en cualquier orden y el
                // indice capturado puede ya no senalar esta traza.
                int i = strokes.indexOf(s);
                if (i >= 0) strokes.remove(i);
            }
        });
        fireChanged();
    }

    /**
     * Reemplaza todo el contenido (usado por el borrador y por el lazo).
     * Las trazas son inmutables, asi que la instantanea es barata.
     */
    public void replaceAll(List<Stroke> next) {
        final ArrayList<Stroke> before = new ArrayList<>(strokes);
        final ArrayList<Stroke> after = new ArrayList<>(next);
        history.execute(new EditOp() {
            @Override public void redo() {
                strokes.clear();
                strokes.addAll(after);
            }
            @Override public void undo() {
                strokes.clear();
                strokes.addAll(before);
            }
        });
        fireChanged();
    }

    /**
     * Reemplaza todo el contenido sin registrar historial ni avisar. Se usa
     * dentro de una operacion compuesta (imagenes, texto, lazo) que ya se
     * encarga de disparar el evento una sola vez.
     */
    public void setAllInternal(List<Stroke> next) {
        strokes.clear();
        strokes.addAll(next);
    }

    /**
     * Ejecuta una operacion externa (que puede tocar imagenes o texto) en el
     * mismo historial compartido, y avisa una sola vez al lienzo.
     */
    public void executeExternal(EditOp op) {
        history.execute(op);
        fireChanged();
    }

    public boolean canUndo() { return history.canUndo(); }
    public boolean canRedo() { return history.canRedo(); }

    public void undo() {
        if (history.undo()) fireChanged();
    }

    public void redo() {
        if (history.redo()) fireChanged();
    }

    private void fireChanged() {
        changedBounds = diffBounds();
        snapshot.clear();
        snapshot.addAll(strokes);
        if (listener != null) listener.onInkChanged();
    }

    /**
     * Union de las cotas de las trazas que estan en una lista y no en la otra
     * (identidad): agrega, borra, parte o reemplaza. Barato: solo referencias.
     */
    private float[] diffBounds() {
        int n = strokes.size(), m = snapshot.size();
        if (n == m) {
            boolean same = true;
            for (int i = 0; i < n; i++) {
                if (strokes.get(i) != snapshot.get(i)) { same = false; break; }
            }
            if (same) return null;
        }
        HashSet<Stroke> inCur = new HashSet<>(Math.max(16, n * 2));
        inCur.addAll(strokes);
        HashSet<Stroke> inOld = new HashSet<>(Math.max(16, m * 2));
        inOld.addAll(snapshot);
        float l = Float.MAX_VALUE, t = Float.MAX_VALUE;
        float r = -Float.MAX_VALUE, b = -Float.MAX_VALUE;
        for (int i = 0; i < n; i++) {
            Stroke s = strokes.get(i);
            if (inOld.contains(s) || s.pointCount() == 0) continue;
            float pad = s.width + 4f;
            l = Math.min(l, s.minX - pad);
            t = Math.min(t, s.minY - pad);
            r = Math.max(r, s.maxX + pad);
            b = Math.max(b, s.maxY + pad);
        }
        for (int i = 0; i < m; i++) {
            Stroke s = snapshot.get(i);
            if (inCur.contains(s) || s.pointCount() == 0) continue;
            float pad = s.width + 4f;
            l = Math.min(l, s.minX - pad);
            t = Math.min(t, s.minY - pad);
            r = Math.max(r, s.maxX + pad);
            b = Math.max(b, s.maxY + pad);
        }
        if (l == Float.MAX_VALUE) return null;
        return new float[] { l, t, r, b };
    }
}
