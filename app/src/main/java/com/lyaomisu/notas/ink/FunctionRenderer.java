package com.lyaomisu.notas.ink;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.DashPathEffect;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PathEffect;
import android.graphics.RectF;

import com.lyaomisu.notas.calc.FunctionParser;
import com.lyaomisu.notas.calc.Inequality;
import com.lyaomisu.notas.data.FunctionItem;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;

/**
 * Calculo y dibujo de funciones graficadas. El plano comun es el rectangulo
 * FISICO en el lienzo; el rango (rx, ry) es el intervalo MATEMATICO que se
 * evalua: cada punto (x, f(x)) se mapea/estira al plano. El calculo se hace
 * UNA vez por funcion, plano y rango, en un hilo secundario, y se cachea:
 * pan/zoom solo re-dibuja el resultado en coordenadas de mundo.
 */
public final class FunctionRenderer {

    private FunctionRenderer() {}

    /** Punteado de los bordes estrictos (< y >). */
    private static final PathEffect INEQ_DASH =
            new DashPathEffect(new float[] { 7f, 5f }, 0f);

    /** Resultado cacheado de una funcion, ya en coordenadas de mundo. */
    public static final class Rendered {
        /** Curvas de f(x); cada Path esta en coords de mundo. */
        public final List<Path> curves;
        /** Superficie 3D z = f(x,y) rasterizada, o null. */
        public final Bitmap surface;
        /** Rectangulo de mundo donde se coloca [surface], o null. */
        public final RectF surfRect;
        /** Rectangulo de mundo del plano al que pertenece. */
        public final RectF plane;
        /** Region sombreada de una inecuacion (ARGB con alfa), o null. */
        public final Bitmap region;
        /** Bordes de la region (d(x,y)=0) en coords de mundo, o null. */
        public final List<Path> boundary;
        /** true si el borde es estricto (< o >) y se dibuja punteado. */
        public final boolean dashed;

        Rendered(List<Path> curves, Bitmap surface, RectF surfRect, RectF plane) {
            this(curves, surface, surfRect, plane, null, null, false);
        }

        Rendered(List<Path> curves, Bitmap surface, RectF surfRect, RectF plane,
                 Bitmap region, List<Path> boundary, boolean dashed) {
            this.curves = curves;
            this.surface = surface;
            this.surfRect = surfRect;
            this.plane = plane;
            this.region = region;
            this.boundary = boundary;
            this.dashed = dashed;
        }
    }

    // ---------------------------------------------------------------- calculo

    /** Calcula una funcion: evalua el rango matematico [rx0,rx1]x[ry0,ry1] y
     *  mapea los puntos al plano fisico [x0,x1]x[y0,y1]. Debe correr en un
     *  hilo secundario; lanza solo excepciones de runtime (la UI las ignora). */
    public static Rendered compute(FunctionItem f, float x0, float x1,
                                   float y0, float y1,
                                   float rx0, float rx1, float ry0, float ry1) {
        RectF plane = new RectF(x0, y0, x1, y1);
        float w = x1 - x0, h = y1 - y0;
        float rw = rx1 - rx0, rh = ry1 - ry0;
        if (!(w > 0) || !(h > 0) || !(rw > 0) || !(rh > 0)) {
            return new Rendered(null, null, null, plane);
        }
        try {
            if (f.mode == FunctionItem.MODE_INEQ) {
                return computeInequality(Inequality.compile(f.expr),
                        x0, x1, y0, y1, rx0, rx1, ry0, ry1, plane, f.color);
            }
            boolean allowY = f.mode == FunctionItem.MODE_IMPLICIT;
            FunctionParser.Compiled fn = FunctionParser.compile(f.expr, allowY);
            if (f.mode == FunctionItem.MODE_IMPLICIT) {
                return computeSurface(fn, x0, x1, y0, y1, rx0, rx1, ry0, ry1,
                        plane, f.color, f.yaw, f.elev, f.style);
            }
            return computeCurve(fn, x0, x1, y0, y1, rx0, rx1, ry0, ry1, plane);
        } catch (Exception e) {
            // expresion invalida o error raro: se ignora (la UI valida antes)
            return new Rendered(null, null, null, plane);
        }
    }

