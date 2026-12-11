package com.lyaomisu.notas.export;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.pdf.PdfDocument;
import android.os.Handler;
import android.os.Looper;
import android.text.StaticLayout;

import com.lyaomisu.notas.data.FunctionItem;
import com.lyaomisu.notas.data.PageImage;
import com.lyaomisu.notas.data.Storage;
import com.lyaomisu.notas.data.TextItem;
import com.lyaomisu.notas.ink.FunctionRenderer;
import com.lyaomisu.notas.ink.InkRenderer;
import com.lyaomisu.notas.ink.PaperRenderer;
import com.lyaomisu.notas.ink.Stroke;
import com.lyaomisu.notas.ink.StrokeList;
import com.lyaomisu.notas.ink.TextRenderer;

import java.io.File;
import java.io.FileOutputStream;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Exporta el contenido a PDF de forma rapida: render vectorial directo, en un
 * hilo secundario. El lienzo infinito se divide en hojas del alto de la
 * pantalla; solo se exporta desde la primera hasta la ultima hoja con
 * contenido (tinta, imagenes o texto).
 */
public final class PdfExporter {

    public interface Callback {
        /** Se invoca en el hilo principal. pdf == null si fallo (error != null). */
        void onResult(File pdf, String error);
    }

    private PdfExporter() {}

