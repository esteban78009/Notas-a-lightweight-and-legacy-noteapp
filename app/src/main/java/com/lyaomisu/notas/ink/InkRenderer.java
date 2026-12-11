package com.lyaomisu.notas.ink;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffXfermode;
import android.graphics.Rect;
import android.graphics.RectF;

import com.lyaomisu.notas.config.PenConfig;

/**
 * Dibuja trazas con suavizado (curvas cuadraticas) y grosor variable segun
 * presion. Es una maquina de estados incremental: cada punto nuevo cierra el
 * segmento anterior, de modo que durante la escritura solo se rasteriza el
 * segmento recien agregado (costo constante por evento, ideal para hardware
 * viejo). El mismo codigo sirve para dibujar en vivo y para renderizar trazas
 * completas (reconstruccion de cache, exportacion PDF futura).
 *
 * Tras cada punto se llena {@link #lastSegmentBounds} con la caja del segmento
 * rasterizado, para que el lienzo pueda invalidar solo esa region.
 */
public final class InkRenderer {

    /** Rango del factor de grosor segun presion: p=0 -> 0.5x, p=1 -> 1.4x. */
    private static final float W_MIN = 0.5f;
    private static final float W_SPAN = 0.9f;

    /** [minX, minY, maxX, maxY] del ultimo segmento rasterizado (salida). */
    public final float[] lastSegmentBounds = new float[4];

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint alphaPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final Path path = new Path();

    /** Niveles de grosor para batchear trazos con presion variable. */
    private static final int W_BUCKETS = 16;
    private final Path[] bucketPaths = new Path[W_BUCKETS];
    private final float[] bucketWidths = new float[W_BUCKETS];
    private final boolean[] bucketUsed = new boolean[W_BUCKETS];
    {
        for (int i = 0; i < W_BUCKETS; i++) bucketPaths[i] = new Path();
    }