    /** f(x): poligonales muestreadas en el rango. Lo que se sale del rango
     *  [ry0,ry1] NO se pinta: la curva se corta interpolando el cruce con el
     *  borde (así las asintotas de tan/1/x separan ramas solas). */
    private static Rendered computeCurve(FunctionParser.Compiled fn,
                                         float x0, float x1, float y0, float y1,
                                         float rx0, float rx1, float ry0, float ry1,
                                         RectF plane) {
        float w = x1 - x0, h = y1 - y0;
        float rw = rx1 - rx0, rh = ry1 - ry0;
        int samples = clampInt(Math.round(w / 1.5f), 240, 1600);
        double step = rw / samples;
        float kx = w / rw, ky = h / rh;

        List<Path> curves = new ArrayList<>();
        Path cur = null;
        boolean prevInside = false;
        double prevMx = Double.NaN, prevRaw = Double.NaN;
        for (int i = 0; i <= samples; i++) {
            double mx = rx0 + i * step;
            double raw;
            try { raw = fn.eval(mx, 0); } catch (Exception e) { raw = Double.NaN; }
            boolean finite = !Double.isNaN(raw) && !Double.isInfinite(raw);
            if (!finite) {
                if (cur != null) { curves.add(cur); cur = null; }
                prevInside = false;
                prevRaw = Double.NaN;
                continue;
            }
            double wx = x0 + (mx - rx0) * kx;
            if (raw >= ry0 && raw <= ry1) {
                // dentro del rango
                if (!prevInside && !Double.isNaN(prevRaw)) {
                    // reentrada: empieza la rama en el cruce con el borde
                    double bound = prevRaw > ry1 ? ry1 : ry0;
                    double t = (bound - prevRaw) / (raw - prevRaw);
                    double mxClip = prevMx + t * (mx - prevMx);
                    cur = new Path();
                    cur.moveTo((float) (x0 + (mxClip - rx0) * kx),
                            (float) (y1 - (bound - ry0) * ky));
                } else if (cur == null) {
                    cur = new Path();
                    cur.moveTo((float) wx, (float) (y1 - (raw - ry0) * ky));
                    prevInside = true;
                    prevMx = mx; prevRaw = raw;
                    continue;
                }
                cur.lineTo((float) wx, (float) (y1 - (raw - ry0) * ky));
            } else if (prevInside && cur != null) {
                // salida del rango: termina en el cruce con el borde y corta.
                // El borde lo marca el valor ACTUAL (raw), no el anterior: con
                // prevRaw (siempre dentro del rango) el cruce caía siempre en
                // ry0 y la curva saltaba de un borde al otro (linea fantasma).
                double bound = raw > ry1 ? ry1 : ry0;
                double t = (bound - prevRaw) / (raw - prevRaw);
                double mxClip = prevMx + t * (mx - prevMx);
                cur.lineTo((float) (x0 + (mxClip - rx0) * kx),
                        (float) (y1 - (bound - ry0) * ky));
                curves.add(cur);
                cur = null;
            }
            prevInside = raw >= ry0 && raw <= ry1;
            prevMx = mx;
            prevRaw = raw;
        }
        if (cur != null) curves.add(cur);
        return new Rendered(curves, null, null, plane);
    }

