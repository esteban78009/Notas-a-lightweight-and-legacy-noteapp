package com.lyaomisu.notas.data;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Persistencia de las notas. El contenido de cada nota (tinta, imagenes,
 * texto y graficas) se guarda en un archivo BINARIO compacto (note_<id>.bin):
 * los puntos de los trazos van como float crudos (4 bytes c/u) en lugar de
 * texto JSON. La ganancia grande es de RAM/CPU: al guardar ya no se
 * construye una cadena gigante ni se allocatea un objeto por numero, y al
 * cargar no se parsea texto (se leen bytes), asi que hay menos picos de
 * memoria, menos GC y guardado/carga mas rapidos sobre todo en notas con
 * muchos trazos. El tamano en disco tambien baja (los puntos pasan de ~18
 * bytes de texto a 12 bytes binarios). Cero dependencias (solo java.io).
 *
 * El indice de notas (notes.json: id/titulo/fondo/canvas de cada una) se
 * mantiene en JSON por ser metadato minimo (bytes), no contenido de la nota.
 *
 * Formato binario note_<id>.bin (big-endian, DataOutput):
 *   int MAGIC, int VERSION
 *   int numTrazos;   por trazo: int color, float grosor, int textura,
 *                    int numPuntos, float[numPuntos*3] (x,y,presion)
 *   int numImagenes; por imagen: long id, string archivo, float x,y,w,h
 *   int numTextos;   por texto: long id, string texto, float x,y,ancho,tam,
 *                    int color, int fuente, int estilo
 *   int numGraficas; por grafica: long id, float[4] plano, float[4] rango,
 *                    boolean rangoFijo, int numFuncs,
 *                    por funcion: long id, string expr, int modo, int color,
 *                    float yaw, float elev, int estilo
 * Cadenas: int numBytes (UTF-8) + bytes.
 */
public final class Storage {

    private static final String DIR = "notas";

    /** Firma y version del formato binario (detecta archivos danados/ajenos). */
    private static final int MAGIC = 0x4E4F5441; // "NOTA"
    private static final int VERSION = 1;

    private Storage() {}

    private static File dir(Context c) {
        File d = new File(c.getFilesDir(), DIR);
        if (!d.exists()) d.mkdirs();
        return d;
    }

    public static File imageDir(Context c) {
        return new File(dir(c), "img");
    }

    public static File imageFile(Context c, String name) {
        return new File(imageDir(c), name);
    }

    /**
     * Copia el archivo de una imagen a un nombre nuevo (se usa al duplicar una
     * nota): cada nota queda con sus propios archivos, asi borrar una no
     * rompe a la otra. Devuelve el nombre nuevo, o null si fallo.
     */
    public static String copyImageFile(Context c, String oldName, int newNoteId) {
        try {
            File src = imageFile(c, oldName);
            if (!src.exists()) return null;
            String ext = "";
            int dot = oldName.lastIndexOf('.');
            if (dot >= 0) ext = oldName.substring(dot);
            String newName = "img_" + newNoteId + "_" + Ids.next() + ext;
            File dst = imageFile(c, newName);
            FileInputStream in = new FileInputStream(src);
            try {
                FileOutputStream out = new FileOutputStream(dst);
                try {
                    byte[] buf = new byte[8192];
                    int r;
                    while ((r = in.read(buf)) > 0) out.write(buf, 0, r);
                } finally {
                    out.close();
                }
            } finally {
                in.close();
            }
            return newName;
        } catch (Exception e) {
            return null;
        }
    }

    /** Borra TODOS los archivos de una nota (contenido e imagenes) usando la
     *  convencion de nombres. Lo usa la papelera al purgar (pasado el plazo). */
    public static void deleteNoteFiles(Context c, int id) {
        try {
            new File(dir(c), "note_" + id + ".bin").delete();
            new File(dir(c), "note_" + id + ".json").delete(); // legacy
            File[] imgs = imageDir(c).listFiles();
            if (imgs != null) {
                String prefix = "img_" + id + "_";
                for (File f : imgs) {
                    if (f.getName().startsWith(prefix)) f.delete();
                }
            }
        } catch (Exception ignored) {
        }
    }

