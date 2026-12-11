package com.lyaomisu.notas.data;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Persistencia minima en JSON (org.json es nativo de Android, cero
 * dependencias). Formato compacto:
 *   notes.json        {"current":id,"notes":[{"id":1,"t":"Nota 1","bg":0}]}
 *   note_<id>.json    {"s":[[color,grosor,textura,[x,y,p,...]],...],
 *                      "i":[[id,archivo,x,y,w,h],...],
 *                      "t":[{...texto...},...],
 *                      "P":[{"id":..,"p":[x0,x1,y0,y1],
 *                            "r":[rx0,rx1,ry0,ry1],"rs":1,
 *                            "a":[[id,expr,modo,color],...]},...]}
 * Las coordenadas se redondean a 2 decimales para ahorrar tamano.
 */
public final class Storage {

    private static final String DIR = "notas";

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
        try {
            JSONArray arr = new JSONArray();
            for (int i = 0; i < strokes.size(); i++) {
                com.lyaomisu.notas.ink.Stroke s = strokes.get(i);
                JSONArray flat = new JSONArray();
                int n = s.pointCount();
                for (int p = 0; p < n; p++) {
                    flat.put(round2(s.x(p)));
                    flat.put(round2(s.y(p)));
                    flat.put(round2(s.pressure(p)));
                }
                JSONArray st = new JSONArray();
                st.put(s.color);
                st.put(round2(s.width));
                st.put(s.texture);
                st.put(flat);
                arr.put(st);
            }
            if (gen != GEN.get()) return;

            JSONArray imgs = new JSONArray();
            for (int i = 0; i < images.size(); i++) {
                PageImage im = images.get(i);
                JSONArray o = new JSONArray();
                o.put(im.id);
                o.put(im.file);
                o.put(round2(im.x));
                o.put(round2(im.y));
                o.put(round2(im.w));
                o.put(round2(im.h));
                imgs.put(o);
            }

            JSONArray txts = new JSONArray();
            for (int i = 0; i < texts.size(); i++) {
                TextItem t = texts.get(i);
                JSONObject o = new JSONObject();
                o.put("id", t.id);
                o.put("t", t.text);
                o.put("x", round2(t.x));
                o.put("y", round2(t.y));
                o.put("w", round2(t.width));
                o.put("s", round2(t.size));
                o.put("c", t.color);
                o.put("f", t.font);
                o.put("st", t.style);
                txts.put(o);
            }

            JSONObject root = new JSONObject();
            root.put("s", arr);
            if (imgs.length() > 0) root.put("i", imgs);
            if (txts.length() > 0) root.put("t", txts);
            // gráficas: solo se guardan las que tienen funciones
            if (plots != null) {
                JSONArray pa = new JSONArray();
                for (int i = 0; i < plots.size(); i++) {
                    FuncPlot pl = plots.get(i);
                    if (pl.funcs.isEmpty()) continue;
                    JSONObject po = new JSONObject();
                    po.put("id", pl.id);
                    JSONArray fp = new JSONArray();
                    fp.put(round2(pl.plane[0]));
                    fp.put(round2(pl.plane[1]));
                    fp.put(round2(pl.plane[2]));
                    fp.put(round2(pl.plane[3]));
                    po.put("p", fp);
                    JSONArray fr = new JSONArray();
                    fr.put(round2(pl.range[0]));
                    fr.put(round2(pl.range[1]));
                    fr.put(round2(pl.range[2]));
                    fr.put(round2(pl.range[3]));
                    po.put("r", fr);
                    po.put("rs", pl.rangeSet ? 1 : 0);
                    JSONArray fa = new JSONArray();
                    for (int k = 0; k < pl.funcs.size(); k++) {
                        FunctionItem f = pl.funcs.get(k);
                        JSONArray one = new JSONArray();
                        one.put(f.id);
                        one.put(f.expr);
                        one.put(f.mode);
                        one.put(f.color);
                        // vista 3D (opcional: ausente en notas antiguas)
                        one.put(f.yaw);
                        one.put(f.elev);
                        one.put(f.style);
                        fa.put(one);
                    }
                    po.put("a", fa);
                    pa.put(po);
                }
                if (pa.length() > 0) root.put("P", pa);
            }
            String json = root.toString();
            write(c, "note_" + noteId + ".json", json);
        } catch (Exception ignored) {
        }
    }

    public static void loadStrokes(Context c, Note note) {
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

            // gráficas: formato nuevo "P" (lista) o viejo "f" (una sola)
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
                        // vieja sin rango: identidad con el plano, NO fijado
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

    private static double round2(float v) {
        return Math.round(v * 100.0) / 100.0;
    }
}