    /** f(x,y): superficie 3D (z = f(x,y)) proyectada con los angulos de vista
     *  elegidos por el usuario (yaw = rotacion, elev = inclinacion de camara)
     *  y ajustada al plano. style: 0 solida, 1 malla (wireframe), 2 ambas.
     *  Se rasteriza UNA vez en un hilo secundario; pan/zoom solo re-escala
     *  el bitmap resultante. Debe correr en un hilo secundario. */
    private static Rendered computeSurface(FunctionParser.Compiled fn,
                                           float x0, float x1, float y0, float y1,
                                           float rx0, float rx1, float ry0, float ry1,
                                           RectF plane, int color,
                                           float yawDeg, float elevDeg, int style) {
        float w = x1 - x0, h = y1 - y0;
        float rw = rx1 - rx0, rh = ry1 - ry0;
        int cols = clampInt(Math.round(w / 6f), 30, 64);
        int rows = clampInt(Math.round(h / 6f), 30, 64);
        int gw = cols + 1;
        double[] z = new double[gw * (rows + 1)];
        boolean[] ok = new boolean[z.length];
        double zmin = Double.MAX_VALUE, zmax = -Double.MAX_VALUE;
        int good = 0;
        for (int j = 0; j <= rows; j++) {
            double my = ry0 + rh * j / rows;
            for (int i = 0; i <= cols; i++) {
                double v;
                try { v = fn.eval(rx0 + rw * i / cols, my); }
                catch (Exception e) { v = Double.NaN; }
                int idx = j * gw + i;
                if (!Double.isNaN(v) && !Double.isInfinite(v)) {
                    ok[idx] = true;
                    z[idx] = v;
                    good++;
                    if (v < zmin) zmin = v;
                    if (v > zmax) zmax = v;
                }
            }
        }
        double span = zmax - zmin;
        if (good < 12 || !(span > 0)) {
            return new Rendered(null, null, null, plane);
        }

        // Proyeccion axonométrica: dominio normalizado a -0.5..0.5 y altura
        // relativa a z. "a" es la distancia a lo largo de la vista (orden del
        // pintor); elev=90 cae de pico, elev=-90 desde abajo, 0 de perfil.
        double cy = Math.cos(Math.toRadians(yawDeg)), sy = Math.sin(Math.toRadians(yawDeg));
        double se = Math.sin(Math.toRadians(elevDeg)), ce = Math.cos(Math.toRadians(elevDeg));
        double hScale = 0.85;
        double invSpan = 1 / span;
        double[] dep = new double[z.length];
        float[] qx = new float[z.length];
        float[] qy = new float[z.length];
        float minX = Float.MAX_VALUE, maxX = -Float.MAX_VALUE;
        float minY = Float.MAX_VALUE, maxY = -Float.MAX_VALUE;
        for (int j = 0; j <= rows; j++) {
            double v = j / (double) rows - 0.5;
            for (int i = 0; i <= cols; i++) {
                int idx = j * gw + i;
                if (!ok[idx]) continue;
                double u = i / (double) cols - 0.5;
                double a = u * sy + v * cy;
                double hgt = ((z[idx] - zmin) * invSpan - 0.5) * hScale;
                double fx = u * cy - v * sy;
                double fy = a * se - hgt * ce;
                // distancia al observador segun la direccion de la camara
                dep[idx] = a * ce + hgt * se;
                qx[idx] = (float) fx;
                qy[idx] = (float) fy;
                if (fx < minX) minX = (float) fx;
                if (fx > maxX) maxX = (float) fx;
                if (fy < minY) minY = (float) fy;
                if (fy > maxY) maxY = (float) fy;
            }
        }
        float bwf = maxX - minX, bhf = maxY - minY;
        if (!(bwf > 0.0001f) || !(bhf > 0.0001f)) {
            return new Rendered(null, null, null, plane);
        }

        // Rasterizado: bitmap lo bastante grande para verse nítido en pantalla
        int bw = clampInt(Math.round(Math.max(w, h) * 1.15f), 360, 760);
        int bh = clampInt(Math.round(bw * bhf / bwf), 240, 760);
        Bitmap bmp = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888);
        Canvas oc = new Canvas(bmp);
        float k = Math.min(bw / bwf, bh / bhf);
        float ox = (bw - bwf * k) * 0.5f - minX * k;
        float oy = (bh - bhf * k) * 0.5f - minY * k;

        // Orden del pintor: las celdas lejanas (a pequeño) primero.
        Integer[] order = new Integer[cols * rows];
        double[] depth = new double[order.length];
        for (int j = 0; j < rows; j++) {
            for (int i = 0; i < cols; i++) {
                int c = j * cols + i;
                int i0 = j * gw + i;
                depth[c] = (dep[i0] + dep[i0 + 1]
                          + dep[i0 + gw] + dep[i0 + gw + 1]) * 0.25;
                order[c] = c;
            }
        }
        java.util.Arrays.sort(order,
                (p, q) -> Double.compare(depth[p], depth[q]));

