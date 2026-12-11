package com.lyaomisu.notas.ink;

import java.util.ArrayDeque;
import java.util.Iterator;

/**
 * Historial unico de la nota: mezcla en orden tinta, imagenes y texto.
 * Cada operacion queda marcada con la pagina en la que se hizo y
 * deshacer/redo solo afectan a las operaciones de la pagina visible
 * (undo por pagina, no general): lo que se escribe en la hoja 3 no se
 * deshace estando en la hoja 1.
 *
 * Una edicion nueva invalida todo el redo (no solo el de su pagina): asi
 * el redo siempre repite la cadena mas reciente de acciones y nunca
 * pisa cambios mas nuevos hechos en otra pagina.
 */
public final class EditHistory {

    /** Fuente de la pagina actual (hoja visible 1-based; 0 = lienzo libre). */
    public interface PageProvider {
        int currentPage();
    }

    private static final class Entry {
        final EditOp op;
        final int page;
        Entry(EditOp op, int page) { this.op = op; this.page = page; }
    }

    private final ArrayDeque<Entry> undo = new ArrayDeque<>();
    private final ArrayDeque<Entry> redo = new ArrayDeque<>();
    private PageProvider pageProvider;

    public void setPageProvider(PageProvider p) { pageProvider = p; }

    private int currentPage() {
        return pageProvider != null ? pageProvider.currentPage() : 0;
    }

    public void execute(EditOp op) {
        op.redo();
        undo.push(new Entry(op, currentPage()));
        redo.clear();
    }

    public boolean canUndo() { return hasPage(undo); }
    public boolean canRedo() { return hasPage(redo); }

    public boolean undo() { return step(undo, redo, true); }

    public boolean redo() { return step(redo, undo, false); }

    /**
     * Deshace/rehace la operacion mas reciente de la pagina actual. El
     * iterador del ArrayDeque va del mas reciente al mas viejo, asi que la
     * primera coincidencia es la ultima accion hecha en esta pagina.
     */
    private boolean step(ArrayDeque<Entry> from, ArrayDeque<Entry> to,
                         boolean isUndo) {
        int page = currentPage();
        Iterator<Entry> it = from.iterator();
        while (it.hasNext()) {
            Entry e = it.next();
            if (e.page != page) continue;
            it.remove();
            if (isUndo) e.op.undo(); else e.op.redo();
            to.push(e);
            return true;
        }
        return false;
    }

    private boolean hasPage(ArrayDeque<Entry> d) {
        int page = currentPage();
        for (Entry e : d) if (e.page == page) return true;
        return false;
    }

    public void clear() {
        undo.clear();
        redo.clear();
    }
}