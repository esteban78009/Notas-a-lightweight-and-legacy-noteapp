package com.lyaomisu.notas.export;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.os.Handler;
import android.os.Looper;
import android.util.Base64;

import com.lyaomisu.notas.config.PenConfig;
import com.lyaomisu.notas.data.FuncPlot;
import com.lyaomisu.notas.data.FunctionItem;
import com.lyaomisu.notas.data.PageImage;
import com.lyaomisu.notas.data.Storage;
import com.lyaomisu.notas.data.TextItem;
import com.lyaomisu.notas.ink.FunctionRenderer;
import com.lyaomisu.notas.ink.Stroke;
import com.lyaomisu.notas.ink.StrokeList;

import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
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
 * app, no solo verlo.
 *
 * Incluye: trazos (presion por segmento -> ancho variable), textos
 * insertados, imagenes incrustadas y graficas de funcion. Como .xoj no tiene
 * un elemento nativo de "gráfica de función", cada gráfica se RASTRIZA a un
 * PNG (reutilizando el mismo renderizador que la app y el PDF) y se incrusta
 * como <image>; se ve idéntica, aunque ya no es editable como función.
 *
 * Formato (esquema publico de Xournal++ fileversion 4):
 *   <xournal creator fileversion="4">
 *     <page width height>            (puntos, 1/72 pulgada, origin arriba-izq)
 *       <background type="solid" color="#RRGGBBAA" style="plain"/>
 *       <layer>
 *         <image left top right bottom>base64-PNG</image>
 *         <text font size x y color>texto</text>
 *         <stroke tool color width capStyle ts fn>x0 y0 x1 y1 ...</stroke>
 *       </layer>
 *     </page>
 *   </xournal>
 * El <image> lleva la caja {left,top,right,bottom} en puntos y el PNG en
 * base64 como texto. El width de un trazo es una lista de n numeros (n =
 * puntos): nominal + un ancho por segmento segun la presion. color es
 * #RRGGBBAA (alfa al reves que ARGB). Geometria en puntos: 1 px de mundo =
 * 72/(density*160) puntos (la misma conversion que PdfExporter).
 *
 * Orden de capas (z-order, igual que la exportacion PDF): graficas, imagenes,
 * textos y al final la tinta (queda encima).
 */
public final class XojExporter {

    /** Escala de rasterizado de graficas (px de bitmap por px de mundo). */
    private static final float RENDER_SCALE = 2.0f;
    /** Tope de dimension del bitmap de una gráfica (memoria en la tableta). */
    private static final int MAX_BITMAP_DIM = 1600;

    public interface Callback {
        /** Se invoca en el hilo principal. xoj == null si fallo (error != null). */
        void onResult(File xoj, String error);
    }

    private XojExporter() {}