        boolean doFill = style != FunctionItem.STYLE_MESH;
        boolean doLines = style != FunctionItem.STYLE_SOLID;
        Paint q = new Paint(Paint.ANTI_ALIAS_FLAG);
        for (int oi = 0; oi < order.length; oi++) {
            int c = order[oi];
            int i0 = (c / cols) * gw + (c % cols);
            if (!ok[i0] || !ok[i0 + 1] || !ok[i0 + gw + 1] || !ok[i0 + gw]) continue;
            double zv = (z[i0] + z[i0 + 1] + z[i0 + gw + 1] + z[i0 + gw]) * 0.25;
            int col = rampColor((float) ((zv - zmin) * invSpan));
            if (doFill) {
                // sombra segun la pendiente (normales aproximadas de la celda)
                double su = (z[i0 + 1] - z[i0] + z[i0 + gw + 1] - z[i0 + gw])
                        * invSpan * hScale * cols * 0.5;
                double sv = (z[i0 + gw] - z[i0] + z[i0 + gw + 1] - z[i0 + 1])
                        * invSpan * hScale * rows * 0.5;
                double nl = 1 / Math.sqrt(su * su + sv * sv + 1);
                double dot = (0.45 * su + 0.45 * sv + 0.77) * nl;
                if (dot < 0) dot = 0;
                col = shadeColor(col, 0.45 + 0.55 * dot);
            }
            Path cell = new Path();
            cell.moveTo(qx[i0] * k + ox, qy[i0] * k + oy);
            cell.lineTo(qx[i0 + 1] * k + ox, qy[i0 + 1] * k + oy);
            cell.lineTo(qx[i0 + gw + 1] * k + ox, qy[i0 + gw + 1] * k + oy);
            cell.lineTo(qx[i0 + gw] * k + ox, qy[i0 + gw] * k + oy);
            cell.close();
            if (doFill) {
                q.setStyle(Paint.Style.FILL);
                q.setColor(col);
                oc.drawPath(cell, q);
            }
            if (doLines) {
                // malla pura: color elegido; solida+malla: sella junturas
                q.setStyle(Paint.Style.STROKE);
                q.setStrokeWidth(1.2f);
                q.setColor(style == FunctionItem.STYLE_MESH ? color : col);
                oc.drawPath(cell, q);
            }
        }