    /** Guarda el indice de la papelera (trash.json). */
    public static void saveTrash(Context c, JSONArray arr) {
        JSONObject root = new JSONObject();
        try {
            root.put("trash", arr);
        } catch (Exception ignored) {
        }
        write(c, "trash.json", root.toString());
    }

    /** Carga el indice de la papelera; null si no hay nada. */
    public static JSONArray loadTrash(Context c) {
        String s = read(c, "trash.json");
        if (s == null) return null;
        try {
            return new JSONObject(s).optJSONArray("trash");
        } catch (Exception e) {
            return null;
        }
    }

    private static String read(Context c, String name) {
        File f = new File(c.getFilesDir(), DIR + "/" + name);
        if (!f.exists()) return null;
        try {
            byte[] buf = new byte[(int) f.length()];
            FileInputStream in = new FileInputStream(f);
            in.read(buf);
            in.close();
            return new String(buf, StandardCharsets.UTF_8);
        } catch (Exception e) {
            return null;
        }
    }

    private static void write(Context c, String name, String data) {
        try {
            FileOutputStream out = new FileOutputStream(new File(dir(c), name));
            out.write(data.getBytes(StandardCharsets.UTF_8));
            out.close();
        } catch (Exception ignored) {
        }
    }

    private static void writeString(DataOutputStream dos, String s) throws IOException {
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        dos.writeInt(b.length);
        dos.write(b);
    }

    private static String readString(DataInputStream dis) throws IOException {
        int len = dis.readInt();
        if (len < 0) throw new IOException("cadena invalida");
        byte[] b = new byte[len];
        dis.readFully(b);
        return new String(b, StandardCharsets.UTF_8);
    }

    // ---------------------------------------------------------------- indice

    public static void saveIndex(Context c, List<Note> notes, int currentId) {
        JSONArray arr = new JSONArray();
        for (int i = 0; i < notes.size(); i++) {
            Note n = notes.get(i);
            try {
                JSONObject o = new JSONObject();
                o.put("id", n.id);
                o.put("t", n.title);
                o.put("bg", n.background);
                o.put("cf", n.canvas);
                o.put("lo", n.lastOpened);
                arr.put(o);
            } catch (Exception ignored) {
            }
        }
        JSONObject root = new JSONObject();
        try {
            root.put("current", currentId);
            root.put("notes", arr);
        } catch (Exception ignored) {
        }
        write(c, "notes.json", root.toString());
    }

    /** Carga el indice; devuelve null si no hay nada guardado. */
    public static JSONObject loadIndex(Context c) {
        String s = read(c, "notes.json");
        if (s == null) return null;
        try {
            return new JSONObject(s);
        } catch (Exception e) {
            return null;
        }
    }

    // ---------------------------------------------------------------- contenido

    /** Generacion de guardado: un guardado viejo en segundo plano no pisa uno nuevo. */
    private static final java.util.concurrent.atomic.AtomicInteger GEN =
            new java.util.concurrent.atomic.AtomicInteger();

    public static int nextGen() { return GEN.incrementAndGet(); }

    public static void saveStrokes(Context c, Note note) {
        int gen = nextGen();
        List<com.lyaomisu.notas.ink.Stroke> snap = new ArrayList<>();
        for (int i = 0; i < note.strokes.size(); i++) snap.add(note.strokes.get(i));
        saveSnapshot(c, note.id, snap,
                new ArrayList<>(note.images), new ArrayList<>(note.texts),
                FuncPlot.copyAll(note.plots), gen);
    }

