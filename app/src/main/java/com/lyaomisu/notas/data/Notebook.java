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