    public static void export(final Context ctx, final StrokeList strokes,
                              final List<PageImage> images, final List<TextItem> texts,
                              final List<com.lyaomisu.notas.data.FuncPlot> plots,
                              final int pageW, final int pageH,
                              final int firstPage, final int lastPage,
                              final float density, final int paperColor,
                              final int paperStyle, final Callback cb) {
        final Handler main = new Handler(Looper.getMainLooper());
        new Thread(new Runnable() {
            @Override
            public void run() {
                PdfDocument doc = null;
                final Map<String, Bitmap> decoded = new HashMap<>();
                try {
                    // pixels del lienzo -> puntos PDF (72pt = 1 pulgada)
                    int ptsW = Math.max(1, Math.round(pageW * 72f / (density * 160f)));
                    int ptsH = Math.max(1, Math.round(pageH * 72f / (density * 160f)));
                    int from = Math.max(0, Math.min(firstPage, lastPage));
                    int to = Math.max(from, Math.max(firstPage, lastPage));
                    boolean dark = luminance(paperColor) < 0.45f;
                    float spacing = 28f * density;

                    doc = new PdfDocument();
                    InkRenderer renderer = new InkRenderer();
                    PaperRenderer paper = new PaperRenderer();
                    Paint imagePaint = new Paint(Paint.FILTER_BITMAP_FLAG);
                    RectF dst = new RectF();
                    float k = (float) ptsW / pageW;

                    // Tinta decimada: en la hoja del PDF 1 px de mundo = k
                    // puntos; omitir puntos a menos de ~1.0 pt de distancia
                    // (el mismo criterio que la cache en pantalla: 1.5 px de
                    // dispositivo) es inapreciable incluso con zoom y ahorra
                    // miles de segmentos por hoja en notas densas.
                    float inkStep = 1.0f / k;

                    // Layouts de texto calculados UNA sola vez para toda la
                    // nota (antes se rehacia por cada hoja: medir texto es
                    // caro y los textos no cambian entre hojas).
                    StaticLayout[] textLayouts = new StaticLayout[texts.size()];
                    for (int n = 0; n < texts.size(); n++) {
                        textLayouts[n] = TextRenderer.layout(texts.get(n));
                    }

                    // Paints de la graficadora creados una vez (antes se
                    // creaban por grafica y por hoja).
                    Paint planePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
                    Paint curvePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
                    curvePaint.setStyle(Paint.Style.STROKE);
                    curvePaint.setStrokeJoin(Paint.Join.ROUND);
                    curvePaint.setStrokeCap(Paint.Cap.ROUND);
                    curvePaint.setStrokeWidth(2.6f);
                    Paint fillPaint = new Paint(Paint.FILTER_BITMAP_FLAG);

                    // funciones: se calculan una vez (este hilo ya es secundario)
                    Map<Long, FunctionRenderer.Rendered> fr = new HashMap<>();
                    computeFuncs(fr, plots);

                    for (int i = from; i <= to; i++) {
                        PdfDocument.PageInfo info =
                                new PdfDocument.PageInfo.Builder(ptsW, ptsH, i - from + 1).create();
                        PdfDocument.Page page = doc.startPage(info);
                        Canvas c = page.getCanvas();
                        c.drawColor(paperColor);
                        c.scale(k, k);
                        float top = i * pageH, bot = top + pageH;
                        // Mundo -> hoja actual. El translate va ANTES del fondo:
                        // cada pagina del PDF solo muestra el rango de mundo
                        // y in [0, pageH], de modo que el papel dibujado en
                        // coords de mundo sin translate caia fuera de la
                        // pagina salvo la primera (bug: solo la hoja 1 salia
                        // con su cuadricula/rayas/puntos; las demas, blanco).
                        int save = c.save();
                        c.translate(0, -top);

                        // fondo de papel alineado a la hoja (el clip es el area
                        // visible de esta pagina, en coords de mundo ya
                        // desplazadas)
                        int clip = c.save();
                        c.clipRect(0, top, pageW, bot);
                        paper.draw(c, paperStyle, 0, top, pageW, bot, spacing, density, dark);
                        c.restoreToCount(clip);

                        // graficadora (debajo de imagenes y tinta)
                        if (!fr.isEmpty()) {
                            drawFuncs(c, plots, fr,
                                    0f, top, (float) pageW, bot, dark, k,
                                    planePaint, curvePaint, fillPaint);
                        }

                        // imagenes
                        for (int n = 0; n < images.size(); n++) {
                            PageImage im = images.get(n);
                            if (im.y > bot || im.y + im.h < top) continue;
                            Bitmap bmp = decoded.get(im.file);
                            if (bmp == null) {
                                bmp = decode(ctx, im.file);
                                if (bmp == null) continue;
                                decoded.put(im.file, bmp);
                            }
                            dst.set(im.x, im.y, im.x + im.w, im.y + im.h);
                            c.drawBitmap(bmp, null, dst, imagePaint);
                        }

                        // texto real (layout ya precalculado)
                        for (int n = 0; n < texts.size(); n++) {
                            TextItem t = texts.get(n);
                            if (t.y > bot) continue;
                            StaticLayout layout = textLayouts[n];
                            if (t.y + layout.getHeight() < top) continue;
                            TextRenderer.draw(c, t, layout);
                        }

                        // tinta (decimada a ~1 pt en la hoja)
                        for (int s = 0; s < strokes.size(); s++) {
                            Stroke st = strokes.get(s);
                            if (strokeTouchesPage(st, top, bot)) {
                                renderer.renderStroke(c, st, inkStep);
                            }
                        }
                        c.restoreToCount(save);
                        doc.finishPage(page);
                    }

                    File dir = new File(ctx.getCacheDir(), "pdf");
                    if (!dir.exists()) dir.mkdirs();
                    File out = new File(dir, "nota-" + System.currentTimeMillis() + ".pdf");
                    // El stream DEBE cerrarse: PdfDocument no hace flush y el
                    // ultimo bloque del BufferedOutputStream (xref, trailer y
                    // ultima pagina) se perdia; el PDF quedaba truncado y los
                    // visores mostraban hojas en blanco al final.
                    try (java.io.BufferedOutputStream os =
                                 new java.io.BufferedOutputStream(
                                         new FileOutputStream(out), 64 * 1024)) {
                        doc.writeTo(os);
                    }
                    if (!pdfLooksComplete(out)) {
                        out.delete();
                        throw new IllegalStateException("PDF incompleto");
                    }
                    final File result = out;
                    main.post(new Runnable() {
                        @Override public void run() { cb.onResult(result, null); }
                    });
                } catch (Exception e) {
                    final String msg = String.valueOf(e.getMessage());
                    main.post(new Runnable() {
                        @Override public void run() { cb.onResult(null, msg); }
                    });
                } finally {
                    if (doc != null) doc.close();
                    for (Bitmap b : decoded.values()) {
                        if (b != null && !b.isRecycled()) b.recycle();
                    }
                }
            }
        }).start();
    }