        // destino dentro del plano, conservando la proporcion del bitmap
        float pad = Math.min(w, h) * 0.05f;
        RectF dst = new RectF(x0 + pad, y0 + pad, x1 - pad, y1 - pad);
        float ar = bw / (float) bh;
        if (dst.width() / dst.height() > ar) {
            float nw = dst.height() * ar;
            dst.left += (dst.width() - nw) * 0.5f;
            dst.right = dst.left + nw;
        } else {
            float nh = dst.width() / ar;
            dst.top += (dst.height() - nh) * 0.5f;
            dst.bottom = dst.top + nh;
        }
        return new Rendered(null, bmp, dst, plane);
    }

    /** Inecuacion en R²: region sombreada + borde d(x,y)=0. La region se
     *  rasteriza con alfa para que varias inecuaciones se mezclen donde se
     *  solapan; el borde queda vectorial (nitido al hacer zoom y en el PDF). */
    private static Rendered computeInequality(Inequality ineq,
                                              float x0, float x1, float y0, float y1,
                                              float rx0, float rx1, float ry0, float ry1,
                                              RectF plane, int color) {
        float w = x1 - x0, h = y1 - y0;
        float rw = rx1 - rx0, rh = ry1 - ry0;
        if (!(w > 0) || !(h > 0) || !(rw > 0) || !(rh > 0)) {
            return new Rendered(null, null, null, plane);
        }
        float maxDim = Math.max(w, h);
        int hi = clampInt(Math.round(maxDim / 1.5f), 200, 440);
        int bw = Math.max(2, Math.round(hi * w / maxDim));
        int bh = Math.max(2, Math.round(hi * h / maxDim));
        // alfa ~31%: el solape de dos regiones se ve mas oscuro y mezcla
        int fill = (color & 0x00FFFFFF) | 0x50000000;
        int[] px = new int[bw * bh];
        for (int j = 0; j < bh; j++) {
            double my = ry1 - (j + 0.5) * rh / bh;
            int row = j * bw;
            for (int i = 0; i < bw; i++) {
                double mx = rx0 + (i + 0.5) * rw / bw;
                boolean inside;
                try {
                    inside = ineq.test(mx, my);
                } catch (Exception e) {
                    inside = false;
                }
                if (inside) px[row + i] = fill;
            }
        }
        Bitmap bmp = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888);
        bmp.setPixels(px, 0, bw, 0, 0, bw, bh);
        List<Path> boundary = inequalityBoundary(ineq, x0, x1, y0, y1,
                rx0, rx1, ry0, ry1);
        return new Rendered(null, null, null, plane, bmp, boundary, ineq.strict());
    }

    /** Borde d(x,y)=0 con marching squares. Los segmentos se encadenan para
     *  que el punteado de < y > recorra el contorno de forma continua. */
    private static List<Path> inequalityBoundary(Inequality ineq,
                                                 float x0, float x1, float y0, float y1,
                                                 float rx0, float rx1, float ry0, float ry1) {
        float w = x1 - x0, h = y1 - y0;
        float rw = rx1 - rx0, rh = ry1 - ry0;
        int gx = clampInt(Math.round(w / 3f), 48, 220);
        int gy = clampInt(Math.round(h / 3f), 48, 220);
        int gw = gx + 1;
        double[] v = new double[gw * (gy + 1)];
        double dx = rw / gx, dy = rh / gy;
        for (int j = 0; j <= gy; j++) {
            double my = ry0 + j * dy;
            for (int i = 0; i <= gx; i++) {
                double d;
                try {
                    d = ineq.diff(rx0 + i * dx, my);
                } catch (Exception e) {
                    d = Double.NaN;
                }
                v[j * gw + i] = d;
            }
        }
        float kx = w / rw, ky = h / rh;
        List<float[]> segs = new ArrayList<>();
        for (int j = 0; j < gy; j++) {
            double ya = ry0 + j * dy, yb = ya + dy;
            for (int i = 0; i < gx; i++) {
                double xa = rx0 + i * dx, xb = xa + dx;
                double vbl = v[j * gw + i], vbr = v[j * gw + i + 1];
                double vtl = v[(j + 1) * gw + i], vtr = v[(j + 1) * gw + i + 1];
                boolean bl = ineqNeg(vbl), br = ineqNeg(vbr);
                boolean tl = ineqNeg(vtl), tr = ineqNeg(vtr);
                if (bl == br && bl == tl && bl == tr) continue;
                float wxa = x0 + (float) ((xa - rx0) * kx);
                float wxb = x0 + (float) ((xb - rx0) * kx);
                float wya = y1 - (float) ((ya - ry0) * ky);
                float wyb = y1 - (float) ((yb - ry0) * ky);
                float[] e0 = null, e1 = null, e2 = null, e3 = null;
                if (bl != br && finite(vbl) && finite(vbr)) {
                    float t = (float) (vbl / (vbl - vbr));
                    e0 = new float[] { wxa + (wxb - wxa) * t, wya };
                }
                if (br != tr && finite(vbr) && finite(vtr)) {
                    float t = (float) (vbr / (vbr - vtr));
                    e1 = new float[] { wxb, wya + (wyb - wya) * t };
                }
                if (tl != tr && finite(vtl) && finite(vtr)) {
                    float t = (float) (vtl / (vtl - vtr));
                    e2 = new float[] { wxa + (wxb - wxa) * t, wyb };
                }
                if (bl != tl && finite(vbl) && finite(vtl)) {
                    float t = (float) (vbl / (vbl - vtl));
                    e3 = new float[] { wxa, wya + (wyb - wya) * t };
                }
                int count = (e0 != null ? 1 : 0) + (e1 != null ? 1 : 0)
                        + (e2 != null ? 1 : 0) + (e3 != null ? 1 : 0);
                if (count == 2) {
                    float[] a = null, b = null;
                    if (e0 != null) { if (a == null) a = e0; else b = e0; }
                    if (e1 != null) { if (a == null) a = e1; else b = e1; }
                    if (e2 != null) { if (a == null) a = e2; else b = e2; }
                    if (e3 != null) { if (a == null) a = e3; else b = e3; }
                    addSegment(segs, a, b);
                } else if (count == 4) {
                    // silla: el signo del centro decide que esquinas se unen
                    boolean centerIn = ineqNeg((vbl + vbr + vtl + vtr) * 0.25);
                    if (centerIn == bl) {
                        addSegment(segs, e0, e1);
                        addSegment(segs, e2, e3);
                    } else {
                        addSegment(segs, e0, e3);
                        addSegment(segs, e1, e2);
                    }
                }
            }
        }
        return chainSegments(segs);
    }

    private static boolean ineqNeg(double v) {
        return !Double.isNaN(v) && !Double.isInfinite(v) && v <= 0;
    }

    private static boolean finite(double v) {
        return !Double.isNaN(v) && !Double.isInfinite(v);
    }

    private static void addSegment(List<float[]> out, float[] a, float[] b) {
        if (a == null || b == null) return;
        out.add(new float[] { a[0], a[1], b[0], b[1] });
    }

    /** Une segmentos que comparten extremo en polilineas; asi el borde se
     *  dibuja como contornos continuos (y el punteado no se corta). */
    private static List<Path> chainSegments(List<float[]> segs) {
        List<Path> paths = new ArrayList<>();
        if (segs.isEmpty()) return paths;
        HashMap<Long, Integer> ids = new HashMap<>();
        List<float[]> nodes = new ArrayList<>();
        List<int[]> edges = new ArrayList<>();
        for (int i = 0; i < segs.size(); i++) {
            float[] s = segs.get(i);
            int a = nodeId(ids, nodes, s[0], s[1]);
            int b = nodeId(ids, nodes, s[2], s[3]);
            if (a != b) edges.add(new int[] { a, b });
        }
        if (edges.isEmpty()) return paths;
        int n = nodes.size();
        List<List<Integer>> adj = new ArrayList<>(n);
        for (int i = 0; i < n; i++) adj.add(new ArrayList<Integer>());
        for (int e = 0; e < edges.size(); e++) {
            int[] ed = edges.get(e);
            adj.get(ed[0]).add(e);
            adj.get(ed[1]).add(e);
        }
        boolean[] used = new boolean[edges.size()];
        for (int seed = 0; seed < edges.size(); seed++) {
            if (used[seed]) continue;
            int[] sd = edges.get(seed);
            int start = adj.get(sd[0]).size() != 2 ? sd[0]
                    : (adj.get(sd[1]).size() != 2 ? sd[1] : sd[0]);
            Path p = new Path();
            float[] np = nodes.get(start);
            p.moveTo(np[0], np[1]);
            int cur = start;
            while (true) {
                int next = -1;
                List<Integer> inc = adj.get(cur);
                for (int k = 0; k < inc.size(); k++) {
                    int e = inc.get(k);
                    if (!used[e]) { next = e; break; }
                }
                if (next < 0) break;
                used[next] = true;
                int[] ed = edges.get(next);
                int nxt = ed[0] == cur ? ed[1] : ed[0];
                float[] q = nodes.get(nxt);
                p.lineTo(q[0], q[1]);
                cur = nxt;
            }
            paths.add(p);
        }
        return paths;
    }

    private static int nodeId(HashMap<Long, Integer> ids, List<float[]> nodes,
                              float x, float y) {
        long key = ((long) Math.round(x * 24.0) << 32)
                ^ (Math.round(y * 24.0) & 0xffffffffL);
        Integer id = ids.get(key);
        if (id != null) return id;
        int ni = nodes.size();
        ids.put(key, ni);
        nodes.add(new float[] { x, y });
        return ni;
    }

    /** Gradiente de la superficie segun la altura (azul → cian → verde →
     *  ambar → rojo), como un mapa topografico. */
    private static final int[] RAMP = {
            0xFF1E40AF, 0xFF0EA5E9, 0xFF10B981, 0xFFF59E0B, 0xFFEF4444,
    };

    private static int rampColor(float t) {
        if (t < 0f) t = 0f; else if (t > 1f) t = 1f;
        float f = t * (RAMP.length - 1);
        int i = (int) f;
        if (i > RAMP.length - 2) i = RAMP.length - 2;
        float fr = f - i;
        int a = RAMP[i], b = RAMP[i + 1];
        int r = (int) (Color.red(a) + (Color.red(b) - Color.red(a)) * fr);
        int g = (int) (Color.green(a) + (Color.green(b) - Color.green(a)) * fr);
        int bl = (int) (Color.blue(a) + (Color.blue(b) - Color.blue(a)) * fr);
        return 0xFF000000 | (r << 16) | (g << 8) | bl;
    }

    /** Aplica un factor de sombra a un color RGB. */
    private static int shadeColor(int color, double k) {
        int r = (int) (Color.red(color) * k);
        int g = (int) (Color.green(color) * k);
        int b = (int) (Color.blue(color) * k);
        if (r > 255) r = 255;
        if (g > 255) g = 255;
        if (b > 255) b = 255;
        return 0xFF000000 | (r << 16) | (g << 8) | b;
    }

    private static int clampInt(int v, int lo, int hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }

    // ---------------------------------------------------------------- dibujo

    /** Cuadricula 1-2-5, ejes y etiquetas del plano comun (coords de mundo).
     *  El plano fisico es [x0,x1]x[y0,y1]; el rango matematico evaluado es
     *  [rx0,rx1]x[ry0,ry1]: las lineas y etiquetas muestran valores del rango,
     *  mapeados al plano. scale = zoom actual, para que los tintes y textos
     *  queden constantes en pantalla. wl/wt/wr/wb = rectangulo visible de
     *  mundo (culling). El paint lo comparte el llamador. */
    public static void drawPlane(Canvas c, float x0, float x1, float y0, float y1,
                                 float rx0, float rx1, float ry0, float ry1,
                                 float scale, boolean dark,
                                 float wl, float wt, float wr, float wb, Paint p) {
        if (x1 <= x0 || y1 <= y0) return;
        if (rx1 <= rx0 || ry1 <= ry0) return;
        if (x1 < wl || x0 > wr || y1 < wt || y0 > wb) return;

        int gridColor = dark ? 0xFF26292C : 0xFFECE7DD;
        int borderColor = dark ? 0xFF4E5358 : 0xFF9AA0A8;
        // Ejes mas marcados que la cuadricula/borde: se leen de un vistazo sin
        // competir con las curvas.
        int axisColor = dark ? 0xFF8A939C : 0xFF666C75;
        int labelColor = dark ? 0xFFB0B6BC : 0xFF5E646C;

        // math -> mundo
        float kx = (x1 - x0) / (rx1 - rx0);
        float ky = (y1 - y0) / (ry1 - ry0);

        float step = niceStep(Math.max(rx1 - rx0, ry1 - ry0), 8);
        p.setStyle(Paint.Style.STROKE);

        // cuadricula (valores del rango, dibujados sobre el plano)
        p.setColor(gridColor);
        p.setStrokeWidth(1f / scale);
        float gx = (float) Math.ceil(rx0 / step) * step;
        for (; gx <= rx1 + step * 0.001; gx += step) {
            float wx = x0 + (gx - rx0) * kx;
            c.drawLine(wx, y0, wx, y1, p);
        }
        float gy = (float) Math.ceil(ry0 / step) * step;
        for (; gy <= ry1 + step * 0.001; gy += step) {
            float wy = y1 - (gy - ry0) * ky;
            c.drawLine(x0, wy, x1, wy, p);
        }
        // borde del plano
        p.setColor(borderColor);
        p.setStrokeWidth(1f / scale);
        c.drawRect(x0, y0, x1, y1, p);

        // ejes: donde el rango contiene el 0
        boolean xAxis = ry0 <= 0 && 0 <= ry1;
        boolean yAxis = rx0 <= 0 && 0 <= rx1;
        boolean bothAxes = xAxis && yAxis;
        p.setColor(axisColor);
        p.setStrokeWidth(2.2f / scale);
        if (yAxis) {
            float wx = x0 + (0f - rx0) * kx;
            c.drawLine(wx, y0, wx, y1, p);
        }
        if (xAxis) {
            float wy = y1 - (0f - ry0) * ky;
            c.drawLine(x0, wy, x1, wy, p);
        }

        // etiquetas con valores del rango (tamano constante en pantalla).
        // Se dibujan SIEMPRE: pegadas al eje si el 0 cae dentro del rango,
        // o pegadas al borde inferior/izquierdo del plano si no.
        p.setStyle(Paint.Style.FILL);
        p.setColor(labelColor);
        p.setTextSize(10.5f / scale);
        // fila de las etiquetas x: bajo el eje 0, o dentro del borde inferior
        float labWy;
        if (xAxis) {
            float wy = y1 - (0f - ry0) * ky;
            labWy = wy + 13f / scale;
            if (labWy > y1 - 3f / scale) labWy = y1 - 4f / scale; // va dentro
            if (labWy < y0 + 12f / scale) labWy = y0 + 12f / scale;
        } else {
            labWy = y1 - 4f / scale;
        }
        float lx = (float) Math.ceil(rx0 / step) * step;
        for (; lx <= rx1 + step * 0.001; lx += step) {
            // Con ambos ejes el 0 del origen se pinta una sola vez (abajo),
            // no como etiqueta de X y de Y a la vez.
            if (bothAxes && Math.abs(lx) < step * 0.001f) continue;
            float wx = x0 + (lx - rx0) * kx;
            if (wx < wl - step || wx > wr + step) continue;
            c.drawText(fmt(lx), wx + 2f / scale, labWy, p);
        }
        // columna de las etiquetas y: a la derecha del eje 0, o al borde izquierdo
        float labWx;
        if (yAxis) {
            labWx = x0 + (0f - rx0) * kx + 4f / scale;
        } else {
            labWx = x0 + 4f / scale;
        }
        float ly = (float) Math.ceil(ry0 / step) * step;
        for (; ly <= ry1 + step * 0.001; ly += step) {
            if (bothAxes && Math.abs(ly) < step * 0.001f) continue;
            float wy = y1 - (ly - ry0) * ky;
            if (wy < wt - step || wy > wb + step) continue;
            c.drawText(fmt(ly), labWx, wy + 3.5f / scale, p);
        }
        if (xAxis && yAxis) {
            float wx = x0 + (0f - rx0) * kx;
            float wy = y1 - (0f - ry0) * ky;
            c.drawText("0", wx + 3f / scale, wy + 13f / scale, p);
        }
    }

    /** Dibuja una funcion ya calculada. Los paints los comparte el llamador
     *  (InkView o PdfExporter) con color/trazo ya configurados. */
    public static void drawRendered(Canvas c, FunctionItem f, Rendered r,
                                    Paint curvePaint, Paint fillPaint) {
        if (r == null) return;
        if (f.mode == FunctionItem.MODE_INEQ) {
            if (r.region != null && r.plane != null) {
                c.drawBitmap(r.region, null, r.plane, fillPaint);
            }
            if (r.boundary != null) {
                PathEffect old = curvePaint.getPathEffect();
                curvePaint.setPathEffect(r.dashed ? INEQ_DASH : null);
                for (int i = 0; i < r.boundary.size(); i++) {
                    c.drawPath(r.boundary.get(i), curvePaint);
                }
                curvePaint.setPathEffect(old); // el paint es compartido
            }
            return;
        }
        if (f.mode == FunctionItem.MODE_IMPLICIT) {
            if (r.surface != null && r.surfRect != null) {
                // la imagen ya trae sus colores y sombra; sin paint externo
                c.drawBitmap(r.surface, null, r.surfRect, null);
            }
        } else if (r.curves != null) {
            for (int i = 0; i < r.curves.size(); i++) {
                c.drawPath(r.curves.get(i), curvePaint);
            }
        }
    }

    /** Paso "bonito" (1, 2, 5 x 10^k) para la cuadricula. */
    public static float niceStep(float range, int target) {
        float raw = range / Math.max(1, target);
        float mag = (float) Math.pow(10, Math.floor(log10(raw)));
        float norm = raw / mag;
        float mult = norm < 1.5f ? 1 : norm < 3.5f ? 2 : norm < 7.5f ? 5 : 10;
        return mult * mag;
    }

    private static float log10(float v) {
        return (float) (Math.log(v) / 2.3025850929940456);
    }

    /** Numero compacto para etiquetas: entero si lo es, si no 2 decimales. */
    private static String fmt(double v) {
        double r = Math.rint(v);
        if (Math.abs(v - r) < 1e-9 && Math.abs(v) < 1e15) {
            return String.valueOf((long) r);
        }
        return String.valueOf(Math.round(v * 100) / 100.0);
    }
}
