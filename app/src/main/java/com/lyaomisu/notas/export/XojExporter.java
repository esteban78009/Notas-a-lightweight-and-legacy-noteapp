package com.lyaomisu.notas.export;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import com.lyaomisu.notas.config.PenConfig;
import com.lyaomisu.notas.data.TextItem;
import com.lyaomisu.notas.ink.Stroke;
import com.lyaomisu.notas.ink.StrokeList;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.PrintWriter;
import java.util.List;
import java.util.Locale;
import java.util.zip.GZIPOutputStream;

/**
 * Exporta una nota al formato Xournal (.xoj/.xopp): un XML gzip que
 * Xournal++ (y otros visores de Xournal) abren con la tinta EDABLE. El
 * objetivo es la interoperabilidad: seguir editando el manuscrito en otra
 * app, no solo verlo (para eso existe la exportacion PDF, que ademas incluye
 * imagenes y graficas).
 *
 * Alcance v1: trazos (con presion por segmento -> ancho variable), textos
 * insertados y fondo solido; una pagina por hoja del lienzo. Las imagenes y
 * las graficas de funcion NO se incluyen (no tienen equivalente editable en
 * .xoj); para la version completa aplanada esta el PDF.
 *
 * Formato (esquema publico de Xournal++ fileversion 4):
 *   <xournal creator fileversion="4">
 *     <page width height>            (puntos, 1/72 pulgada, origin arriba-izq)
 *       <background type="solid" color="#RRGGBBAA" style="plain"/>
 *       <layer>
 *         <stroke tool color width capStyle ts fn>x0 y0 x1 y1 ...</stroke>
 *         <text font size x y color>texto</text>
 *       </layer>
 *     </page>
 *   </xournal>
 * El atributo width de un trazo es una lista de n numeros (n = puntos): el
 * primero es el ancho nominal y el resto el ancho de cada segmento segun la
 * presion. color va como #RRGGBBAA (alfa al final, al reves que ARGB).
 * Geometria en puntos: 1 px de mundo = 72/(density*160) puntos (la misma
 * conversion que usa PdfExporter).
 */
public final class XojExporter {

    public interface Callback {
        /** Se invoca en el hilo principal. xoj == null si fallo (error != null). */
        void onResult(File xoj, String error);
    }

    private XojExporter() {}

    /** Exportacion por hojas: una pagina <page> por hoja del lienzo. */
    public static void export(final Context ctx, final StrokeList strokes,
                              final List<TextItem> texts,
                              final int pageW, final int pageH,
                              final int firstPage, final int lastPage,
                              final float density, final int paperColor,
                              final Callback cb) {
        run(ctx, cb, new Job() {
            @Override public void body(PrintWriter w) {
                int ptsW = Math.max(1, Math.round(pageW * 72f / (density * 160f)));
                int ptsH = Math.max(1, Math.round(pageH * 72f / (density * 160f)));
                int from = Math.max(0, Math.min(firstPage, lastPage));
                int to = Math.max(from, Math.max(firstPage, lastPage));
                float k = (float) ptsW / pageW;
                for (int i = from; i <= to; i++) {
                    // Hoja i: ocupa y in [i*pageH, (i+1)*pageH); x in [0, pageW].
                    page(w, strokes, texts, 0f, i * pageH, pageW, pageH,
                            ptsW, ptsH, k, paperColor);
                }
            }
        });
    }

    /** Exportacion de lienzo libre: una sola pagina dimensionada al contenido. */
    public static void exportFree(final Context ctx, final StrokeList strokes,
                                  final List<TextItem> texts, final float[] bounds,
                                  final float density, final int paperColor,
                                  final Callback cb) {
        run(ctx, cb, new Job() {
            @Override public void body(PrintWriter w) {
                final float m = 20f; // margen en px de mundo alrededor del contenido
                float worldW = (bounds[2] - bounds[0]) + m * 2;
                float worldH = (bounds[3] - bounds[1]) + m * 2;
                float originX = bounds[0] - m;
                float originY = bounds[1] - m;
                int ptsW = Math.max(1, Math.round(worldW * 72f / (density * 160f)));
                int ptsH = Math.max(1, Math.round(worldH * 72f / (density * 160f)));
                float k = (float) ptsW / worldW;
                page(w, strokes, texts, originX, originY, worldW, worldH,
                        ptsW, ptsH, k, paperColor);
            }
        });
    }

    private interface Job { void body(PrintWriter w); }

    private static void run(final Context ctx, final Callback cb, final Job job) {
        final Handler main = new Handler(Looper.getMainLooper());
        new Thread(new Runnable() {
            @Override public void run() {
                File dir = new File(ctx.getCacheDir(), "pdf"); // cache de exportacion compartido
                if (!dir.exists()) dir.mkdirs();
                File out = new File(dir, "nota-" + System.currentTimeMillis() + ".xoj");
                PrintWriter w = null;
                try {
                    w = new PrintWriter(new GZIPOutputStream(
                            new BufferedOutputStream(new FileOutputStream(out), 16 * 1024)));
                    w.print("<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\n");
                    w.print("<xournal creator=\"Notas\" fileversion=\"4\">\n");
                    job.body(w);
                    w.print("</xournal>\n");
                    w.flush();
                    if (w.checkError()) throw new IllegalStateException("fallo de escritura");
                    final File result = out;
                    main.post(new Runnable() {
                        @Override public void run() { cb.onResult(result, null); }
                    });
                } catch (Exception e) {
                    out.delete();
                    final String msg = String.valueOf(e.getMessage());
                    main.post(new Runnable() {
                        @Override public void run() { cb.onResult(null, msg); }
                    });
                } finally {
                    if (w != null) w.close();
                }
            }
        }).start();
    }

