package com.lyaomisu.notas.data;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * Coleccion de notas con carga/guardado en disco. La Activity y el dialogo de
 * notas hablan solo con esta clase; el formato de guardado vive en {@link Storage}
 * (contenido binario compacto + indice JSON minimo).
 */
public final class Notebook {

    private final List<Note> notes = new ArrayList<>();
    private int currentId = -1;
    private int nextId = 1;

    /** Plazo de la papelera: una nota borrada se conserva 1 dia y luego se
     *  elimina definitivamente (al cargar la app se podan las caducadas). */
    public static final long TRASH_TTL_MS = 24L * 60 * 60 * 1000;

    /** Una nota en la papelera (a la espera de restaurar o de purgar). */
    public static final class Trashed {
        public final int id;
        public final String title;
        public final int background;
        public final int canvas;
        public final long at; // millis al botarla
        Trashed(int id, String title, int background, int canvas, long at) {
            this.id = id; this.title = title; this.background = background;
            this.canvas = canvas; this.at = at;
        }
    }

    private final List<Trashed> trash = new ArrayList<>();

    public List<Note> getNotes() { return notes; }
    public List<Trashed> getTrash() { return trash; }

    public Note getCurrent() {
        for (int i = 0; i < notes.size(); i++) {
            if (notes.get(i).id == currentId) return notes.get(i);
        }
        return null;
    }