    /** Lienzo libre: una sola pagina ajustada a la caja del contenido. */
    public static void exportFree(final Context ctx, final StrokeList strokes,
                                  final List<PageImage> images, final List<TextItem> texts,
                                  final List<com.lyaomisu.notas.data.FuncPlot> plots,
                                  final float[] bounds,
                                  final float density, final int paperColor,
                                  final int paperStyle, final Callback cb) {
        if (bounds == null) { cb.onResult(null, "sin contenido"); return; }
        final Handler main = new Handler(Looper.getMainLooper());
        new Thread(new Runnable() {
            @Override
            public void run() {
                PdfDocument doc = null;
                final Map<String, Bitmap> decoded = new HashMap<>();
                try {
                    float margin = 28f * density;
                    float w = Math.max(1f, bounds[2] - bounds[0]) + margin * 2f;
                    float h = Math.max(1f, bounds[3] - bounds[1]) + margin * 2f;
                    // pixeles del lienzo -> puntos PDF (72pt = 1 pulgada)
                    int ptsW = Math.max(1, Math.round(w * 72f / (density * 160f)));
                    int ptsH = Math.max(1, Math.round(h * 72f / (density * 160f)));
                    boolean dark = luminance(paperColor) < 0.45f;

                    doc = new PdfDocument();
                    InkRenderer renderer = new InkRenderer();
                    PaperRenderer paper = new PaperRenderer();
                    Paint imagePaint = new Paint(Paint.FILTER_BITMAP_FLAG);
                    RectF dst = new RectF();
                    float k = (float) ptsW / w;
                    float inkStep = 1.0f / k; // decimacion ~1 pt (ver export())

                    Map<Long, FunctionRenderer.Rendered> fr = new HashMap<>();
                    computeFuncs(fr, plots);

                    Paint planePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
                    Paint curvePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
                    curvePaint.setStyle(Paint.Style.STROKE);
                    curvePaint.setStrokeJoin(Paint.Join.ROUND);
                    curvePaint.setStrokeCap(Paint.Cap.ROUND);
                    curvePaint.setStrokeWidth(2.6f);
                    Paint fillPaint = new Paint(Paint.FILTER_BITMAP_FLAG);

                    PdfDocument.PageInfo info =
                            new PdfDocument.PageInfo.Builder(ptsW, ptsH, 1).create();
                    PdfDocument.Page page = doc.startPage(info);
                    Canvas c = page.getCanvas();
                    c.drawColor(paperColor);
                    c.scale(k, k);
                    c.translate(margin - bounds[0], margin - bounds[1]);

                    float l = bounds[0] - margin, t = bounds[1] - margin;
                    float r = bounds[2] + margin, b = bounds[3] + margin;
                    int save = c.save();
                    c.clipRect(l, t, r, b);
                    paper.draw(c, paperStyle, l, t, r, b, 28f * density, density, dark);
                    c.restoreToCount(save);

                    if (!fr.isEmpty()) {
                        drawFuncs(c, plots, fr, l, t, r, b, dark, k,
                                planePaint, curvePaint, fillPaint);
                    }

                    for (int n = 0; n < images.size(); n++) {
                        PageImage im = images.get(n);
                        Bitmap bmp = decoded.get(im.file);
                        if (bmp == null) {
                            bmp = decode(ctx, im.file);
                            if (bmp == null) continue;
                            decoded.put(im.file, bmp);
                        }
                        dst.set(im.x, im.y, im.x + im.w, im.y + im.h);
                        c.drawBitmap(bmp, null, dst, imagePaint);
                    }
                    for (int n = 0; n < texts.size(); n++) {
                        TextItem tx = texts.get(n);
                        android.text.StaticLayout layout = TextRenderer.layout(tx);
                        TextRenderer.draw(c, tx, layout);
                    }
                    for (int s = 0; s < strokes.size(); s++) {
                        Stroke st = strokes.get(s);
                        if (st.pointCount() == 0) continue;
                        renderer.renderStroke(c, st, inkStep);
                    }
                    doc.finishPage(page);

                    File dir = new File(ctx.getCacheDir(), "pdf");
                    if (!dir.exists()) dir.mkdirs();
                    File out = new File(dir, "nota-" + System.currentTimeMillis() + ".pdf");
                    try (java.io.BufferedOutputStream os =
                                 new java.io.BufferedOutputStream(
                                         new FileOutputStream(out), 64 * 1024)) {
                        doc.writeTo(os);
                    }
                    if (!pdfLooksComplete(out)) {
                        out.delete();
                        throw new IllegalStateException("PDF incompleto");
                    }

                    final File result = out;
                    main.post(new Runnable() {
                        @Override public void run() { cb.onResult(result, null); }
                    });
                } catch (Exception e) {
                    final String msg = String.valueOf(e.getMessage());
                    main.post(new Runnable() {
                        @Override public void run() { cb.onResult(null, msg); }
                    });
                } finally {
                    if (doc != null) doc.close();
                    for (Bitmap bmp : decoded.values()) {
                        if (bmp != null && !bmp.isRecycled()) bmp.recycle();
                    }
                }
            }
        }).start();
    }