    /** Serializa y escribe listas ya capturadas (puede correr en otro hilo). */
    public static void saveSnapshot(Context c, int noteId,
                                    List<com.lyaomisu.notas.ink.Stroke> strokes,
                                    List<PageImage> images,
                                    List<TextItem> texts,
                                    List<FuncPlot> plots,
                                    int gen) {
        if (gen != GEN.get()) return; // ya hay un guardado mas reciente
        File d = dir(c);
        File out = new File(d, "note_" + noteId + ".bin");
        File tmp = new File(d, "note_" + noteId + ".bin.tmp");
        try (DataOutputStream dos = new DataOutputStream(
                new BufferedOutputStream(new FileOutputStream(tmp), 16 * 1024))) {
            dos.writeInt(MAGIC);
            dos.writeInt(VERSION);
            // trazos: cabecera + puntos como float crudos (x,y,presion)
            dos.writeInt(strokes.size());
            for (int i = 0; i < strokes.size(); i++) {
                com.lyaomisu.notas.ink.Stroke s = strokes.get(i);
                dos.writeInt(s.color);
                dos.writeFloat(s.width);
                dos.writeInt(s.texture);
                float[] pts = s.pts;
                dos.writeInt(pts.length / 3);
                for (int p = 0; p < pts.length; p++) dos.writeFloat(pts[p]);
            }
            // imagenes
            dos.writeInt(images.size());
            for (int i = 0; i < images.size(); i++) {
                PageImage im = images.get(i);
                dos.writeLong(im.id);
                writeString(dos, im.file);
                dos.writeFloat(im.x);
                dos.writeFloat(im.y);
                dos.writeFloat(im.w);
                dos.writeFloat(im.h);
            }
            // textos
            dos.writeInt(texts.size());
            for (int i = 0; i < texts.size(); i++) {
                TextItem t = texts.get(i);
                dos.writeLong(t.id);
                writeString(dos, t.text);
                dos.writeFloat(t.x);
                dos.writeFloat(t.y);
                dos.writeFloat(t.width);
                dos.writeFloat(t.size);
                dos.writeInt(t.color);
                dos.writeInt(t.font);
                dos.writeInt(t.style);
            }
            // graficas: solo se guardan las que tienen funciones
            int np = 0;
            if (plots != null) {
                for (int i = 0; i < plots.size(); i++) {
                    if (!plots.get(i).funcs.isEmpty()) np++;
                }
            }
            dos.writeInt(np);
            if (plots != null) {
                for (int i = 0; i < plots.size(); i++) {
                    FuncPlot pl = plots.get(i);
                    if (pl.funcs.isEmpty()) continue;
                    dos.writeLong(pl.id);
                    for (int k = 0; k < 4; k++) dos.writeFloat(pl.plane[k]);
                    for (int k = 0; k < 4; k++) dos.writeFloat(pl.range[k]);
                    dos.writeBoolean(pl.rangeSet);
                    dos.writeInt(pl.funcs.size());
                    for (int k = 0; k < pl.funcs.size(); k++) {
                        FunctionItem f = pl.funcs.get(k);
                        dos.writeLong(f.id);
                        writeString(dos, f.expr);
                        dos.writeInt(f.mode);
                        dos.writeInt(f.color);
                        dos.writeFloat(f.yaw);
                        dos.writeFloat(f.elev);
                        dos.writeInt(f.style);
                    }
                }
            }
        } catch (Exception ignored) {
            tmp.delete();
            return;
        }
        if (gen != GEN.get()) { tmp.delete(); return; } // hay uno mas reciente
        tmp.renameTo(out); // comite atomico: queda el viejo o el nuevo, nunca a medias
    }

    public static void loadStrokes(Context c, Note note) {
        File bin = new File(dir(c), "note_" + note.id + ".bin");
        if (bin.exists()) {
            loadBinary(c, note, bin);
            return;
        }
        // Migracion: nota guardada en el viejo formato JSON (v0.1). Se carga,
        // se re-graba en binario y se borra el .json viejo (no se pierde nada:
        // el contenido queda en el .bin). Ocurre una sola vez por nota.
        File json = new File(dir(c), "note_" + note.id + ".json");
        if (json.exists()) {
            loadLegacyJson(c, note);
            saveStrokes(c, note);
            File newBin = new File(dir(c), "note_" + note.id + ".bin");
            if (newBin.exists()) json.delete();
        }
    }