    // Scratch reutilizable para trazas translucidas: cero GC por trazo,
    // clave al reconstruir caches con texturas de resaltador.
    private Bitmap alphaTmp;
    private Canvas alphaTmpCanvas;
    private final Matrix alphaMatrix = new Matrix();
    private final Rect alphaSrc = new Rect();
    private final RectF alphaDst = new RectF();
    private final Paint alphaClear = new Paint();
    {
        alphaClear.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.CLEAR));
    }

    // Estado incremental del trazo en curso
    private boolean started;   // hay un trazo abierto
    private int pointCount;    // puntos recibidos en el trazo en curso
    private float baseWidth = 1f;
    private float lastX, lastY, lastPressure;
    private float anchorX, anchorY; // inicio del siguiente segmento

    public void reset() {
        started = false;
        pointCount = 0;
        path.rewind();
    }

    /** Inicia un trazo con color y grosor base dados. */
    public void begin(int color, float baseWidthPx) {
        reset();
        paint.setColor(color);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeCap(Paint.Cap.ROUND);
        paint.setStrokeJoin(Paint.Join.ROUND);
        this.baseWidth = baseWidthPx;
        started = true;
    }

    public boolean isStarted() { return started; }

    /**
     * Agrega un punto al trazo en curso y rasteriza el segmento que queda
     * completo gracias a este punto. El primer punto solo se registra.
     */
    public void point(Canvas c, float x, float y, float pressure) {
        if (!started) return;
        pointCount++;
        if (pointCount == 1) {
            // Primer punto: no hay segmento que cerrar todavia.
            lastX = x; lastY = y; lastPressure = pressure;
            anchorX = x; anchorY = y;
            return;
        }
        float midX = (lastX + x) * 0.5f;
        float midY = (lastY + y) * 0.5f;

        path.rewind();
        path.moveTo(anchorX, anchorY);
        path.quadTo(lastX, lastY, midX, midY);
        float w = baseWidth * widthFactor(0.5f * (lastPressure + pressure));
        paint.setStrokeWidth(w);
        c.drawPath(path, paint);

        // Bounds del segmento (control en ultimo punto, extremos anchor y midpoint)
        float pad = w * 0.5f + 1f;
        lastSegmentBounds[0] = Math.min(Math.min(anchorX, lastX), midX) - pad;
        lastSegmentBounds[1] = Math.min(Math.min(anchorY, lastY), midY) - pad;
        lastSegmentBounds[2] = Math.max(Math.max(anchorX, lastX), midX) + pad;
        lastSegmentBounds[3] = Math.max(Math.max(anchorY, lastY), midY) + pad;

        anchorX = midX;
        anchorY = midY;
        lastX = x;
        lastY = y;
        lastPressure = pressure;
    }

    /**
     * Repinta en otro canvas el ultimo segmento ya trazado por {@link #point}.
     * Se usa al cruzar de bloque: el segmento que queda a caballo entre dos
     * caches debe existir en ambas; si solo se pinta en la nueva, la parte que
     * caia en la anterior desaparece hasta que un borrado/undo la reconstruye
     * (se veia como un trazo "a medias" en el borde de la hoja). No altera el
     * estado del trazo.
     */
    public void replayLastSegment(Canvas c) {
        if (pointCount >= 2) c.drawPath(path, paint);
    }

    /** Cierra el trazo: punto final redondeado y cola hasta el ultimo punto real. */
    public void end(Canvas c) {
        end(c, null);
    }

    /**
     * Igual que {@link #end(Canvas)} pero pinta tambien el remate en un segundo
     * canvas. Se usa cuando el trazo cruzo una frontera de bloque y el ultimo
     * punto cayo al otro lado: el bloque anterior necesita la cola hasta el
     * borde para que no quede un corte visible.
     */
    public void end(Canvas c, Canvas extra) {
        if (!started) return;
        if (pointCount == 0) { reset(); return; }

        // Punto redondeado en la ultima posicion (cubre el caso toque-simple).
        float r = baseWidth * widthFactor(lastPressure) * 0.5f;
        path.rewind();
        path.addCircle(lastX, lastY, Math.max(r, 0.75f), Path.Direction.CW);
        paint.setStyle(Paint.Style.FILL);
        c.drawPath(path, paint);
        if (extra != null) extra.drawPath(path, paint);
        paint.setStyle(Paint.Style.STROKE);

        // Cola recta del ultimo punto medio hasta el ultimo punto real.
        if (anchorX != lastX || anchorY != lastY) {
            path.rewind();
            path.moveTo(anchorX, anchorY);
            path.lineTo(lastX, lastY);
            paint.setStrokeWidth(baseWidth * widthFactor(lastPressure));
            c.drawPath(path, paint);
            if (extra != null) extra.drawPath(path, paint);
        }

        float pad = r + 1f;
        lastSegmentBounds[0] = Math.min(lastSegmentBounds[0], lastX - pad);
        lastSegmentBounds[1] = Math.min(lastSegmentBounds[1], lastY - pad);
        lastSegmentBounds[2] = Math.max(lastSegmentBounds[2], lastX + pad);
        lastSegmentBounds[3] = Math.max(lastSegmentBounds[3], lastY + pad);
        reset();
    }

    /** Render completo de una traza ya guardada (mismo suavizado, sin estado en vivo). */
    public void renderStroke(Canvas c, Stroke s) {
        renderStroke(c, s, 0f);
    }

    /**
     * Igual que renderStroke pero con puntos decimados: cuando la resolucion
     * baja (cache de bajo nivel de detalle, zoom alejado) miles de puntos caen
     * sobre el mismo pixel; omitlos no se nota y ahorra muchisimo rasterizado.
     * {@code step} esta en unidades de mundo; <= 0 dibuja todos los puntos.
     */
    public void renderStroke(Canvas c, Stroke s, float step) {
        if (s.texture == PenConfig.TEX_PEN) {
            if (uniformPressure(s)) {
                renderUniform(c, s, step, s.color);
                return;
            }
            renderVariable(c, s, step, s.color);
            return;
        }
        renderAlphaStroke(c, s);
    }

    /** True si todos los puntos comparten presion (figuras sintetizadas y
     *  trazos sin sensor): se pueden pintar enteros en un solo drawPath. */
    private static boolean uniformPressure(Stroke s) {
        int n = s.pointCount();
        if (n < 2) return true;
        float p0 = s.pressure(0);
        for (int i = 1; i < n; i++) {
            if (Math.abs(s.pressure(i) - p0) > 0.02f) return false;
        }
        return true;
    }

    /**
     * Trazo de presion constante en UN solo Path (mismo suavizado por puntos
     * medios que la maquina incremental). Critico para figuras: sin esto una
     * elipse/rectangulo de miles de puntos hacia miles de drawPath y la app
     * se congelaba varios segundos al comprometerla.
     */
    private void renderUniform(Canvas c, Stroke s, float step, int color) {
        int n = s.pointCount();
        paint.setColor(color);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeCap(Paint.Cap.ROUND);
        paint.setStrokeJoin(Paint.Join.ROUND);
        paint.setStrokeWidth(s.width * widthFactor(s.pressure(0)));
        path.rewind();
        if (n == 1) {
            float r = Math.max(s.width * widthFactor(s.pressure(0)) * 0.5f, 0.75f);
            path.addCircle(s.x(0), s.y(0), r, Path.Direction.CW);
            paint.setStyle(Paint.Style.FILL);
            c.drawPath(path, paint);
            return;
        }
        float px = s.x(0), py = s.y(0);
        float lx = px, ly = py;
        float step2 = step * step;
        path.moveTo(px, py);
        for (int i = 1; i < n; i++) {
            float x = s.x(i), y = s.y(i);
            if (step > 0f && i < n - 1) {
                float dx = x - lx, dy = y - ly;
                if (dx * dx + dy * dy < step2) continue;
            }
            float mx = (px + x) * 0.5f, my = (py + y) * 0.5f;
            path.quadTo(px, py, mx, my);
            px = x;
            py = y;
            lx = x;
            ly = y;
        }
        path.lineTo(px, py); // cola hasta el ultimo punto real
        c.drawPath(path, paint);
    }

    /**
     * Trazo completo con presion variable en pocos drawPath. Los segmentos se
     * agrupan en 16 niveles de grosor (imperceptible a 160 dpi) y se pintan en
     * un solo Path por nivel. Antes se hacia un drawPath por segmento: con
     * miles de trazos por bloque, reconstruir una cache tardaba segundos.
     * La geometria es la misma (quadTo por punto medio, topes redondos); solo
     * se cuantiza el grosor.
     */
    private void renderVariable(Canvas c, Stroke s, float step, int color) {
        int n = s.pointCount();
        if (n == 0) return;
        paint.setColor(color);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeCap(Paint.Cap.ROUND);
        paint.setStrokeJoin(Paint.Join.ROUND);
        float wMin = s.width * W_MIN;
        float wMax = s.width * (W_MIN + W_SPAN);
        float wSpan = Math.max(0.0001f, wMax - wMin);
        for (int i = 0; i < W_BUCKETS; i++) {
            bucketPaths[i].rewind();
            bucketUsed[i] = false;
        }
        float ax = s.x(0), ay = s.y(0); // ancla del segmento en curso
        float px = ax, py = ay;         // ultimo punto conservado
        float step2 = step * step;
        for (int i = 1; i < n; i++) {
            float x = s.x(i), y = s.y(i);
            if (step > 0f && i < n - 1) {
                float dx = x - px, dy = y - py;
                if (dx * dx + dy * dy < step2) continue;
            }
            float mx = (px + x) * 0.5f, my = (py + y) * 0.5f;
            float w = s.width * widthFactor(0.5f * (s.pressure(i - 1) + s.pressure(i)));
            int k = (int) ((w - wMin) / wSpan * (W_BUCKETS - 1) + 0.5f);
            if (k < 0) k = 0;
            else if (k >= W_BUCKETS) k = W_BUCKETS - 1;
            Path pth = bucketPaths[k];
            pth.moveTo(ax, ay);
            pth.quadTo(px, py, mx, my);
            bucketUsed[k] = true;
            bucketWidths[k] = wMin + wSpan * (k / (float) (W_BUCKETS - 1));
            ax = mx;
            ay = my;
            px = x;
            py = y;
        }
        for (int k = 0; k < W_BUCKETS; k++) {
            if (!bucketUsed[k]) continue;
            paint.setStrokeWidth(bucketWidths[k]);
            c.drawPath(bucketPaths[k], paint);
        }
        // Punto final redondeado y cola hasta el ultimo punto real.
        float r = s.width * widthFactor(s.pressure(n - 1)) * 0.5f;
        path.rewind();
        path.addCircle(px, py, Math.max(r, 0.75f), Path.Direction.CW);
        paint.setStyle(Paint.Style.FILL);
        c.drawPath(path, paint);
        paint.setStyle(Paint.Style.STROKE);
        if (ax != px || ay != py) {
            path.rewind();
            path.moveTo(ax, ay);
            path.lineTo(px, py);
            paint.setStrokeWidth(s.width * widthFactor(s.pressure(n - 1)));
            c.drawPath(path, paint);
        }
    }

    /** Alimenta la maquina de estados con los puntos de la traza, opcionalmente
     *  decimados (siempre se conservan el primero y el ultimo). */
    private void feedPoints(Canvas c, Stroke s, float step) {
        int n = s.pointCount();
        if (n == 1) {
            point(c, s.x(0), s.y(0), s.pressure(0));
            return;
        }
        if (step <= 0f || n <= 2) {
            for (int i = 0; i < n; i++) {
                point(c, s.x(i), s.y(i), s.pressure(i));
            }
            return;
        }
        float step2 = step * step;
        float lx = s.x(0), ly = s.y(0);
        point(c, lx, ly, s.pressure(0));
        for (int i = 1; i < n - 1; i++) {
            float x = s.x(i), y = s.y(i);
            float dx = x - lx, dy = y - ly;
            if (dx * dx + dy * dy >= step2) {
                point(c, x, y, s.pressure(i));
                lx = x;
                ly = y;
            }
        }
        point(c, s.x(n - 1), s.y(n - 1), s.pressure(n - 1));
    }

    /**
     * Variante barata para zoom muy alejado: dibuja la translucida directo con
     * su alpha (sin bitmap temporal). Las costuras entre segmentos apenas se
     * notan a lo lejos y evita crear/destruir bitmaps por trazo y por cuadro.
     */
    public void renderStrokeFast(Canvas c, Stroke s) {
        renderStrokeFast(c, s, 0f);
    }

    /** renderStrokeFast con decimacion de puntos (ver renderStroke(c, s, step)). */
    public void renderStrokeFast(Canvas c, Stroke s, float step) {
        if (s.texture == PenConfig.TEX_PEN) {
            renderStroke(c, s, step);
            return;
        }
        int n = s.pointCount();
        if (n == 0) return;
        int alpha = PenConfig.TEXTURE_ALPHA[s.texture];
        int col = (s.color & 0x00FFFFFF) | (alpha << 24);
        renderVariable(c, s, step, col);
    }

    /**
     * Traza translucida: se rasteriza entera opaca en un bitmap temporal y se
     * composiciona con el alpha de la textura, evitando que los segmentos
     * solapados se oscurezcan entre si (costuras).
     */
    public void renderAlphaStroke(Canvas c, Stroke s) {
        int n = s.pointCount();
        if (n == 0) return;
        float minX = Float.MAX_VALUE, minY = Float.MAX_VALUE;
        float maxX = -Float.MAX_VALUE, maxY = -Float.MAX_VALUE;
        for (int i = 0; i < n; i++) {
            float x = s.x(i), y = s.y(i);
            if (x < minX) minX = x;
            if (y < minY) minY = y;
            if (x > maxX) maxX = x;
            if (y > maxY) maxY = y;
        }
        float pad = s.width * 1.6f + 2f;
        minX -= pad; minY -= pad; maxX += pad; maxY += pad;
        // 2x de resolucion para nitidez al exportar/zoom
        int bw = Math.max(1, Math.round((maxX - minX) * 2));
        int bh = Math.max(1, Math.round((maxY - minY) * 2));
        if (bw > 4096 || bh > 4096) return; // salvaguarda
        // Reutiliza un unico bitmap scratch: si sirve, se limpia y se
        // reemplaza; si el scratch quedo desproporcionado, se encoge.
        if (alphaTmp != null) {
            long aw = (long) alphaTmp.getWidth() * alphaTmp.getHeight();
            long need = (long) bw * bh;
            boolean fits = alphaTmp.getWidth() >= bw && alphaTmp.getHeight() >= bh;
            if (!fits || (aw > 4 * need && aw > 8_000_000L)) {
                alphaTmp.recycle();
                alphaTmp = null;
                alphaTmpCanvas = null;
            }
        }
        if (alphaTmp == null) {
            alphaTmp = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888);
            alphaTmpCanvas = new Canvas(alphaTmp);
        }
        Canvas tc = alphaTmpCanvas;
        alphaMatrix.reset(); // identidad: limpia solo la region que se usara
        tc.setMatrix(alphaMatrix);
        tc.drawRect(0f, 0f, bw, bh, alphaClear);
        alphaMatrix.setScale(2f, 2f);
        alphaMatrix.postTranslate(-minX, -minY);
        tc.setMatrix(alphaMatrix);
        if (uniformPressure(s)) {
            renderUniform(tc, s, 0f, s.color | 0xFF000000);
        } else {
            renderVariable(tc, s, 0f, s.color | 0xFF000000);
        }
        alphaPaint.setColor(s.color);
        alphaPaint.setAlpha(PenConfig.TEXTURE_ALPHA[s.texture]);
        alphaDst.set(minX, minY, maxX, maxY);
        alphaSrc.set(0, 0, bw, bh);
        c.drawBitmap(alphaTmp, alphaSrc, alphaDst, alphaPaint);
    }

    private static float widthFactor(float pressure) {
        if (pressure < 0f) pressure = 0f;
        if (pressure > 1f) pressure = 1f;
        return W_MIN + W_SPAN * pressure;
    }
}
