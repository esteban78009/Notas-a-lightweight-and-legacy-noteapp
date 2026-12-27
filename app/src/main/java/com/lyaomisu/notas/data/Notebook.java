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

    public List<Note> getNotes() { return notes; }

    public Note getCurrent() {
        for (int i = 0; i < notes.size(); i++) {
            if (notes.get(i).id == currentId) return notes.get(i);
        }
        return null;
    }

    /** Carga desde disco; si no hay nada, crea una nota inicial. */
    public void load(Context c) {
        notes.clear();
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

    /** Elimina una nota; devuelve la nota que debe quedar activa (o null). */
    public Note remove(Context c, int id) {
        Note removed = null;
        for (int i = 0; i < notes.size(); i++) {
            if (notes.get(i).id == id) {
                removed = notes.remove(i);
                break;
            }
        }
        new java.io.File(c.getFilesDir(), "notas/note_" + id + ".bin").delete();
        new java.io.File(c.getFilesDir(), "notas/note_" + id + ".json").delete(); // legacy
        if (removed != null) Storage.deleteImageFiles(c, removed);
        if (currentId == id) {
            currentId = notes.isEmpty() ? -1 : notes.get(0).id;
        }
        if (notes.isEmpty()) {
            Note n = new Note(nextId++, "Nota 1");
            notes.add(n);
            currentId = n.id;
        }
        saveAll(c);
        return getCurrent();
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