    /** Exportacion por hojas: una pagina <page> por hoja del lienzo. */
    public static void export(final Context ctx, final StrokeList strokes,
                              final List<PageImage> images, final List<TextItem> texts,
                              final List<FuncPlot> plots,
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
                boolean dark = isDark(paperColor);
                for (int i = from; i <= to; i++) {
                    // Hoja i: y in [i*pageH, (i+1)*pageH); x in [0, pageW].
                    page(w, ctx, strokes, images, texts, plots,
                            0f, i * pageH, pageW, pageH, ptsW, ptsH, k, paperColor, dark);
                }
            }
        });
    }

    /** Exportacion de lienzo libre: una sola pagina dimensionada al contenido. */
    public static void exportFree(final Context ctx, final StrokeList strokes,
                                  final List<PageImage> images, final List<TextItem> texts,
                                  final List<FuncPlot> plots, final float[] bounds,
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
                boolean dark = isDark(paperColor);
                page(w, ctx, strokes, images, texts, plots,
                        originX, originY, worldW, worldH, ptsW, ptsH, k, paperColor, dark);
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
     * Escribe una <page>: fondo solido + una capa con el contenido de esta hoja
     * en z-order (graficas, imagenes, textos, tinta). (originX, originY) =
     * esquina superior izquierda en px de mundo; (worldW, worldH) = tamano de
     * la hoja en px de mundo.
     */
    private static void page(PrintWriter w, Context ctx, StrokeList strokes,
                             List<PageImage> images, List<TextItem> texts, List<FuncPlot> plots,
                             float originX, float originY, float worldW, float worldH,
                             int ptsW, int ptsH, float k, int paperColor, boolean dark) {
        float bot = originY + worldH;
        w.print("  <page width=\"" + num(ptsW) + "\" height=\"" + num(ptsH) + "\">\n");
        w.print("    <background type=\"solid\" color=\"" + color(paperColor, -1) + "\" style=\"plain\"/>\n");
        w.print("    <layer>\n");
        // Graficas: se rasterizan a PNG y van como <image>. Una grafica cuyo
        // plano abarca varias hojas se emite en cada hoja que pisa, pero con
        // SOLO la porccion que le toca (se rasteriza únicamente esa region):
        // asi no se pierde nada y la imagen no se duplica entre paginas.
        if (plots != null) {
            for (int i = 0; i < plots.size(); i++) {
                FuncPlot pl = plots.get(i);
                float[] plane = pl.plane;
                if (pl.funcs.isEmpty() || plane == null || plane.length < 4) continue;
                float x0 = plane[0], x1 = plane[1], y0 = plane[2], y1 = plane[3];
                if (!(x1 > x0) || !(y1 > y0)) continue;
                // interseccion del plano de la grafica con esta hoja
                float rx0 = Math.max(x0, originX), rx1 = Math.min(x1, originX + worldW);
                float ry0 = Math.max(y0, originY), ry1 = Math.min(y1, originY + worldH);
                if (!(rx1 > rx0) || !(ry1 > ry0)) continue; // no pisa esta hoja
                Bitmap bmp = rasterizePlotRegion(pl, dark, rx0, ry0, rx1, ry1);
                if (bmp != null) {
                    emitImage(w, bmp, rx0, ry0, rx1, ry1, originX, originY, k);
                    bmp.recycle();
                }
            }
        }
        // Imagenes insertadas cuya parte superior cae en esta pagina.
        if (images != null) {
            for (int i = 0; i < images.size(); i++) {
                PageImage im = images.get(i);
                if (im.y < originY || im.y >= bot) continue;
                Bitmap bmp = decodeImage(ctx, im.file);
                if (bmp != null) {
                    emitImage(w, bmp, im.x, im.y, im.x + im.w, im.y + im.h,
                            originX, originY, k);
                    bmp.recycle();
                }
            }
        }
        // Textos cuya parte superior cae en esta pagina.
        if (texts != null) {
            for (int n = 0; n < texts.size(); n++) {
                TextItem t = texts.get(n);
                if (t.y < originY || t.y >= bot) continue;
                text(w, t, originX, originY, k);
            }
        }
        // Tinta (queda encima): trazos que tocan esta hoja.
        for (int s = 0; s < strokes.size(); s++) {
            Stroke st = strokes.get(s);
            if (st.pointCount() < 2) continue;
            float eps = st.width; // el grosor puede asomar apenas fuera del bounds
            if (st.maxY + eps < originY || st.minY - eps > bot) continue;
            stroke(w, st, originX, originY, k);
        }
        w.print("    </layer>\n");
        w.print("  </page>\n");
    }

    /**
     * Dibuja una gráfica (cuadricula + funciones) recortada a la region de
     * mundo [rx0,ry0,rx1,ry1] (la interseccion del plano de la grafica con una
     * pagina) en un Bitmap transparente, reutilizando FunctionRenderer (el
     * mismo que la app y el PDF). Corre en el hilo de exportacion. La grafica
     * se dibuja en coordenadas de mundo; lo que cae fuera de la region queda
     * fuera del bitmap y se recorta solo. Devuelve null si no se puede.
     */
    private static Bitmap rasterizePlotRegion(FuncPlot pl, boolean dark,
                                              float rx0, float ry0, float rx1, float ry1) {
        float[] plane = pl.plane, range = pl.range;
        if (plane == null || plane.length < 4) return null;
        float x0 = plane[0], x1 = plane[1], y0 = plane[2], y1 = plane[3];
        float worldW = rx1 - rx0, worldH = ry1 - ry0;
        if (!(worldW > 0) || !(worldH > 0)) return null;
        if (range == null || range.length != 4) range = new float[] { x0, x1, y0, y1 };
        float rs = RENDER_SCALE;
        float biggest = Math.max(worldW, worldH);
        if (biggest * rs > MAX_BITMAP_DIM) rs = MAX_BITMAP_DIM / biggest;
        int W = Math.max(1, Math.round(worldW * rs));
        int H = Math.max(1, Math.round(worldH * rs));
        Bitmap bmp = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888);
        bmp.eraseColor(0); // transparente: se ve el fondo de papel del .xoj
        Canvas c = new Canvas(bmp);
        c.scale(rs, rs);
        c.translate(-rx0, -ry0); // la esquina de la region va a (0,0) del bitmap
        Paint planePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        Paint curve = new Paint(Paint.ANTI_ALIAS_FLAG);
        curve.setStyle(Paint.Style.STROKE);
        curve.setStrokeJoin(Paint.Join.ROUND);
        curve.setStrokeCap(Paint.Cap.ROUND);
        curve.setStrokeWidth(2.6f); // unidades de mundo, igual que PdfExporter
        Paint fill = new Paint(Paint.FILTER_BITMAP_FLAG);
        FunctionRenderer.drawPlane(c, x0, x1, y0, y1,
                range[0], range[1], range[2], range[3],
                rs, dark, rx0, ry0, rx1, ry1, planePaint);
        for (int i = 0; i < pl.funcs.size(); i++) {
            FunctionItem f = pl.funcs.get(i);
            FunctionRenderer.Rendered r = FunctionRenderer.compute(
                    f, x0, x1, y0, y1, range[0], range[1], range[2], range[3]);
            curve.setColor(f.color);
            FunctionRenderer.drawRendered(c, f, r, curve, fill);
        }
        return bmp;
    }

    private static Bitmap decodeImage(Context ctx, String file) {
        try {
            File f = Storage.imageFile(ctx, file);
            if (!f.exists()) return null;
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inSampleSize = 2; // suficiente y amable con la RAM de la tableta
            o.inPreferredConfig = Bitmap.Config.ARGB_8888;
            return BitmapFactory.decodeFile(f.getAbsolutePath(), o);
        } catch (Exception e) {
            return null;
        }
    }

    /** Emite un <image> con la caja (mundo) convertida a puntos de la pagina. */
    private static void emitImage(PrintWriter w, Bitmap bmp,
                                  float wl, float wt, float wr, float wb,
                                  float originX, float originY, float k) {
        byte[] png = pngBytes(bmp);
        if (png == null || png.length == 0) return;
        String b64 = Base64.encodeToString(png, Base64.NO_WRAP);
        float left = (wl - originX) * k, top = (wt - originY) * k;
        float right = (wr - originX) * k, bottom = (wb - originY) * k;
        w.print("      <image left=\"" + num(left) + "\" top=\"" + num(top)
                + "\" right=\"" + num(right) + "\" bottom=\"" + num(bottom) + "\">");
        w.print(b64);
        w.print("</image>\n");
    }

    private static byte[] pngBytes(Bitmap bmp) {
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream(16384);
            bmp.compress(Bitmap.CompressFormat.PNG, 100, bos);
            return bos.toByteArray();
        } catch (Exception e) {
            return null;
        }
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

    private static boolean isDark(int color) {
        float lum = (0.2126f * ((color >> 16) & 0xFF) + 0.7152f * ((color >> 8) & 0xFF)
                + 0.0722f * (color & 0xFF)) / 255f;
        return lum < 0.45f;
    }
}