    /**
     * Escribe una <page>: fondo solido + una capa con los trazos/textos cuya
     * hoja es esta. (originX, originY) = esquina superior izquierda en px de
     * mundo; (worldW, worldH) = tamano de la hoja en px de mundo.
     */
    private static void page(PrintWriter w, StrokeList strokes, List<TextItem> texts,
                             float originX, float originY, float worldW, float worldH,
                             int ptsW, int ptsH, float k, int paperColor) {
        float bot = originY + worldH;
        w.print("  <page width=\"" + num(ptsW) + "\" height=\"" + num(ptsH) + "\">\n");
        w.print("    <background type=\"solid\" color=\"" + color(paperColor, -1) + "\" style=\"plain\"/>\n");
        w.print("    <layer>\n");
        // Trazos que tocan esta hoja (bounds precalculados del trazo).
        for (int s = 0; s < strokes.size(); s++) {
            Stroke st = strokes.get(s);
            if (st.pointCount() < 2) continue;
            float eps = st.width; // el grosor puede asomar apenas fuera del bounds
            if (st.maxY + eps < originY || st.minY - eps > bot) continue;
            stroke(w, st, originX, originY, k);
        }
        // Textos cuya parte superior cae en esta hoja.
        if (texts != null) {
            for (int n = 0; n < texts.size(); n++) {
                TextItem t = texts.get(n);
                if (t.y < originY || t.y >= bot) continue;
                text(w, t, originX, originY, k);
            }
        }
        w.print("    </layer>\n");
        w.print("  </page>\n");
    }

    private static void stroke(PrintWriter w, Stroke st, float originX, float originY, float k) {
        int n = st.pointCount();
        float basePts = st.width * k;
        w.print("      <stroke tool=\"" + tool(st.texture) + "\" color=\""
                + color(st.color, st.texture) + "\" width=\"");
        // Ancho nominal + un ancho por segmento segun la presion (n numeros).
        w.print(num(basePts));
        for (int i = 1; i < n; i++) {
            float p = st.pressure(i);
            if (p < 0.05f) p = 0.05f;
            if (p > 1f) p = 1f;
            w.print(" " + num(basePts * p));
        }
        w.print("\" capStyle=\"round\" ts=\"0\" fn=\"\">");
        for (int i = 0; i < n; i++) {
            if (i > 0) w.print(" ");
            w.print(num((st.x(i) - originX) * k) + " " + num((st.y(i) - originY) * k));
        }
        w.print("</stroke>\n");
    }

    private static void text(PrintWriter w, TextItem t, float originX, float originY, float k) {
        w.print("      <text font=\"" + font(t.font, t.style) + "\" size=\"" + num(t.size * k)
                + "\" x=\"" + num((t.x - originX) * k) + "\" y=\"" + num((t.y - originY) * k)
                + "\" color=\"" + color(t.color, -1) + "\">");
        w.print(escape(t.text));
        w.print("</text>\n");
    }

    /** tool de Xournal: resaltador -> highlighter; el resto -> pen. */
    private static String tool(int texture) {
        return texture == PenConfig.TEX_HIGHLIGHT ? "highlighter" : "pen";
    }

    /** ARGB (0xAARRGGBB) -> #RRGGBBAA, aplicando el alpha de la textura. texture<0 = sin textura. */
    private static String color(int argb, int texture) {
        int a = (argb >>> 24) & 0xFF;
        if (texture >= 0 && texture < PenConfig.TEXTURE_ALPHA.length) {
            a = a * PenConfig.TEXTURE_ALPHA[texture] / 255;
        }
        int r = (argb >> 16) & 0xFF, g = (argb >> 8) & 0xFF, b = argb & 0xFF;
        return String.format(Locale.US, "#%02X%02X%02X%02X", r, g, b, a);
    }

    private static String font(int font, int style) {
        StringBuilder sb = new StringBuilder();
        switch (font) {
            case TextItem.FONT_SERIF: sb.append("Serif"); break;
            case TextItem.FONT_MONO: sb.append("Monospace"); break;
            default: sb.append("Sans"); break;
        }
        if (style == TextItem.STYLE_BOLD || style == TextItem.STYLE_BOLD_ITALIC) sb.append(" Bold");
        if (style == TextItem.STYLE_ITALIC || style == TextItem.STYLE_BOLD_ITALIC) sb.append(" Italic");
        return sb.toString();
    }

    private static String escape(String s) {
        StringBuilder sb = new StringBuilder(s.length() + 16);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '&': sb.append("&amp;"); break;
                case '<': sb.append("&lt;"); break;
                case '>': sb.append("&gt;"); break;
                default: sb.append(c);
            }
        }
        return sb.toString();
    }

    /** Numero con 2 decimales (puntos); suficiente precision y archivo compacto. */
    private static String num(float v) {
        return String.format(Locale.US, "%.2f", v);
    }
}