    /** Un PDF valido termina con %%EOF; si falta, se perdio el cierre del
     *  stream (el visor mostraria hojas vacias). */
    private static boolean pdfLooksComplete(File f) {
        try (java.io.RandomAccessFile raf = new java.io.RandomAccessFile(f, "r")) {
            long n = raf.length();
            if (n < 32) return false;
            int len = (int) Math.min(1024, n);
            byte[] tail = new byte[len];
            raf.seek(n - len);
            raf.readFully(tail);
            return new String(tail, "ISO-8859-1").contains("%%EOF");
        } catch (Exception e) {
            return false;
        }
    }

    private static Bitmap decode(Context ctx, String file) {
        try {
            File f = Storage.imageFile(ctx, file);
            if (!f.exists()) return null;
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inSampleSize = 2; // suficiente para PDF; ahorra memoria en la tableta
            o.inPreferredConfig = Bitmap.Config.ARGB_8888;
            return BitmapFactory.decodeFile(f.getAbsolutePath(), o);
        } catch (Exception e) {
            return null;
        }
    }

    /** Calcula todas las funciones de todas las gráficas (hilo secundario). */
    private static void computeFuncs(Map<Long, FunctionRenderer.Rendered> out,
                                     List<com.lyaomisu.notas.data.FuncPlot> plots) {
        if (plots == null) return;
        for (int p = 0; p < plots.size(); p++) {
            com.lyaomisu.notas.data.FuncPlot pl = plots.get(p);
            float[] plane = pl.plane, range = pl.range;
            if (pl.funcs.isEmpty() || plane == null
                    || !(plane[1] > plane[0]) || !(plane[3] > plane[2])) continue;
            if (range == null || range.length != 4) {
                range = new float[] { plane[0], plane[1], plane[2], plane[3] };
            }
            for (int i = 0; i < pl.funcs.size(); i++) {
                FunctionItem f = pl.funcs.get(i);
                out.put(f.id, FunctionRenderer.compute(
                        f, plane[0], plane[1], plane[2], plane[3],
                        range[0], range[1], range[2], range[3]));
            }
        }
    }

    /** Plano + funciones de cada gráfica en una pagina del PDF (mismo estilo
     *  que en pantalla). scale = factor mundo->puntos del PDF. Los Paint se
     *  crean una vez por exportacion y se reutilizan en todas las hojas. */
    private static void drawFuncs(Canvas c, List<com.lyaomisu.notas.data.FuncPlot> plots,
                                  Map<Long, FunctionRenderer.Rendered> fr,
                                  float wl, float wt, float wr, float wb,
                                  boolean dark, float scale,
                                  Paint planePaint, Paint curve, Paint fill) {
        if (plots == null || plots.isEmpty()) return;
        for (int p = 0; p < plots.size(); p++) {
            com.lyaomisu.notas.data.FuncPlot pl = plots.get(p);
            float[] plane = pl.plane, range = pl.range;
            if (pl.funcs.isEmpty() || plane == null) continue;
            float x0 = plane[0], x1 = plane[1], y0 = plane[2], y1 = plane[3];
            if (x1 <= x0 || y1 <= y0) continue;
            if (x1 < wl || x0 > wr || y1 < wt || y0 > wb) continue;
            if (range == null || range.length != 4) {
                range = new float[] { x0, x1, y0, y1 };
            }
            // Igual que en pantalla: el contenido del grafico queda recortado
            // a su rectangulo; lo que sobresale del plano no se imprime.
            int save = c.save();
            c.clipRect(x0, y0, x1, y1);
            FunctionRenderer.drawPlane(c, x0, x1, y0, y1,
                    range[0], range[1], range[2], range[3],
                    scale, dark, wl, wt, wr, wb, planePaint);
            for (int i = 0; i < pl.funcs.size(); i++) {
                FunctionItem f = pl.funcs.get(i);
                curve.setColor(f.color); // cada funcion con su color
                FunctionRenderer.drawRendered(c, f, fr.get(f.id), curve, fill);
            }
            c.restoreToCount(save);
        }
    }

    private static boolean strokeTouchesPage(Stroke s, float top, float bot) {
        float pad = s.width * 2f + 4f;
        return s.maxY >= top - pad && s.minY <= bot + pad;
    }

    private static float luminance(int color) {
        return (0.2126f * Color.red(color) + 0.7152f * Color.green(color)
                + 0.0722f * Color.blue(color)) / 255f;
    }
}