    private static void loadBinary(Context c, Note note, File f) {
        try (DataInputStream dis = new DataInputStream(
                new BufferedInputStream(new FileInputStream(f), 16 * 1024))) {
            if (dis.readInt() != MAGIC || dis.readInt() != VERSION) return;
            // trazos
            int sc = dis.readInt();
            List<com.lyaomisu.notas.ink.Stroke> loaded = new ArrayList<>();
            for (int i = 0; i < sc; i++) {
                int color = dis.readInt();
                float width = dis.readFloat();
                int texture = dis.readInt();
                int n = dis.readInt();
                if (n < 0) throw new IOException("puntos invalidos");
                float[] pts = new float[n * 3];
                for (int p = 0; p < pts.length; p++) pts[p] = dis.readFloat();
                loaded.add(new com.lyaomisu.notas.ink.Stroke(pts, color, width, texture));
            }
            note.strokes.loadAll(loaded);
            // imagenes
            int ic = dis.readInt();
            for (int i = 0; i < ic; i++) {
                long id = dis.readLong();
                String file = readString(dis);
                float x = dis.readFloat(), y = dis.readFloat();
                float w = dis.readFloat(), h = dis.readFloat();
                note.images.add(new PageImage(id, file, x, y, w, h));
            }
            // textos
            int tc = dis.readInt();
            for (int i = 0; i < tc; i++) {
                long id = dis.readLong();
                String text = readString(dis);
                float x = dis.readFloat(), y = dis.readFloat();
                float width = dis.readFloat(), size = dis.readFloat();
                int color = dis.readInt(), font = dis.readInt(), style = dis.readInt();
                note.texts.add(new TextItem(id, text, x, y, width, size, color, font, style));
            }
            // graficas
            int pc = dis.readInt();
            for (int i = 0; i < pc; i++) {
                FuncPlot pl = new FuncPlot();
                pl.id = dis.readLong();
                for (int k = 0; k < 4; k++) pl.plane[k] = dis.readFloat();
                for (int k = 0; k < 4; k++) pl.range[k] = dis.readFloat();
                pl.rangeSet = dis.readBoolean();
                int fc = dis.readInt();
                for (int k = 0; k < fc; k++) {
                    long fid = dis.readLong();
                    String expr = readString(dis);
                    int mode = dis.readInt();
                    int color = dis.readInt();
                    float yaw = dis.readFloat();
                    float elev = dis.readFloat();
                    int style = dis.readInt();
                    pl.funcs.add(new FunctionItem(fid, expr, mode, color, yaw, elev, style));
                }
                if (!pl.funcs.isEmpty()) note.plots.add(pl);
            }
        } catch (Exception ignored) {
        }
    }

    /**
     * Formato JSON viejo (v0.1). Se usa SOLO para la migracion unica a
     * binario (ver loadStrokes); despues de migrar ya no se invoca.
     */
    private static void loadLegacyJson(Context c, Note note) {
        String s = read(c, "note_" + note.id + ".json");
        if (s == null) return;
        try {
            JSONObject root = new JSONObject(s);
            JSONArray arr = root.optJSONArray("s");
            List<com.lyaomisu.notas.ink.Stroke> loaded = new ArrayList<>();
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    JSONArray st = arr.getJSONArray(i);
                    int color = st.getInt(0);
                    float width = (float) st.getDouble(1);
                    int texture = st.getInt(2);
                    JSONArray flat = st.getJSONArray(3);
                    int n = flat.length() / 3;
                    float[] pts = new float[n * 3];
                    for (int p = 0; p < n; p++) {
                        pts[p * 3] = (float) flat.getDouble(p * 3);
                        pts[p * 3 + 1] = (float) flat.getDouble(p * 3 + 1);
                        pts[p * 3 + 2] = (float) flat.getDouble(p * 3 + 2);
                    }
                    loaded.add(new com.lyaomisu.notas.ink.Stroke(pts, color, width, texture));
                }
            }
            note.strokes.loadAll(loaded);

            JSONArray imgs = root.optJSONArray("i");
            if (imgs != null) {
                for (int i = 0; i < imgs.length(); i++) {
                    JSONArray o = imgs.getJSONArray(i);
                    note.images.add(new PageImage(o.getLong(0), o.getString(1),
                            (float) o.getDouble(2), (float) o.getDouble(3),
                            (float) o.getDouble(4), (float) o.getDouble(5)));
                }
            }

            JSONArray txts = root.optJSONArray("t");
            if (txts != null) {
                for (int i = 0; i < txts.length(); i++) {
                    JSONObject o = txts.getJSONObject(i);
                    note.texts.add(new TextItem(o.getLong("id"), o.getString("t"),
                            (float) o.getDouble("x"), (float) o.getDouble("y"),
                            (float) o.getDouble("w"), (float) o.getDouble("s"),
                            o.getInt("c"), o.optInt("f", TextItem.FONT_SANS),
                            o.optInt("st", TextItem.STYLE_NORMAL)));
                }
            }