    /** Carga desde disco; si no hay nada, crea una nota inicial. */
    public void load(Context c) {
        notes.clear();
        trash.clear();
        loadTrash(c);
        purgeExpiredTrash(c);
        // No reutilizar el id de una nota que sigue en la papelera.
        for (Trashed t : trash) nextId = Math.max(nextId, t.id + 1);
        JSONObject idx = Storage.loadIndex(c);
        if (idx == null) {
            Note n = new Note(nextId++, "Nota 1");
            notes.add(n);
            currentId = n.id;
            return;
        }
        try {
            JSONArray arr = idx.getJSONArray("notes");
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                Note n = new Note(o.getInt("id"), o.optString("t", "Nota"));
                n.background = Math.max(0, o.optInt("bg", 0));
                n.canvas = Math.max(0, Math.min(2, o.optInt("cf", 0)));
                n.lastOpened = o.optLong("lo", 0);
                notes.add(n);
                nextId = Math.max(nextId, n.id + 1);
            }
            currentId = idx.optInt("current", -1);
            if (getCurrent() == null && !notes.isEmpty()) currentId = notes.get(0).id;
            for (int i = 0; i < notes.size(); i++) {
                Storage.loadStrokes(c, notes.get(i));
            }
        } catch (Exception e) {
            notes.clear();
            Note n = new Note(nextId++, "Nota 1");
            notes.add(n);
            currentId = n.id;
        }
    }

    public Note newNote() {
        return newNote(Note.CANVAS_LANDSCAPE);
    }

    public Note newNote(int canvas) {
        return newNote(canvas, 0);
    }

    public Note newNote(int canvas, int background) {
        Note n = new Note(nextId++, "Nota " + (notes.size() + 1));
        n.canvas = Math.max(0, Math.min(2, canvas));
        n.background = Math.max(0, background);
        notes.add(n);
        currentId = n.id;
        return n;
    }

    /**
     * Duplica una nota con todo su contenido (tinta, textos, graficas e
     * imagenes). NO cambia la nota actual. Las imagenes se copian a archivos
     * con nombre nuevo, asi que borrar una de las notas no rompe a la otra.
     * Devuelve la nota creada, o null si no encontro la original.
     */
    public Note duplicate(Context c, int sourceId, String title) {
        Note src = null;
        for (int i = 0; i < notes.size(); i++) {
            if (notes.get(i).id == sourceId) { src = notes.get(i); break; }
        }
        if (src == null) return null;
        Note n = new Note(nextId++, title);
        n.canvas = src.canvas;
        n.background = src.background;
        notes.add(n);
        // Tinta: las trazas son inmutables, asi que compartir referencias es
        // seguro (editar crea Stroke nuevos, nunca muta los existentes).
        n.strokes.loadAll(new java.util.ArrayList<>(src.strokes.asUnmodifiableList()));
        // Textos: con ids nuevos (son inmutables).
        for (int i = 0; i < src.texts.size(); i++) {
            TextItem t = src.texts.get(i);
            n.texts.add(new TextItem(Ids.next(), t.text, t.x, t.y,
                    t.width, t.size, t.color, t.font, t.style));
        }
        // Graficas: copia profunda.
        n.plots.addAll(FuncPlot.copyAll(src.plots));
        // Imagenes: cada archivo se copia con nombre nuevo.
        for (int i = 0; i < src.images.size(); i++) {
            PageImage im = src.images.get(i);
            String newName = Storage.copyImageFile(c, im.file, n.id);
            if (newName != null) {
                n.images.add(new PageImage(Ids.next(), newName,
                        im.x, im.y, im.w, im.h));
            }
        }
        // Persistir: indice (con la nueva nota) + contenido. currentId no se toca.
        Storage.saveIndex(c, notes, currentId);
        Storage.saveStrokes(c, n);
        return n;
    }

    /** Cambia el titulo de una nota; solo persiste el indice (rapido). */
    public void rename(Context c, int id, String title) {
        for (int i = 0; i < notes.size(); i++) {
            if (notes.get(i).id == id) {
                notes.get(i).title = title;
                break;
            }
        }
        Storage.saveIndex(c, notes, currentId);
    }

    /** Borra una nota: en vez de borrarla va a la PAPELERA (se conserva 1 dia
     *  y puede restaurarse). Sus archivos NO se tocan hasta que se purga.
     *  Devuelve la nota que debe quedar activa (o null). */
    public Note remove(Context c, int id) {
        Note removed = null;
        for (int i = 0; i < notes.size(); i++) {
            if (notes.get(i).id == id) {
                removed = notes.remove(i);
                break;
            }
        }
        if (removed != null) {
            trash.add(new Trashed(removed.id, removed.title,
                    removed.background, removed.canvas, System.currentTimeMillis()));
            saveTrash(c);
        }
        if (currentId == id) {
            currentId = notes.isEmpty() ? -1 : notes.get(0).id;
        }
        if (notes.isEmpty()) {
            Note n = new Note(nextId++, "Nota 1");
            notes.add(n);
            currentId = n.id;
        }
        Storage.saveIndex(c, notes, currentId);
        return getCurrent();
    }

    /** Devuelve una nota de la papelera a las activas (su archivo nunca se borro). */
    public void restore(Context c, int id) {
        int at = -1;
        for (int i = 0; i < trash.size(); i++) {
            if (trash.get(i).id == id) { at = i; break; }
        }
        if (at < 0) return;
        Trashed t = trash.remove(at);
        saveTrash(c);
        Note n = new Note(t.id, t.title);
        n.background = t.background;
        n.canvas = t.canvas;
        notes.add(n);
        Storage.loadStrokes(c, n); // recarga el contenido desde el .bin conservado
        Storage.saveIndex(c, notes, currentId);
    }

    /** Borra definitivamente una sola nota de la papelera. */
    public void deleteTrashItem(Context c, int id) {
        for (int i = 0; i < trash.size(); i++) {
            if (trash.get(i).id == id) {
                Storage.deleteNoteFiles(c, id);
                trash.remove(i);
                break;
            }
        }
        saveTrash(c);
    }

    /** Vacía la papelera: borra definitivamente todas sus notas. */
    public void emptyTrash(Context c) {
        for (Trashed t : trash) Storage.deleteNoteFiles(c, t.id);
        trash.clear();
        saveTrash(c);
    }

    // ---------------------------------------------------------------- papelera (interna)

    private void loadTrash(Context c) {
        JSONArray arr = Storage.loadTrash(c);
        if (arr == null) return;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            trash.add(new Trashed(o.optInt("id"), o.optString("t", "Nota"),
                    o.optInt("bg", 0), o.optInt("cf", 0), o.optLong("at", 0)));
        }
    }

    private void saveTrash(Context c) {
        JSONArray arr = new JSONArray();
        for (Trashed t : trash) {
            JSONObject o = new JSONObject();
            try {
                o.put("id", t.id);
                o.put("t", t.title);
                o.put("bg", t.background);
                o.put("cf", t.canvas);
                o.put("at", t.at);
            } catch (Exception ignored) {
            }
            arr.put(o);
        }
        Storage.saveTrash(c, arr);
    }

    /** Borra definitivamente las notas de la papelera con mas de 1 dia. */
    private void purgeExpiredTrash(Context c) {
        long now = System.currentTimeMillis();
        boolean changed = false;
        for (int i = trash.size() - 1; i >= 0; i--) {
            if (now - trash.get(i).at > TRASH_TTL_MS) {
                Storage.deleteNoteFiles(c, trash.get(i).id);
                trash.remove(i);
                changed = true;
            }
        }
        if (changed) saveTrash(c);
    }

    public void saveCurrent(Context c) {
        Note n = getCurrent();
        if (n == null) return;
        Storage.saveStrokes(c, n);
        Storage.saveIndex(c, notes, currentId);
    }

    private static final java.util.concurrent.ExecutorService SAVE_EXEC =
            java.util.concurrent.Executors.newSingleThreadExecutor();

    /** Guarda la nota actual sin bloquear la UI (el contenido se serializa en otro hilo). */
    public void saveCurrentAsync(Context c) {
        Note n = getCurrent();
        if (n == null) return;
        int gen = Storage.nextGen();
        final java.util.ArrayList<com.lyaomisu.notas.ink.Stroke> snap =
                new java.util.ArrayList<>(n.strokes.size());
        for (int i = 0; i < n.strokes.size(); i++) snap.add(n.strokes.get(i));
        final java.util.ArrayList<PageImage> imgs = new java.util.ArrayList<>(n.images);
        final java.util.ArrayList<TextItem> txts = new java.util.ArrayList<>(n.texts);
        final java.util.List<FuncPlot> plots = FuncPlot.copyAll(n.plots);
        Storage.saveIndex(c, notes, currentId); // indice chico: inmediato
        final int id = n.id;
        final Context app = c.getApplicationContext();
        SAVE_EXEC.execute(() -> Storage.saveSnapshot(app, id, snap, imgs,
                txts, plots, gen));
    }

    public void saveAll(Context c) {
        for (int i = 0; i < notes.size(); i++) {
            Storage.saveStrokes(c, notes.get(i));
        }
        Storage.saveIndex(c, notes, currentId);
    }

    public void select(int id) { currentId = id; }
}