            // graficas: formato nuevo "P" (lista) o viejo "f" (una sola)
            JSONArray pa = root.optJSONArray("P");
            if (pa != null) {
                for (int i = 0; i < pa.length(); i++) {
                    JSONObject po = pa.getJSONObject(i);
                    FuncPlot pl = new FuncPlot();
                    pl.id = po.optLong("id", 0);
                    JSONArray fp = po.optJSONArray("p");
                    if (fp != null && fp.length() == 4) {
                        pl.plane[0] = (float) fp.getDouble(0);
                        pl.plane[1] = (float) fp.getDouble(1);
                        pl.plane[2] = (float) fp.getDouble(2);
                        pl.plane[3] = (float) fp.getDouble(3);
                    }
                    JSONArray fr = po.optJSONArray("r");
                    if (fr != null && fr.length() == 4) {
                        pl.range[0] = (float) fr.getDouble(0);
                        pl.range[1] = (float) fr.getDouble(1);
                        pl.range[2] = (float) fr.getDouble(2);
                        pl.range[3] = (float) fr.getDouble(3);
                        pl.rangeSet = po.optInt("rs", 0) == 1;
                    } else {
                        pl.range[0] = pl.plane[0];
                        pl.range[1] = pl.plane[1];
                        pl.range[2] = pl.plane[2];
                        pl.range[3] = pl.plane[3];
                        pl.rangeSet = false;
                    }
                    JSONArray fa = po.optJSONArray("a");
                    if (fa != null) {
                        for (int k = 0; k < fa.length(); k++) {
                            JSONArray one = fa.getJSONArray(k);
                            pl.funcs.add(new FunctionItem(
                                    one.getLong(0), one.getString(1),
                                    one.getInt(2), one.getInt(3),
                                    (float) one.optDouble(4, FunctionItem.DEF_YAW),
                                    (float) one.optDouble(5, FunctionItem.DEF_ELEV),
                                    one.optInt(6, FunctionItem.STYLE_SOLID)));
                        }
                    }
                    if (!pl.funcs.isEmpty()) note.plots.add(pl);
                }
            } else {
                JSONObject fo = root.optJSONObject("f");
                if (fo != null) {
                    FuncPlot pl = new FuncPlot();
                    JSONArray fp = fo.optJSONArray("p");
                    if (fp != null && fp.length() == 4) {
                        pl.plane[0] = (float) fp.getDouble(0);
                        pl.plane[1] = (float) fp.getDouble(1);
                        pl.plane[2] = (float) fp.getDouble(2);
                        pl.plane[3] = (float) fp.getDouble(3);
                    }
                    JSONArray fr = fo.optJSONArray("r");
                    if (fr != null && fr.length() == 4) {
                        pl.range[0] = (float) fr.getDouble(0);
                        pl.range[1] = (float) fr.getDouble(1);
                        pl.range[2] = (float) fr.getDouble(2);
                        pl.range[3] = (float) fr.getDouble(3);
                        pl.rangeSet = fo.optInt("rs", 0) == 1;
                    } else if (fp != null && fp.length() == 4) {
                        pl.range[0] = pl.plane[0];
                        pl.range[1] = pl.plane[1];
                        pl.range[2] = pl.plane[2];
                        pl.range[3] = pl.plane[3];
                        pl.rangeSet = false;
                    }
                    JSONArray fa = fo.optJSONArray("a");
                    if (fa != null) {
                        for (int k = 0; k < fa.length(); k++) {
                            JSONArray one = fa.getJSONArray(k);
                            pl.funcs.add(new FunctionItem(
                                    one.getLong(0), one.getString(1),
                                    one.getInt(2), one.getInt(3),
                                    (float) one.optDouble(4, FunctionItem.DEF_YAW),
                                    (float) one.optDouble(5, FunctionItem.DEF_ELEV),
                                    one.optInt(6, FunctionItem.STYLE_SOLID)));
                        }
                    }
                    if (!pl.funcs.isEmpty()) note.plots.add(pl);
                }
            }
        } catch (Exception ignored) {
        }
    }

    /** Borra las imagenes de una nota eliminada. */
    public static void deleteImageFiles(Context c, Note note) {
        for (int i = 0; i < note.images.size(); i++) {
            try {
                imageFile(c, note.images.get(i).file).delete();
            } catch (Exception ignored) {
            }
        }
    }
}