package com.lyaomisu.notas.ink;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.DashPathEffect;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Region;
import android.text.StaticLayout;
import android.util.AttributeSet;
import android.util.SparseArray;
import android.view.MotionEvent;
import android.view.View;

import com.lyaomisu.notas.config.PenConfig;
import com.lyaomisu.notas.data.FuncPlot;
import com.lyaomisu.notas.data.FunctionItem;
import com.lyaomisu.notas.data.Ids;
import com.lyaomisu.notas.data.Note;
import com.lyaomisu.notas.data.PageImage;
import com.lyaomisu.notas.data.Storage;
import com.lyaomisu.notas.data.TextItem;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Lienzo de escritura con zoom/pan y modo "hojas" (columna vertical estilo
 * PDF). Reglas de entrada:
 *  - Lapiz (stylus/eraser): dibuja (o borra). Tiene prioridad absoluta.
 *  - 1 dedo: mueve la pagina (pan).
 *  - 2 dedos: pinch para zoom in/out.
 *  - 3 o mas dedos / palma: se ignora por completo.
 *
 * Optimizaciones para tablets lentas:
 *  - La tinta se rasteriza por hoja en bitmaps cache (resolucion al zoom,
 *    tope 2x); solo se mantienen las hojas visibles en memoria (desalojo LRU).
 *  - Durante la escritura solo se rasterizan los segmentos nuevos y se
 *    invalida el rectangulo sucio en pantalla.
 *  - Las texturas translucidas se dibujan en vivo en una capa opaca y se
 *    componen con alpha al cerrar el trazo (sin costuras entre segmentos).
 *  - El borrador se aplica al levantar el lapiz (una sola pasada).
 */
public class InkView extends View implements StrokeList.Listener, PenConfig.Listener {

    public interface Callback {
        void onInkChanged();
        /** Cambio la hoja (1-based) visible en la parte superior. */
        void onSheetChanged(int sheet);
        /** Hay seleccion (y si incluye un texto editable). */
        void onSelectionChanged(boolean hasSelection, boolean hasText);
        /** El usuario toco el lienzo con la herramienta de texto. */
        void onTextTapped(float worldX, float worldY);
        /** Se movio/escalo el plano de una gráfica (para deshacer). */
        void onFuncPlaneCommitted(int plot, float[] beforePlane, float[] beforeRange,
                                  float[] afterPlane, float[] afterRange);
        /** El usuario pidio borrar una gráfica con el lazo. */
        void onFuncPlotRemoved(int plot);
        /** El usuario pidio duplicar una gráfica con el lazo (barra de selección). */
        void onFuncPlotDuplicated(int plot);
        /** Se pulso el boton secundario del lapiz (accion configurable). */
        void onPenButtonAction(int action);
    }

    private static final float CACHE_SCALE_MAX = 2f;
    private static final int MIN_CACHES = 4;
    /** Tope del lado mayor de un bitmap de cache (px). Sin esto, un bloque LOD
     *  grande con cacheScale alto producria bitmaps de 12MB+ y el heap se
     *  disparaba (50-65MB) con el consiguiente castigo del GC. */
    private static final float MAX_CACHE_DIM = 640f;
    private static final int MAX_CACHES = 20;
    /** Bloques visibles por encima de esto: tinta directa (zoom muy alejado). */
    private static final int DIRECT_THRESHOLD = 16;
    /** Bloques-cache nuevos rasterizados por cuadro. Al alejar el zoom entran
     *  bloques a la vista todos los cuadros del gesto; rasterizarlos todos de
     *  golpe (asignar bitmap + repintar trazas) era el golpe de rendimiento.
     *  Con presupuesto, los bloques que sobran se pintan directo (sin GC). */
    private static final int CACHE_BUDGET_PER_FRAME = 3;
    private static final int POOL_MAX = 8;
    /** Bloques con hasta tantos trazos se rasterizan sincrono en el hilo UI
     *  (barato, < ~5 ms): el resto va al hilo de fondo. Evita los picos de
     *  60-137 ms de los bloques densos sin perder la inmediatez de los
     *  bloques simples. */
    private static final int SYNC_BLOCK_MAX_STROKES = 60;

    private PenConfig config;
    private Callback callback;

    private StrokeList strokes = new StrokeList();
    private final PointBuffer current = new PointBuffer();
    private final float[] eraserPath = new float[2 * 512];
    private int eraserPathCount;
    private final InkRenderer renderer = new InkRenderer();
    /** Renderer dedicado a rasterizar caches y seleccion: el compartido puede
     *  estar en medio de un trazo en vivo, y begin/point/end corromperian su
     *  estado (la tinta en vivo cambiaba de color o desaparecia a mitad). */
    private final InkRenderer cacheRenderer = new InkRenderer();
    /** Contador de cuadros para el dedup de trazos en dibujo directo. */
    private long renderStamp;
    /** Presupuesto de bloques-cache rasterizables en el cuadro actual. */
    private int cacheBudget;
    // Presupuesto por TIEMPO dentro de onDraw: si rasterizar un bloque pasaria
    // el plazo del cuadro, se pinta directo y se rasteriza en el siguiente.
    // Asi un rebuild nunca produce cuadros de 20+ ms.
    private boolean inFrameRaster;
    private long rasterDeadlineNs;

    // --- Diagnostico de rendimiento (solo para desarrollo) ---
    // PERF_DIAG=true reactiva el HUD de rendimiento (se alterna con un doble
    // toque con un dedo), el registro por segundo a logcat ("NotasPerf") y la
    // medicion de ms por cuadro. En la version publicada queda en false: el
    // compilador elimina todo ese codigo (coste cero por cuadro y nada visible
    // para el usuario). Para diagnosticar tirones, ponlo a true y recompila.
    static final boolean PERF_DIAG = false;
    private boolean perfHud;
    private float hudDrawMs;
    private int hudBlocks;
    private boolean hudDirect;
    private boolean hudSnapshot;
    private long hudLastTapNs;
    private float hudLastTapX, hudLastTapY;
    private long perfLastLogNs;
    private int perfFrameCount;
    private final Paint hudPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint hudBg = new Paint();
    {
        hudPaint.setColor(0xFF1B1B1B);
        hudPaint.setTextSize(13f);
        hudPaint.setFakeBoldText(true);
        hudBg.setColor(0xCCFFFFFF);
    }

    private final Viewport viewport = new Viewport();
    private float cacheScale = 1f;
    /** LOD de las caches: el tamano de bloque en el mundo = base * lodMul.
     *  Al alejar el zoom los bloques crecen (menos bloques visibles, cada uno
     *  con su bitmap pequeno): el costo por cuadro se mantiene constante a
     *  cualquier zoom. Sin esto, alejarse exponia decenas de bloques y
     *  repintar toda la tinta por cuadro era caro. */
    private int lodMul = 1;
    private int lastSheet = -1;
    private float viewW, viewH;
    private float basePageH;
    /** Tamano de bloque de cache en mundo: media pantalla (bitmaps pequenos,
     *  menos memoria y menos trabajo por bloque al hacer pan). */
    private float blockW = 1f, blockH = 1f;

    // Indice espacial por celda de bloque: ensureCache consulta solo las
    // trazas de su celda en vez de barrer toda la nota. Se reconstruye
    // perezosamente (gridDirty) solo cuando cambia la estructura.
    private final HashMap<Long, ArrayList<Stroke>> grid = new HashMap<>();
    private final ArrayList<Stroke> gridOverflow = new ArrayList<>();
    private boolean gridDirty = true;

    // Guiones punteados de lazo/seleccion: se recrean solo al cambiar el zoom.
    private DashPathEffect dashLasso, dashSel;
    private float dashScale = -1f;
    private float density = 1f;

    // Formato del lienzo de la nota actual (Note.CANVAS_*).
    private int canvasMode = Note.CANVAS_LANDSCAPE;
    /** Ancho de la franja de papel en coordenadas de mundo. */
    private float pageW;

    // Fondo procedural (infinito) y su estilo actual.
    private final PaperRenderer paperRenderer = new PaperRenderer();
    private int paperStyle = PaperRenderer.STYLE_BLANK;
    private boolean darkPaper;
    private int paperColor = 0xFFFBF9F4;

    // Contenido insertado: imagenes y texto real.
    private List<PageImage> images = new ArrayList<>();
    private List<TextItem> texts = new ArrayList<>();
    private final LinkedHashMap<Long, Bitmap> imageCache =
            new LinkedHashMap<>(8, 0.75f, true);
    private final HashMap<Long, TextCache> textCache = new HashMap<>();
    /** Fotos decodificadas retenidas. Mas que antes (4) para que panear por una
      *  hoja con varias fotos no fuerce re-decodificar (thrashing). */
    private static final int IMAGE_CACHE_MAX = 6;
    /** Lado "pedido" al muestrear una foto. BitmapFactory solo acepta potencias
      *  de 2, asi que una foto 12 MP (4000x3000) con req=512 se decodifica a
      *  ~1000x750 (~3MB) en vez de ~48MB a resolucion completa. Sobra para la
      *  pantalla (768-1024 px): nitidez de sobra, memoria y GPU aliviadas. */
    private static final int IMAGE_MAX_DIM = 512;
    /** Decodificacion de fotos SIEMPRE en este hilo de fondo: leer el archivo y
      *  decodificar en el hilo de la UI congelaba el cuadro (jank con fotos). */
    private final java.util.concurrent.ExecutorService imageExec =
            java.util.concurrent.Executors.newSingleThreadExecutor();
    /** Ids de foto en decodificacion de vuelo (dedup: una sola lectura por foto). */
    private final HashSet<Long> imagePending = new HashSet<>();
    private final Paint imagePaint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final RectF imageDst = new RectF();

    // Graficadora: una o varias gráficas independientes; cada una con su
    // plano (coords de mundo), su rango matemático y sus funciones. El calculo
    // se cachea; pan/zoom solo re-dibuja el resultado.
    private List<FuncPlot> plots = new ArrayList<>();
    /** Índice de la gráfica seleccionada con el lazo (-1: ninguna). */
    private int selPlot = -1;
    private volatile HashMap<Long, FunctionRenderer.Rendered> funcRendered;
    private int funcComputeGen;
    private final java.util.concurrent.ExecutorService funcExec =
            java.util.concurrent.Executors.newSingleThreadExecutor();
    private final Paint funcCurvePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint funcFillPaint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final Paint funcPlanePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    /** Hay alguna gráfica guardada en franja minima: se reubica al medir la vista. */
    private boolean planeRepairPending;
    /** Estado previo de la gráfica editada para deshacer mover/escalarla. */
    private int plotEditBefore = -1;
    private float[] planeEditBefore;
    private float[] rangeEditBefore;

    private static final class TextCache {
        TextItem item;
        StaticLayout layout;
    }

    // Seleccion (lazo o toque directo).
    private final List<Integer> selStrokes = new ArrayList<>();
    private final Set<Long> selImages = new HashSet<>();
    private final Set<Long> selTexts = new HashSet<>();
    private boolean hasSelection;
    private float selL, selT, selR, selB;
    private boolean lassoing;
    private int lassoPointerId = -1;
    private final Path lassoPath = new Path();
    private float[] lassoPts = new float[256];
    private int lassoCount;
    private boolean movingSelection;
    private int movePointerId = -1;
    private float moveStartX, moveStartY;
    private float moveDx, moveDy;
    // Redimensionar la seleccion desde una esquina (solo con el dedo).
    private boolean resizing;
    private int resizePointerId = -1;
    private int resCorner; // 0=TL 1=TR 2=BL 3=BR
    private float resAnchorX, resAnchorY; // esquina opuesta fija
    private float resBaseW, resBaseH; // tamano inicial de la seleccion
    private float resKx = 1f, resKy = 1f;
    private final Paint lassoPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint selPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint selFill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint handlePaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    private static final class Page {
        Bitmap bmp;
        Canvas c;
        /** Escala mundo->bitmap con la que se creo (cacheScale acotada). */
        float cs = 1f;
    }
    private final SparseArray<Page> caches = new SparseArray<>();
    private final java.util.ArrayDeque<Bitmap> bitmapPool = new java.util.ArrayDeque<>();

    // --- Rasterizado asincrono de tinta ---
    // Un bloque que falta en onDraw ya NO se rasteriza en el hilo UI (picos de
    // 60-137 ms en paginas densas): se encola en un hilo de fondo con su propio
    // InkRenderer y el bloque se pinta vectorial (drawBlockDirect) hasta que el
    // bitmap este listo. inkEpoch invalida trabajos obsoletos (nota nueva, LOD,
    // cacheScale); pendingJobs descarta los que invalidateCachesAround anula.
    // Cola propia (no Executors.newSingleThreadExecutor) para poder vaciar los
    // trabajos obsoletos al cambiar el LOD/zoom. Antes, tras un pinch quedaban
    // hasta 32 rasterizados viejos por delante y la tinta nueva tardaba ~1 s.
    private final ThreadPoolExecutor inkExec = new ThreadPoolExecutor(1, 1, 0L,
            TimeUnit.MILLISECONDS, new LinkedBlockingQueue<Runnable>());
    /** Renderer del hilo de fondo: cacheRenderer puede estar en medio de un
     *  trazo en vivo y su estado es mutable (no se comparte entre hilos). */
    private final InkRenderer bgRenderer = new InkRenderer();
    /** Generacion de caches: si cambia, los resultados en vuelo se descartan. */
    private long inkEpoch;
    /** Bloque -> id del trabajo en vuelo. Solo hilo UI (enqueue/publish/remove). */
    private final HashMap<Integer, Long> pendingJobs = new HashMap<>();
    private long jobSeq;
    /** Tope de bloques rasterizandose a la vez: Android 6 guarda los bitmaps
     *  en el heap Java, y ~32 tiles pequenos son la memoria bajo control. */
    private static final int PENDING_MAX = 32;
    /** Bloques de prefetch por gesto (visibles + anillo de 1). */
    private static final int PREFETCH_MAX = 16;
    /** Resolucion reducida del prefetch (0.5x): llega rapido y se refina
     *  a la resolucion plena en el siguiente gesto. */
    private static final float PREFETCH_SCALE = 0.5f;
    /** Nivel MINIMO (anillo exterior, distancia 2): da contexto inmediato al
     *  panear/alejar. 0.25x de la escala actual con piso para no quedar
     *  ilegible; el tope MAX_CACHE_DIM se aplica aparte. */
    private static final float TIER_FAR_FRAC = 0.25f;
    private static final float MIN_TIER_CS = 0.2f;
    private static final int PREFETCH_FAR_MAX = 8;
    private int commitMode; // 0=estructural (invalidar selectivo), 1/2=yá rasterizado
    private final Paint bitmapPaint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final RectF pageRect = new RectF();

    // Capa en vivo para texturas translucidas (espacio de pantalla)
    private Bitmap layerBmp;
    private Canvas layerCanvas;
    private boolean layered;
    private final Paint layerPaint = new Paint(Paint.FILTER_BITMAP_FLAG);

    // --- Respaldo visual de gestos ---
    // El ultimo cuadro estable se guarda en un bitmap. Durante el pinch (y
    // hasta que la tinta del nuevo zoom esta lista) se dibuja ese bitmap
    // transformado: el gesto responde al instante aunque se vea pixelado.
    // Los bloques que ya tienen cache se pintan nitidos encima, recortando el
    // snapshot para no sumar la tinta dos veces.
    private Bitmap gestureBmp;
    private Canvas gestureCanvas;
    private float gestureScale = 1f, gestureTx, gestureTy;
    private boolean gestureReady;
    private boolean capturing;
    /** Hay un pinch en curso (desde el segundo dedo hasta soltar todos). */
    private boolean pinchGesture;
    /** Tras el pinch: se mantiene el snapshot hasta tener caches visibles. */
    private boolean settling;
    private long settleDeadlineNs;
    private final Paint gesturePaint = new Paint(Paint.FILTER_BITMAP_FLAG);
    /** El respaldo se captura a esta fraccion de la pantalla: menos pixeles =
     *  captura de ~10 ms en vez de 30, a cambio de verse algo pixelado durante
     *  el gesto (el contenido nitido vuelve al soltar). */
    private static final float SNAPSHOT_FRAC = 0.6f;
    private static final long SETTLE_TIMEOUT_NS = 2500000000L;

    // Trazo de lapiz activo
    private boolean drawing;
    private int drawPointerId = -1;
    private boolean erasing;
    private float eraseRadiusWorld = 28f;
    /** Accion configurada para el boton secundario del lapiz (PenConfig.ACTION_*). */
    private int penButtonAction = PenConfig.ACTION_ERASER;
    /** Evita disparar dos veces si el sistema entrega el boton por touch y generic. */
    private long lastPenButtonNs;
    /** Flanco del boton en hover: true mientras el boton va presionado. */
    private boolean hoverButtonWasDown;
    private Canvas liveCanvas; // canvas de cache donde se rasteriza en vivo
    private int liveBx, liveBy;
    /** Bloque anterior al cruzar una frontera. Se mantiene abierto hasta el
     *  siguiente punto: el segmento que cruza termina en el punto medio y la
     *  pizca hasta la frontera se completa con el segmento siguiente. Sin esto
     *  queda un corte de varios px al cruzar de hoja (visible al alejar). */
    private Canvas overflowCanvas;
    /** Bloques tocados por el trazo en curso: no se desalojan hasta soltar. */
    private final HashSet<Integer> liveKeys = new HashSet<>();

    // Arrastre de figura (modo Formas): rectangulo en coords de mundo
    private boolean shaping;
    private int shapePointerId = -1;
    private float shapeX0, shapeY0, shapeX1, shapeY1;
    /** Puntos pendientes de los conectores (Polilinea/Curva/Ondulada). */
    private final ArrayList<float[]> shapePts = new ArrayList<>();
    /** Vista previa del conector cacheada: solo se rehace al agregar punto. */
    private float[] connectorPreview;
    private int connectorPreviewKind = -1;
    private boolean connectorPreviewDirty;

    // Dedos (gestos)
    private final int[] fingerIds = new int[4];
    private final float[] fingerX = new float[4];
    private final float[] fingerY = new float[4];
    private int fingerCount;
    private boolean panMode;
    private float panLastX, panLastY;
    private boolean pinchMode;
    private float pinchStartDist;
    private float pinchStartScale;
    /** Toque de dedo candidato a colocar punto (modo Formas/conectores). */
    private int tapPointerId = -1;
    private float tapDownX, tapDownY;
    private boolean fingerTap;
    private static final float TAP_SLOP = 14f;

    // Cursor del borrador (coords de mundo)
    private float cursorX = -1, cursorY = -1;
    private final Paint cursorPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint cursorFill = new Paint(Paint.ANTI_ALIAS_FLAG);

    // Rectangulo sucio acumulado (coords de pantalla)
    private float dirtyL, dirtyT, dirtyR, dirtyB;
    private boolean dirtyValid;

    public InkView(Context context, AttributeSet attrs) {
        super(context, attrs);
        strokes.setListener(this);
        attachHistoryPage();
        density = getResources().getDisplayMetrics().density;
        viewport.infiniteY = true;
        cursorPaint.setStyle(Paint.Style.STROKE);
        cursorPaint.setStrokeWidth(2f);
        cursorPaint.setColor(0xFF888888);
        cursorFill.setStyle(Paint.Style.FILL);
        cursorFill.setColor(0x22888888);
    }

    public void setConfig(PenConfig config) {
        if (this.config != null) this.config.removeListener(this);
        this.config = config;
        if (config != null) config.addListener(this);
        updateEraserRadiusWorld();
    }
    public void setCallback(Callback cb) { this.callback = cb; }
    public void setPenButtonAction(int action) { penButtonAction = action; }
    public StrokeList getStrokes() { return strokes; }

    /** Undo por pagina: las operaciones se marcan con la hoja visible bajo la
     *  barra superior. En lienzo libre todo cuenta como una sola pagina (0),
     *  donde el deshacer sigue siendo global como antes. */
    private void attachHistoryPage() {
        strokes.setPageProvider(() -> isFree() ? 0 : getCurrentSheet());
    }
    public Viewport getViewport() { return viewport; }

    /** Cambia la coleccion de trazas (cambio de nota) sin perder el lienzo. */
    public void setStrokes(StrokeList list) {
        if (strokes == list) return;
        strokes.setListener(null);
        strokes = list;
        strokes.setListener(this);
        attachHistoryPage();
        gridDirty = true; // nota nueva: el indice con trazas de la nota anterior
        // quedaba obsoleto y las caches se reconstruian con su tinta
        clearCaches();
        invalidateGestureSnapshot();
        clearSelectionInternal();
        lastSheet = -1;
        notifyViewport();
        invalidate();
    }

    /** Enlaza imagenes y textos de la nota actual (listas vivas de Note). */
    public void setItems(List<PageImage> imgs, List<TextItem> txts) {
        images = imgs != null ? imgs : new ArrayList<>();
        texts = txts != null ? txts : new ArrayList<>();
        imageCache.clear();
        imagePending.clear(); // notas viejas: sus decodificaciones en vuelo ya no se pintaran
        textCache.clear();
        clearSelectionInternal();
        invalidateGestureSnapshot();
        invalidate();
    }

    /** Carga desde disco: copia las gráficas; admite planos viejos en franja
     *  (20x30 px) y los reubica en cuanto la vista este medida (onDraw). */
    public void setPlotsFromDisk(List<FuncPlot> list) {
        setPlots(list);
        planeRepairPending = false;
        for (int i = 0; i < plots.size(); i++) {
            float[] p = plots.get(i).plane;
            if (p[1] - p[0] < 60f || p[3] - p[2] < 60f) {
                planeRepairPending = true;
                break;
            }
        }
    }

    /** Reemplaza el estado de gráficas (copiando cada una). */
    public void setPlots(List<FuncPlot> list) {
        plots = FuncPlot.copyAll(list);
        if (selPlot >= plots.size()) selPlot = plots.isEmpty() ? -1 : plots.size() - 1;
        invalidateGestureSnapshot();
        recomputeFunctions();
    }

    /** Las gráficas en vigor (mutables: mover/escalar con el lazo las cambia). */
    public List<FuncPlot> getPlots() {
        return plots;
    }

    /** true si al añadir una función conviene reubicar el plano de la gráfica
     *  seleccionada (o la primera): franja diminuta o fuera de la vista. */
    public boolean planeNeedsReposition() {
        int i = selPlot >= 0 ? selPlot : 0;
        if (i >= plots.size()) return false;
        float[] funcPlane = plots.get(i).plane;
        if (funcPlane[1] - funcPlane[0] < 60f || funcPlane[3] - funcPlane[2] < 60f
                || planeRepairPending) return true;
        float[] vis = visibleWorldRect();
        return funcPlane[1] < vis[0] || funcPlane[0] > vis[1]
                || funcPlane[3] < vis[2] || funcPlane[2] > vis[3];
    }

    private void recomputeFunctions() {
        final int gen = ++funcComputeGen;
        // snapshot por FUNCION: cada una guarda el plano y rango de su gráfica
        final List<FunctionItem> snapF = new ArrayList<>();
        final List<float[]> snapP = new ArrayList<>();
        final List<float[]> snapR = new ArrayList<>();
        for (int i = 0; i < plots.size(); i++) {
            FuncPlot pl = plots.get(i);
            for (int k = 0; k < pl.funcs.size(); k++) {
                snapF.add(pl.funcs.get(k));
                snapP.add(pl.plane.clone());
                snapR.add(pl.range.clone());
            }
        }
        funcRendered = null; // mientras calcula, no se pinta nada viejo
        if (snapF.isEmpty()) {
            invalidate();
            return;
        }
        funcExec.execute(() -> {
            HashMap<Long, FunctionRenderer.Rendered> map = new HashMap<>();
            for (int i = 0; i < snapF.size(); i++) {
                float[] pl = snapP.get(i);
                float[] rg = snapR.get(i);
                map.put(snapF.get(i).id, FunctionRenderer.compute(
                        snapF.get(i), pl[0], pl[1], pl[2], pl[3],
                        rg[0], rg[1], rg[2], rg[3]));
            }
            if (gen != funcComputeGen) return; // hay un calculo mas reciente
            funcRendered = map;
            post(() -> invalidate());
        });
    }

    /** Rectangulo de mundo visible ahora (para el rango de la graficadora). */
    public float[] visibleWorldRect() {
        return new float[] {
                -viewport.tx / viewport.scale, (-viewport.tx + viewW) / viewport.scale,
                -viewport.ty / viewport.scale, (-viewport.ty + viewH) / viewport.scale,
        };
    }

    public void setPaperColor(int color) {
        if (paperColor == color) return;
        paperColor = color;
        invalidateGestureSnapshot();
        invalidate();
    }

    // ---------------------------------------------------------------- lienzo infinito

    /** Tinte del papel (modo claro/oscuro) para las lineas del fondo. */
    public void setDarkPaper(boolean dark) {
        if (darkPaper == dark) return;
        darkPaper = dark;
        invalidateGestureSnapshot();
        invalidate();
    }

    public void setPaperStyle(int style) {
        if (paperStyle == style) return;
        paperStyle = Math.max(0, Math.min(PaperRenderer.STYLE_COUNT - 1, style));
        invalidateGestureSnapshot();
        invalidate();
    }

    /** Formato del lienzo: Note.CANVAS_LANDSCAPE / PORTRAIT / FREE. */
    public void setCanvasMode(int mode) {
        int m = Math.max(0, Math.min(2, mode));
        if (canvasMode == m) return;
        canvasMode = m;
        applyCanvasMetrics();
        // Las caches NO se limpian: blockW/blockH son identicos entre modos y
        // la tinta no se mueve al cambiar de formato. Destruirlas aqui mandaba
        // ~7MB de bitmaps al GC y los reasignaba en el siguiente frame: la
        // tormenta de tirones al entrar a lienzo libre.
        clearSelectionInternal();
        lastSheet = -1;
        notifyViewport();
        invalidateGestureSnapshot();
        invalidate();
    }

    public boolean isFreeCanvas() { return canvasMode == Note.CANVAS_FREE; }

    /** Ancho de la franja de papel en px de mundo (para el PDF). */
    public float getCanvasPageWidth() { return pageW > 0 ? pageW : viewW; }

    private boolean isFree() { return canvasMode == Note.CANVAS_FREE; }

    /** Borde derecho utilizable segun el modo (mundo). */
    private float rightEdge() {
        return canvasMode == Note.CANVAS_PORTRAIT ? pageW : viewW;
    }

    private void applyCanvasMetrics() {
        viewport.freeCanvas = isFree();
        // Vertical: el ancho del papel es ESTABLE al rotar (se derive del lado
        // mayor de la pantalla). Antes seguia a viewW y al girar a vertical la
        // franja se encogia (476 vs 635): la tinta escrita antes quedaba
        // fuera del papel. Ahora la franja mide lo mismo en ambas orientaciones.
        pageW = canvasMode == Note.CANVAS_PORTRAIT ? Math.max(viewW, viewH) * 0.62f : viewW;
        viewport.setPageSize(pageW, viewH);
        // Bloques de cache: lado mayor / 2, identico al rotar. La rejilla no
        // cambia con la orientacion, asi las caches sobreviven el giro y no hay
        // rafaga de re-rasterizado (los picos de ~28ms venian de ahi).
        float ref = Math.max(1f, Math.max(viewW, viewH) * 0.5f);
        if (ref != blockW || ref != blockH) gridDirty = true; // celda nueva: indice obsoleto
        blockW = ref;
        blockH = ref;
    }

    /** Alto ocupado por las barras flotantes; el contenido puede subir hasta ahi. */
    public void setOverlayInsets(float topPx, float bottomPx) {
        viewport.setInsetTop(topPx);
        viewport.clampTranslation();
        lastSheet = -1;
        notifyViewport();
        invalidate();
    }

    /** Hoja 1-based visible bajo la barra superior. */
    public int getCurrentSheet() {
        float worldTop = (viewport.insetTop - viewport.ty) / viewport.scale;
        return Math.max(0, pageAt(worldTop)) + 1;
    }

    public int getFirstVisiblePage() {
        float worldTop = (viewport.insetTop - viewport.ty) / viewport.scale;
        return Math.max(0, pageAt(worldTop));
    }

    /** Lleva la vista al inicio de una hoja (1-based). */
    public void goToSheet(int sheet) {
        int s = Math.max(1, sheet);
        viewport.ty = viewport.insetTop - (s - 1) * basePageH * viewport.scale;
        viewport.clampTranslation();
        notifyViewport();
        invalidate();
    }

    /**
     * Al cambiar de nota la vista NO debe heredar el desplazamiento anterior:
     * venia de una nota con mas hojas (o un lienzo libre recorrido) y la nota
     * nueva abria en una hoja fantasma en blanco, donde lo que se dibujaba
     * quedaba marcado con una pagina inexistente y el undo parecia roto.
     * Hojas: arriba de la hoja 1. Lienzo libre: inicio del contenido.
     */
    public void resetViewportForNote() {
        if (isFree()) {
            float[] b = contentBounds();
            viewport.ty = b != null ? viewport.insetTop - b[1] * viewport.scale
                                    : viewport.insetTop;
            viewport.tx = 0f;
            viewport.clampTranslation();
            lastSheet = -1;
            notifyViewport();
            invalidate();
        } else {
            goToSheet(1); // ya notifica e invalida
        }
        // Arranque con buffer: la primera pantalla ya tiene tiles en fondo en
        // vez de esperar al primer gesto. Tambien deja listo el nivel minimo.
        prefetchVisible();
        prefetchFar();
    }

    /** Rango 0-based de hojas con contenido, para exportar el PDF. */
    public int[] contentPageRange() {
        float ph = basePageH > 0 ? basePageH : viewH;
        int first = Integer.MAX_VALUE;
        int last = 0;
        if (ph > 0) {
            for (int s = 0; s < strokes.size(); s++) {
                Stroke st = strokes.get(s);
                if (st.pointCount() == 0) continue;
                int p0 = Math.max(0, (int) Math.floor(st.minY / ph));
                int p1 = Math.max(0, (int) Math.floor(st.maxY / ph));
                if (p0 < first) first = p0;
                if (p1 > last) last = p1;
            }
            for (int i = 0; i < images.size(); i++) {
                PageImage im = images.get(i);
                int p0 = Math.max(0, (int) Math.floor(im.y / ph));
                int p1 = Math.max(0, (int) Math.floor((im.y + im.h) / ph));
                if (p0 < first) first = p0;
                if (p1 > last) last = p1;
            }
            for (int i = 0; i < texts.size(); i++) {
                TextItem t = texts.get(i);
                int p0 = Math.max(0, (int) Math.floor(t.y / ph));
                int p1 = Math.max(0, (int) Math.floor((t.y + layoutFor(t).getHeight()) / ph));
                if (p0 < first) first = p0;
                if (p1 > last) last = p1;
            }
            for (int gi = 0; gi < plots.size(); gi++) {
                float[] gp = plots.get(gi).plane;
                int p0 = Math.max(0, (int) Math.floor(gp[2] / ph));
                int p1 = Math.max(0, (int) Math.floor(gp[3] / ph));
                if (p0 < first) first = p0;
                if (p1 > last) last = p1;
            }
        }
        if (first == Integer.MAX_VALUE) {
            int cur = Math.max(0, getCurrentSheet() - 1);
            return new int[] { cur, cur };
        }
        return new int[] { first, last };
    }

    /** Caja del contenido (tinta+imagenes+texto) en mundo, o null si esta vacio.
     *  Se usa para exportar un lienzo libre como una sola pagina ajustada. */
    public float[] contentBounds() {
        float l = Float.MAX_VALUE, t = Float.MAX_VALUE;
        float r = -Float.MAX_VALUE, b = -Float.MAX_VALUE;
        for (int s = 0; s < strokes.size(); s++) {
            Stroke st = strokes.get(s);
            if (st.pointCount() == 0) continue;
            float pad = st.width + 2f;
            l = Math.min(l, st.minX - pad);
            t = Math.min(t, st.minY - pad);
            r = Math.max(r, st.maxX + pad);
            b = Math.max(b, st.maxY + pad);
        }
        for (int i = 0; i < images.size(); i++) {
            PageImage im = images.get(i);
            l = Math.min(l, im.x);
            t = Math.min(t, im.y);
            r = Math.max(r, im.x + im.w);
            b = Math.max(b, im.y + im.h);
        }
        for (int i = 0; i < texts.size(); i++) {
            TextItem tx = texts.get(i);
            l = Math.min(l, tx.x);
            t = Math.min(t, tx.y);
            r = Math.max(r, tx.x + tx.width);
            b = Math.max(b, tx.y + layoutFor(tx).getHeight());
        }
        for (int gi = 0; gi < plots.size(); gi++) {
            float[] gp = plots.get(gi).plane;
            l = Math.min(l, gp[0]);
            t = Math.min(t, gp[2]);
            r = Math.max(r, gp[1]);
            b = Math.max(b, gp[3]);
        }
        if (l == Float.MAX_VALUE) return null;
        return new float[] { l, t, r, b };
    }

    private void notifyViewport() {
        if (callback == null) return;
        int sheet = getCurrentSheet();
        if (sheet != lastSheet) {
            lastSheet = sheet;
            callback.onSheetChanged(sheet);
        }
    }

    // ---------------------------------------------------------------- lienzo / cache

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        if (w <= 0 || h <= 0) return;
        float oldBW = blockW, oldBH = blockH;
        viewW = w;
        viewH = h;
        viewport.setViewSize(w, h);
        basePageH = h; // alto de referencia para PDF y caches
        applyCanvasMetrics();
        viewport.clampTranslation();
        // Solo se descartan las caches si la rejilla de bloques cambio de
        // verdad. Al rotar la rejilla es identica (lado mayor / 2) y la tinta
        // no se mueve en el mundo: los bitmaps servidos siguen validos y el
        // redraw no se desploma (antes se reconstruia todo: picos de 28ms).
        if (oldBW != blockW || oldBH != blockH) clearCaches();
        lastSheet = -1;
        notifyViewport();
    }

    /** El pool solo retiene bitmaps pequenos (<= MAX_CACHE_DIM por lado):
     *  los gigantes se sueltan al GC en vez de quedar de relleno 50MB+ en
     *  memoria (el heap clavado en 65MB venia de ahi). */
    private void poolBmp(Bitmap b) {
        if (b == null || bitmapPool.size() >= POOL_MAX) return;
        if (b.getWidth() > MAX_CACHE_DIM || b.getHeight() > MAX_CACHE_DIM) return;
        bitmapPool.addLast(b);
    }

    private void clearCaches() {
        for (int k = 0; k < caches.size(); k++) {
            poolBmp(caches.valueAt(k).bmp);
        }
        caches.clear();
        // Los rasterizados en vuelo son de un estado anterior: se descartan
        // (el proxima frame los reencola con el estado nuevo).
        inkEpoch++;
        pendingJobs.clear();
        // Critico en tablet lenta: sin esto la cola del unico hilo de
        // rasterizado sigue ejecutando tiles del LOD/zoom anterior (hasta 32)
        // y los visibles del zoom nuevo esperan detras ~1 segundo.
        inkExec.getQueue().clear();
    }

    /**
     * Descarta SOLO los bloques de cache que intersectan unas cotas de mundo
     * (borrador, deshacer, mover...). En vez de reconstruir todo, el siguiente
     * onDraw rehace apenas los bloques afectados. Imagenes y texto se dibujan
     * directo, asi que sus cambios no tocan las caches.
     */
    private void invalidateCachesAround(float l, float t, float r, float b) {
        float pad = 16f;
        int fb = cacheXAt(l - pad), lb = cacheXAt(r + pad);
        int ft = cacheYAt(t - pad), lbt = cacheYAt(b + pad);
        // Solo se descartan los bloques que existen dentro de la zona; el
        // bucle es barato. Un clearCaches total (cuando la zona parecia
        // grande) mandaba ~7MB al GC y reasignaba todo al instante.
        for (int by = ft; by <= lbt; by++) {
            for (int bx = fb; bx <= lb; bx++) {
                int key = cacheKey(bx, by);
                // Trabajo en vuelo de la zona: su snapshot es anterior al
                // cambio (borrador/deshacer/mover), se anula y el proxima
                // frame se reencola con el estado nuevo.
                pendingJobs.remove(key);
                Page pg = caches.get(key);
                if (pg == null) continue;
                poolBmp(pg.bmp);
                caches.delete(key);
            }
        }
    }

    /** Devuelve (creando si hace falta) el bitmap-cache del bloque (bx, by). */
    private Page ensureCache(int bx, int by) {
        return ensureCache(bx, by, false);
    }

    /**
     * Bloques vacios no reservan bitmap (cero memoria al panear por espacio
     * vacio).
     * needCanvas fuerza el bitmap aunque el bloque este vacio (trazo en vivo).
     */
    private Page ensureCache(int bx, int by, boolean needCanvas) {
        int key = cacheKey(bx, by);
        Page p = caches.get(key);
        if (p != null) {
            if (p.c != null && !needCanvas) return p; // cache hit: solo se pinta
            // De aqui el cache/canvas de este bloque VA A CAMBIAR (trazo en
            // vivo o reconstruccion): todo trabajo async en vuelo tiene un
            // snapshot viejo. Se cancela para que, al publicarse, no pise este
            // bloque (borrarria la tinta en vivo o bajaria la resolucion).
            pendingJobs.remove(key);
            if (p.c != null) return p; // ya hay canvas: el trazo en vivo pinta aqui
            if (p.bmp != null && !p.bmp.isRecycled()) poolBmp(p.bmp); // reutiliza el prefetch
            caches.delete(key); // vacio pero se necesita canvas: se rehace
        } else {
            // Miss con rasterizado sincrono: sustituye a cualquier prefetch en
            // vuelo (evita que un bitmap de baja resolucion pise este cache).
            pendingJobs.remove(key);
        }
        // Espacio para el bitmap nuevo: desaloja el bloque mas lejano al
        // centro de lo visible (tope = min(MAX_CACHES, visibles + 3)).
        evictFarthestForNewCache();
        p = new Page();
        float top = by * blockH * lodMul, bot = top + blockH * lodMul;
        float l = bx * blockW * lodMul, r = l + blockW * lodMul;
        boolean any = false;
        ensureGrid();
        // Un bloque LOD abarca varias celdas BASE de la cuadricula: se escanean
        // todas las que cubre su rectangulo de mundo.
        int gx0 = (int) Math.floor(l / blockW);
        int gx1 = (int) Math.floor((r - 0.01f) / blockW);
        int gy0 = (int) Math.floor(top / blockH);
        int gy1 = (int) Math.floor((bot - 0.01f) / blockH);
        scan:
        for (int gy = gy0; gy <= gy1; gy++) {
            for (int gx = gx0; gx <= gx1; gx++) {
                ArrayList<Stroke> bucket = grid.get(gridKey(gx, gy));
                if (bucket == null) continue;
                for (int i = 0; i < bucket.size(); i++) {
                    if (strokeTouchesBlock(bucket.get(i), l, r, top, bot)) {
                        any = true;
                        break scan;
                    }
                }
            }
        }
        if (!any && !gridOverflow.isEmpty()) {
            for (int i = 0; i < gridOverflow.size(); i++) {
                if (strokeTouchesBlock(gridOverflow.get(i), l, r, top, bot)) { any = true; break; }
            }
        }
        if (!any && !needCanvas) {
            caches.put(key, p); // bloque vacio: sin bitmap, sin memoria
            return p;
        }
        if (inFrameRaster && System.nanoTime() > rasterDeadlineNs) {
            // Sin plazo en el cuadro: no se rasteriza ni se cachea; onDraw
            // pinta el bloque directo y la proxima frame lo reintenta. Evita
            // los cuadros de 20+ ms cuando faltan bloques por reconstruir.
            return null;
        }
        // Resolucion effective acotada por MAX_CACHE_DIM: los bloques LOD
        // grandes se rasterizan mas pequenos de lo que "pediria" cacheScale.
        // En pantalla ocupan pocos pixeles, asi que no se pierde nitidez.
        float cs = cacheScale;
        float maxWorld = Math.max(blockW * lodMul, blockH * lodMul);
        if (maxWorld * cs > MAX_CACHE_DIM) cs = MAX_CACHE_DIM / maxWorld;
        p.cs = cs;
        int bw = Math.max(1, Math.round(blockW * lodMul * cs));
        int bh = Math.max(1, Math.round(blockH * lodMul * cs));
        Bitmap reused = bitmapPool.pollLast(); // reutiliza memoria: cero GC por hoja
        if (reused != null && (reused.getWidth() != bw || reused.getHeight() != bh)) {
            reused.recycle();
            reused = null;
        }
        if (reused != null) reused.eraseColor(0);
        p.bmp = reused != null ? reused : Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888);
        p.c = new Canvas(p.bmp);
        p.c.save();
        p.c.scale(cs, cs);
        p.c.translate(-bx * blockW * lodMul, -by * blockH * lodMul); // mundo -> coords locales
        int rendered = 0;
        if (any) {
            // Bajo nivel de detalle: con caches pequenas se deciman puntos
            // (los que caen en el mismo pixel se omiten): cero perdida visible.
            float lodStep = cs < 0.75f ? 1.5f / cs : 0f;
            // Una traza que cruza varias celdas del mismo bloque llega dos
            // veces; el dedup con renderStamp evita el doble alpha.
            long mark = ++renderStamp;
            for (int gy = gy0; gy <= gy1; gy++) {
                for (int gx = gx0; gx <= gx1; gx++) {
                    ArrayList<Stroke> bucket = grid.get(gridKey(gx, gy));
                    if (bucket == null) continue;
                    for (int i = 0; i < bucket.size(); i++) {
                        Stroke st = bucket.get(i);
                        if (st.renderStamp == mark) continue;
                        if (strokeTouchesBlock(st, l, r, top, bot)) {
                            st.renderStamp = mark;
                            rendered++;
                            cacheRenderer.renderStroke(p.c, st, lodStep);
                        }
                    }
                }
            }
            for (int i = 0; i < gridOverflow.size(); i++) {
                Stroke st = gridOverflow.get(i);
                if (st.renderStamp == mark) continue;
                if (strokeTouchesBlock(st, l, r, top, bot)) {
                    st.renderStamp = mark;
                    rendered++;
                    cacheRenderer.renderStroke(p.c, st, lodStep);
                }
            }
        }
        p.c.restore();
        caches.put(key, p);
        return p;
    }

    // ---------------------------------------------------------------- rasterizado asincrono

    /**
     * Espacio para un bitmap-cache nuevo: desaloja el bloque mas lejano al
     * centro de lo visible, nunca el que hay bajo el lapiz. Tope:
     * min(MAX_CACHES, visibles + 3) para no acumular decenas de bitmaps
     * (memoria = tirones en hardware viejo).
     */
    private void evictFarthestForNewCache() {
        float worldL = -viewport.tx / viewport.scale;
        float worldR = (-viewport.tx + viewW) / viewport.scale;
        float worldT = -viewport.ty / viewport.scale;
        float worldB = (-viewport.ty + viewH) / viewport.scale;
        int fb = cacheXAt(worldL), lb = cacheXAt(worldR);
        int ft = cacheYAt(worldT), lbt = cacheYAt(worldB);
        // Buffer por niveles: visibles + anillo medio + anillo minimo. Con
        // el tope historico MAX_CACHES la memoria sigue acotada (los niveles
        // externos son bitmaps pequenos); antes +3 expulsaba el anillo antes
        // de que sirviera, dejando el buffer vacio.
        int cap = Math.min(MAX_CACHES,
                Math.max(MIN_CACHES, (lb - fb + 1) * (lbt - ft + 1) + 16));
        if (caches.size() < cap) return;
        float cbx = (fb + lb) * 0.5f, cby = (ft + lbt) * 0.5f;
        int farKey = -1;
        float farDist = -1f;
        for (int k = 0; k < caches.size(); k++) {
            int kk = caches.keyAt(k);
            // Ningun bloque del trazo en curso se desaloja: su tinta aun no
            // esta en strokes y reconstruirlo la borraria hasta soltar.
            if (liveKeys.contains(kk)) continue;
            float dx = decodeKeyX(kk) - cbx;
            float dy = decodeKeyY(kk) - cby;
            float d = dx * dx + dy * dy;
            if (d > farDist) { farDist = d; farKey = kk; }
        }
        if (farKey >= 0) {
            Page old = caches.get(farKey);
            // No se reencola a la pila mientras hay un trazo en vivo: su
            // bitmap puede seguir en uso (bloques previos del trazo).
            if (old != null && old.bmp != null && !drawing) {
                poolBmp(old.bmp);
            }
            caches.delete(farKey);
        }
    }

    /**
     * Trazos que tocan el bloque (bx, by), en una copia propia para el hilo de
     * fondo (la grid es un HashMap: no es thread-safe). Solo hilo UI.
     * null si el bloque esta vacio.
     */
    private ArrayList<Stroke> collectBlockStrokes(int bx, int by) {
        ensureGrid();
        float top = by * blockH * lodMul, bot = top + blockH * lodMul;
        float l = bx * blockW * lodMul, r = l + blockW * lodMul;
        int gx0 = (int) Math.floor(l / blockW);
        int gx1 = (int) Math.floor((r - 0.01f) / blockW);
        int gy0 = (int) Math.floor(top / blockH);
        int gy1 = (int) Math.floor(bot / blockH);
        ArrayList<Stroke> touch = null;
        for (int gy = gy0; gy <= gy1; gy++) {
            for (int gx = gx0; gx <= gx1; gx++) {
                ArrayList<Stroke> bucket = grid.get(gridKey(gx, gy));
                if (bucket == null) continue;
                for (int i = 0; i < bucket.size(); i++) {
                    Stroke st = bucket.get(i);
                    if (strokeTouchesBlock(st, l, r, top, bot)) {
                        if (touch == null) touch = new ArrayList<>(4);
                        touch.add(st);
                    }
                }
            }
        }
        for (int i = 0; i < gridOverflow.size(); i++) {
            Stroke st = gridOverflow.get(i);
            if (strokeTouchesBlock(st, l, r, top, bot)) {
                if (touch == null) touch = new ArrayList<>(1);
                touch.add(st);
            }
        }
        return touch;
    }

    /**
     * Encola el rasterizado de un bloque en el hilo de fondo. El hilo UI sigue
     * pintandolo vectorial (drawBlockDirect) hasta que el bitmap este listo:
     * un bloque denso nunca produce un cuadro de 60+ ms en el hilo principal.
     *
     * @param touch    trazos que tocan el bloque (recolectados en el hilo UI);
     *                 null/vacio => se publica un Page vacio al instante.
     * @param scaleReq resolucion mundo->bitmap pedida (prefetch: reducida).
     * @param replace  true => el resultado pisa la cache existente (refinado
     *                 de prefetch); false => solo si no hay cache (miss normal).
     */
    private void enqueueBlockAsync(int bx, int by, ArrayList<Stroke> touch,
                                   float scaleReq, boolean replace) {
        int key = cacheKey(bx, by);
        if (touch == null || touch.isEmpty()) {
            // Bloque vacio: sin bitmap, cero memoria (onDraw lo salta).
            if (caches.get(key) == null) caches.put(key, new Page());
            return;
        }
        if (!replace && pendingJobs.containsKey(key)) return; // ya en vuelo
        if (pendingJobs.size() >= PENDING_MAX && !pendingJobs.containsKey(key)) return;
        if (drawing && key == cacheKey(liveBx, liveBy)) return; // bajo el lapiz
        final long ep = inkEpoch;
        final long seq = ++jobSeq;
        pendingJobs.put(key, seq);
        final float lod = lodMul;
        final float csReq = scaleReq;
        final int fbx = bx, fby = by;
        final ArrayList<Stroke> job = touch;
        inkExec.execute(new Runnable() {
            @Override
            public void run() {
                Bitmap bmp = null;
                float cs = 1f;
                try {
                    float maxWorld = Math.max(blockW * lod, blockH * lod);
                    cs = csReq;
                    if (maxWorld * cs > MAX_CACHE_DIM) cs = MAX_CACHE_DIM / maxWorld;
                    int bw = Math.max(1, Math.round(blockW * lod * cs));
                    int bh = Math.max(1, Math.round(blockH * lod * cs));
                    bmp = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888);
                    Canvas c = new Canvas(bmp);
                    c.save();
                    c.scale(cs, cs);
                    c.translate(-fbx * blockW * lod, -fby * blockH * lod);
                    float lodStep = cs < 0.75f ? 1.5f / cs : 0f;
                    // Dedup local: una traza que cruza varias celdas del mismo
                    // bloque llega dos veces. renderStamp pertenece al hilo UI
                    // (dedup del dibujo directo): aqui se usa un HashSet propio.
                    HashSet<Stroke> seen = new HashSet<>();
                    for (int i = 0; i < job.size(); i++) {
                        Stroke st = job.get(i);
                        if (!seen.add(st)) continue;
                        bgRenderer.renderStroke(c, st, lodStep);
                    }
                    c.restore();
                } catch (Throwable ignored) {
                    if (bmp != null && !bmp.isRecycled()) bmp.recycle();
                    bmp = null;
                }
                final Bitmap fbmp = bmp;
                final float fcs = cs;
                post(new Runnable() {
                    @Override
                    public void run() {
                        // Sigue siendo el trabajo vigente de este bloque?
                        // (epoch/control de generacion; invalidateCachesAround
                        // y clearCaches anulan ids).
                        Long cur = pendingJobs.get(key);
                        if (cur == null || cur != seq) {
                            if (fbmp != null && !fbmp.isRecycled()) fbmp.recycle();
                            return;
                        }
                        pendingJobs.remove(key);
                        if (ep != inkEpoch) { // caches invalidadas desde entonces
                            if (fbmp != null && !fbmp.isRecycled()) fbmp.recycle();
                            return;
                        }
                        if (drawing && key == cacheKey(liveBx, liveBy)) {
                            // El bloque esta bajo el lapiz: su canvas en vivo
                            // manda; el resultado se descarta.
                            if (fbmp != null && !fbmp.isRecycled()) fbmp.recycle();
                            return;
                        }
                        Page p = new Page();
                        p.bmp = fbmp;
                        p.cs = fcs;
                        Page old = caches.get(key);
                        if (old != null && !replace) {
                            // Ya hay cache (se pinto en vivo o por otro medio):
                            // este resultado es de un snapshot viejo.
                            if (fbmp != null && !fbmp.isRecycled()) fbmp.recycle();
                            return;
                        }
                        if (old != null && old.bmp != null && old.cs >= fcs) {
                            // La cache vigente esta a igual o mejor resolucion
                            // (p.ej. pagina con canvas y tinta en vivo): este
                            // resultado es un prefetch viejo que la degradaria.
                            if (fbmp != null && !fbmp.isRecycled()) fbmp.recycle();
                            return;
                        }
                        if (old != null && old.bmp != null && !drawing) {
                            poolBmp(old.bmp); // el refinado reemplaza al prefetch
                        }
                        if (old != null) caches.delete(key); // evita doble expulsion
                        evictFarthestForNewCache();
                        caches.put(key, p);
                        invalidate();
                    }
                });
            }
        });
    }

    /**
     * Prefetch de baja resolucion al terminar un gesto: los bloques visibles
     * + anillo de 1 que no tienen cache (o la tienen por debajo de la
     * resolucion pedida) se rasterizan en el hilo de fondo a PREFETCH_SCALE.
     * Asi el proximo gesto arranca con bitmaps listos en vez de pictar todo
     * vectorial. Se refinan a plena resolucion despues (refineLowQuality).
     */
    private void prefetchVisible() {
        float worldL = -viewport.tx / viewport.scale;
        float worldR = (-viewport.tx + viewW) / viewport.scale;
        float worldT = -viewport.ty / viewport.scale;
        float worldB = (-viewport.ty + viewH) / viewport.scale;
        int fb = cacheXAt(worldL) - 1, lb = cacheXAt(worldR) + 1;
        int ft = cacheYAt(worldT) - 1, lbt = cacheYAt(worldB) + 1;
        if (!isFree() && fb < 0) fb = 0; // franjas: la tinta empieza en x=0
        if (!isFree() && ft < 0) ft = 0;
        float target = Math.min(cacheScale, PREFETCH_SCALE);
        int n = 0;
        for (int by = ft; by <= lbt && n < PREFETCH_MAX; by++) {
            for (int bx = fb; bx <= lb && n < PREFETCH_MAX; bx++) {
                int key = cacheKey(bx, by);
                if (drawing && key == cacheKey(liveBx, liveBy)) continue;
                // Si ya hay un rasterizado en vuelo (p.ej. el alta resolucion
                // que lanzo onDraw), no se pisa con este prefetch de 0.5x:
                // degradaria la tinta visible. Se deja terminar.
                if (pendingJobs.containsKey(key)) continue;
                Page pg = caches.get(key);
                if (pg != null && pg.bmp != null && pg.cs >= target - 0.01f) continue;
                ArrayList<Stroke> touch = collectBlockStrokes(bx, by);
                if (touch == null || touch.isEmpty()) {
                    if (pg == null) caches.put(key, new Page());
                    continue;
                }
                enqueueBlockAsync(bx, by, touch, target, true);
                n++;
            }
        }
    }

    /**
     * Refinado progresivo: los bloques con cache de baja resolucion (prefetch
     * de un gesto anterior) se re-rasterizan a la resolucion actual en el hilo
     * de fondo. La tinta queda nitida poco despues de cada gesto, sin costo
     * en el hilo UI.
     */
    private void refineLowQuality() {
        float maxWorld = Math.max(blockW * lodMul, blockH * lodMul);
        if (maxWorld <= 0f) return;
        // Resolucion maxima alcanzable: la misma que aplica enqueueBlockAsync
        // (cacheScale topeada por MAX_CACHE_DIM). Refinar mas alla es inutil:
        // el trabajo se descartaria al publicarse (degradacion). Evita re-
        // encolar cada gesto los bloques ya nitidos en un zoom muy acercado.
        float maxCs = Math.min(cacheScale, MAX_CACHE_DIM / maxWorld);
        if (maxCs <= PREFETCH_SCALE + 0.01f) return; // nada que refinar
        float worldL = -viewport.tx / viewport.scale;
        float worldR = (-viewport.tx + viewW) / viewport.scale;
        float worldT = -viewport.ty / viewport.scale;
        float worldB = (-viewport.ty + viewH) / viewport.scale;
        int fb = cacheXAt(worldL), lb = cacheXAt(worldR);
        int ft = cacheYAt(worldT), lbt = cacheYAt(worldB);
        if (!isFree() && fb < 0) fb = 0;
        if (!isFree() && ft < 0) ft = 0;
        int n = 0;
        for (int by = ft; by <= lbt && n < PREFETCH_MAX; by++) {
            for (int bx = fb; bx <= lb && n < PREFETCH_MAX; bx++) {
                int key = cacheKey(bx, by);
                Page pg = caches.get(key);
                if (pg == null || pg.bmp == null) continue; // miss: lo atiende onDraw
                if (pg.cs >= maxCs - 0.01f) continue; // ya esta a la maxima
                ArrayList<Stroke> touch = collectBlockStrokes(bx, by);
                if (touch == null || touch.isEmpty()) continue;
                enqueueBlockAsync(bx, by, touch, maxCs, true);
                n++;
            }
        }
    }

    /**
     * Nivel MINIMO de calidad: anillo exterior (distancia 2) de los bloques
     * visibles. Se rasteriza una vez a baja resolucion en el hilo de fondo
     * para que al panear/alejar ya haya algo en memoria (contexto inmediato)
     * en vez de tirar de vectorial. Solo crea bitmaps que faltan: nunca
     * degrada uno existente y nunca duplica un trabajo en vuelo. La memoria
     * es minima (0.25x de la escala, ~40-260 KB por bloque).
     */
    private void prefetchFar() {
        if (blockW <= 0f || blockH <= 0f) return;
        float worldL = -viewport.tx / viewport.scale;
        float worldR = (-viewport.tx + viewW) / viewport.scale;
        float worldT = -viewport.ty / viewport.scale;
        float worldB = (-viewport.ty + viewH) / viewport.scale;
        int fbVis = cacheXAt(worldL), lbVis = cacheXAt(worldR);
        int ftVis = cacheYAt(worldT), lbtVis = cacheYAt(worldB);
        int fb = fbVis - 2, lb = lbVis + 2;
        int ft = ftVis - 2, lbt = lbtVis + 2;
        if (!isFree() && fb < 0) fb = 0;
        if (!isFree() && ft < 0) ft = 0;
        float maxWorld = Math.max(blockW * lodMul, blockH * lodMul);
        float cs = Math.max(cacheScale * TIER_FAR_FRAC, MIN_TIER_CS);
        if (maxWorld > 0f && maxWorld * cs > MAX_CACHE_DIM) cs = MAX_CACHE_DIM / maxWorld;
        int n = 0;
        for (int by = ft; by <= lbt && n < PREFETCH_FAR_MAX; by++) {
            for (int bx = fb; bx <= lb && n < PREFETCH_FAR_MAX; bx++) {
                // Los anillos interior/visible ya los atienden prefetchVisible
                // y refineLowQuality; aqui solo el anillo exterior.
                if (bx >= fbVis - 1 && bx <= lbVis + 1
                        && by >= ftVis - 1 && by <= lbtVis + 1) continue;
                int key = cacheKey(bx, by);
                if (drawing && key == cacheKey(liveBx, liveBy)) continue;
                if (caches.get(key) != null) continue;      // ya hay bitmap (o vacio)
                if (pendingJobs.containsKey(key)) continue; // ya en vuelo
                ArrayList<Stroke> touch = collectBlockStrokes(bx, by);
                if (touch == null || touch.isEmpty()) {
                    caches.put(key, new Page());
                    continue;
                }
                enqueueBlockAsync(bx, by, touch, cs, false);
                n++;
            }
        }
    }

    // ---------------------------------------------------------------- indice espacial

    private static long gridKey(int bx, int by) {
        return ((long) by << 32) ^ (bx & 0xFFFFFFFFL);
    }

    /** Indice de bloque con tope: coordenadas absurdas no reventan el indice. */
    private static long clampBlockIdx(float world, float size) {
        double v = Math.floor(world / size);
        if (v > 268435456d) return 268435456L;
        if (v < -268435456d) return -268435456L;
        return (long) v;
    }

    /** Reconstruye el indice solo si la estructura de trazas cambio. */
    private void ensureGrid() {
        if (!gridDirty) return;
        gridDirty = false;
        grid.clear();
        gridOverflow.clear();
        if (blockW <= 0f || blockH <= 0f) return;
        for (int s = 0; s < strokes.size(); s++) {
            Stroke st = strokes.get(s);
            if (st.pointCount() == 0) continue;
            float pad = st.width * 2f + 4f;
            long lx0 = clampBlockIdx(st.minX - pad, blockW);
            long lx1 = clampBlockIdx(st.maxX + pad, blockW);
            long ly0 = clampBlockIdx(st.minY - pad, blockH);
            long ly1 = clampBlockIdx(st.maxY + pad, blockH);
            if (lx1 - lx0 > 512 || ly1 - ly0 > 512) {
                gridOverflow.add(st); // trazo desmedido: se consulta en todos los bloques
                continue;
            }
            int x0 = (int) lx0, x1 = (int) lx1;
            int y0 = (int) ly0, y1 = (int) ly1;
            for (int by = y0; by <= y1; by++) {
                for (int bx = x0; bx <= x1; bx++) {
                    long k = gridKey(bx, by);
                    ArrayList<Stroke> bucket = grid.get(k);
                    if (bucket == null) {
                        bucket = new ArrayList<>(2);
                        grid.put(k, bucket);
                    }
                    bucket.add(st);
                }
            }
        }
    }

    /** Guiones punteados listos para el zoom actual (sin asignar por frame). */
    private void ensureDash(float scale) {
        if (dashScale > 0f && Math.abs(dashScale - scale) <= scale * 0.01f) return;
        dashScale = scale;
        dashLasso = new DashPathEffect(new float[] { 7f / scale, 5f / scale }, 0);
        dashSel = new DashPathEffect(new float[] { 6f / scale, 4f / scale }, 0);
    }

    /** Clave unica de bloque: bx,by en [-2048, 2047] caben en un int. */
    private static int cacheKey(int bx, int by) {
        return (by + 2048) * 4096 + (bx + 2048);
    }

    private static int decodeKeyX(int key) { return key % 4096 - 2048; }
    private static int decodeKeyY(int key) { return key / 4096 - 2048; }

    /** Celda de la cuadricula espacial: tamano BASE, independiente del zoom.
     *  Asi la cuadricula nunca se reconstruye al panear/zoomer (eso generaba
     *  basura O(N) y tirones); los bloques de cache LOD escanean las celdas
     *  que cubren. */
    private int blockXAt(float worldX) {
        if (blockW <= 0f) return 0;
        return (int) Math.floor(worldX / blockW);
    }

    private int blockYAt(float worldY) {
        if (blockH <= 0f) return 0;
        return (int) Math.floor(worldY / blockH);
    }

    /** Bloque de cache (x): depende del LOD actual. */
    private int cacheXAt(float worldX) {
        float bw = blockW * lodMul;
        if (bw <= 0f) return 0;
        return (int) Math.floor(worldX / bw);
    }

    /** Bloque de cache (y): depende del LOD actual. */
    private int cacheYAt(float worldY) {
        float bh = blockH * lodMul;
        if (bh <= 0f) return 0;
        return (int) Math.floor(worldY / bh);
    }

    private static boolean strokeTouchesBlock(Stroke s, float l, float r,
                                              float top, float bot) {
        float pad = s.width * 2f + 4f;
        return s.maxX + pad >= l && s.minX - pad <= r
                && s.maxY + pad >= top && s.minY - pad <= bot;
    }

    private float paperSpacing() {
        // Cuadricula de ~7mm en pantallas de ~160dpi; escala con el zoom.
        return 28f * density;
    }

    private int pageAt(float worldY) {
        if (basePageH <= 0f) return 0;
        return (int) Math.floor(worldY / basePageH);
    }

    private float clampPageX(float x) {
        if (isFree()) return x;
        float right = rightEdge();
        if (x < 0f) return 0f;
        if (x > right) return right;
        return x;
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        if (capturing) {
            // Render interno del snapshot: solo contenido estable, sin tocar
            // caches ni lanzar trabajos. Se ejecuta una vez, en reposo.
            drawSnapshotScene(canvas);
            return;
        }
        long hudT0 = PERF_DIAG ? System.nanoTime() : 0L;
        if ((pinchGesture || settling) && !gestureReady) {
            captureGestureSnapshot(true);
        }
        if ((pinchGesture || settling) && gestureReady) {
            // El gesto manda: mover el ultimo cuadro estable es casi gratis y
            // no espera a re-rasterizar nada. Los tiles listos van nitidos.
            drawGestureFallback(canvas);
            if (settling) maybeFinishSettling();
            afterDraw(canvas, hudT0);
            return;
        }
        hudSnapshot = false;
        // Reparacion perezosa de planos en franja: necesita la vista medida.
        // El rango pasa a ser identidad con el plano nuevo (graficas viejas
        // sin rango propio, rangeSet=false).
        if (planeRepairPending && viewW > 0f && viewH > 0f && !plots.isEmpty()) {
            planeRepairPending = false;
            float[] vis = functionPlaneAtView();
            boolean changed = false;
            for (int gi = 0; gi < plots.size(); gi++) {
                FuncPlot pl = plots.get(gi);
                float[] p = pl.plane;
                if (p[1] - p[0] >= 60f && p[3] - p[2] >= 60f) continue;
                p[0] = vis[0]; p[1] = vis[1];
                p[2] = vis[2]; p[3] = vis[3];
                if (!pl.rangeSet) {
                    pl.range[0] = vis[0]; pl.range[1] = vis[1];
                    pl.range[2] = vis[2]; pl.range[3] = vis[3];
                }
                changed = true;
            }
            if (changed) {
                recomputeFunctions();
                if (callback != null) callback.onInkChanged();
            }
        }
        canvas.save();
        canvas.translate(viewport.tx, viewport.ty);
        canvas.scale(viewport.scale, viewport.scale);

        float worldTop = -viewport.ty / viewport.scale;
        float worldBottom = (-viewport.ty + viewH) / viewport.scale;
        // El fondo es continuo y procedural: cubre todo lo visible. En lienzo
        // libre abarca tambien coordenadas negativas; en hojas, solo la franja.
        float worldL = isFree() ? -viewport.tx / viewport.scale : 0f;
        float worldR = isFree() ? (-viewport.tx + viewW) / viewport.scale : rightEdge();
        int oldSave = canvas.save();
        canvas.clipRect(worldL, worldTop, worldR, worldBottom);
        // Al alejar el zoom, la cuadricula se vuelve moire y carisima: se omite.
        float ps = paperSpacing();
        if (ps * viewport.scale < 5f) ps = 0f;
        paperRenderer.draw(canvas, paperStyle, worldL, worldTop, worldR, worldBottom,
                ps, density, darkPaper);
        canvas.restoreToCount(oldSave);

        // Imagenes y textos van debajo de la tinta, como en un cuaderno real.
        // La graficadora va aun debajo: es parte del "papel".
        drawFunctions(canvas, worldL, worldTop, worldR, worldBottom);
        drawImages(canvas, worldTop, worldBottom);
        drawTexts(canvas, worldTop, worldBottom);

        int fb = cacheXAt(worldL);
        int lb = cacheXAt(worldR);
        if (!isFree() && fb < 0) fb = 0; // franjas: la tinta empieza en x=0
        int ft = cacheYAt(worldTop);
        int lbt = cacheYAt(worldBottom);
        if (!isFree() && ft < 0) ft = 0;
        if (pinchMode) {
            // Gesto de zoom: se muestran los bitmaps YA cacheados (drawBitmap
            // es casi gratis) y solo lo que falte se pinta vectorial. Antes se
            // pintaba TODO vectorial y con varias paginas escritas era
            // lentisimo. No se rasteriza ni se cambia el LOD a mitad del gesto.
            hudDirect = false;
            hudBlocks = (lb - fb + 1) * (lbt - ft + 1);
            cacheBudget = 0;
            inFrameRaster = false;
            renderStamp++;
            // Resolucion reducida del prefetch del gesto: llega rapida (hilo de
            // fondo) y el refinado la sube al soltar. Cada bloque que falta se
            // encola UNA vez (si no hay trabajo en vuelo). No se pinta vectorial
            // aqui: eso clavaba el hilo UI y era la causa del "1 segundo de
            // latencia". Si aun no hay snapshot, el hueco se rellena en cuanto
            // llega el bitmap de fondo.
            float pinchCs = Math.min(cacheScale, PREFETCH_SCALE);
            for (int by = ft; by <= lbt; by++) {
                for (int bx = fb; bx <= lb; bx++) {
                    int key = cacheKey(bx, by);
                    Page pg = caches.get(key);
                    if (pg == null || pg.bmp == null) {
                        if (pg == null) {
                            if (!pendingJobs.containsKey(key)) {
                                ArrayList<Stroke> touch = collectBlockStrokes(bx, by);
                                if (touch == null || touch.isEmpty()) {
                                    caches.put(key, new Page()); // vacio: cero memoria
                                } else {
                                    enqueueBlockAsync(bx, by, touch, pinchCs, false);
                                }
                            }
                        }
                        continue;
                    }
                    pageRect.set(bx * blockW * lodMul, by * blockH * lodMul,
                            (bx + 1) * blockW * lodMul, (by + 1) * blockH * lodMul);
                    canvas.drawBitmap(pg.bmp, null, pageRect, bitmapPaint);
                }
            }
        } else if (isFree() && (lb - fb + 1) * (lbt - ft + 1) > DIRECT_THRESHOLD) {
            // Zoom muy alejado: dibujar la tinta directo es muchisimo mas
            // barato que crear/destruir decenas de caches grandes (churn).
            hudDirect = true;
            hudBlocks = (lb - fb + 1) * (lbt - ft + 1);
            drawStrokesDirect(canvas, worldL, worldTop, worldR, worldBottom);
        } else {
            hudDirect = false;
            hudBlocks = (lb - fb + 1) * (lbt - ft + 1);
            // Presupuesto por cuadro: solo se rasterizan unos pocos bloques
            // nuevos; el resto se pinta directo desde el indice espacial. Asi
            // alejar el zoom nunca dispara una rafaga de asignaciones.
            cacheBudget = CACHE_BUDGET_PER_FRAME;
            inFrameRaster = true;
            rasterDeadlineNs = System.nanoTime() + 9000000L; // 9 ms para rasterizar
            renderStamp++;
            for (int by = ft; by <= lbt; by++) {
                for (int bx = fb; bx <= lb; bx++) {
                    int key = cacheKey(bx, by);
                    Page pg = caches.get(key);
                    if (pg == null) {
                        // Bloque que falta: se decide la ruta por su costo.
                        // Barato (pocas trazos): rasterizar ya en el hilo UI
                        // (deadline de 9 ms). Denso: hilo de fondo + pintado
                        // vectorial este cuadro; el bitmap llega en los
                        // siguientes. Antes todo era sincrono y un bloque
                        // denso clavaba un cuadro de 60-137 ms.
                        ArrayList<Stroke> touch = collectBlockStrokes(bx, by);
                        if (touch == null || touch.isEmpty()) {
                            caches.put(key, new Page()); // vacio: cero memoria
                        } else if (touch.size() <= SYNC_BLOCK_MAX_STROKES
                                && cacheBudget > 0) {
                            pg = ensureCache(bx, by);
                            if (pg != null && pg.bmp != null) cacheBudget--;
                        }
                        if (pg == null) {
                            enqueueBlockAsync(bx, by, touch, cacheScale, false);
                            drawBlockDirect(canvas, bx, by);
                            continue;
                        }
                    }
                    if (pg.bmp == null) continue; // bloque vacio
                    pageRect.set(bx * blockW * lodMul, by * blockH * lodMul,
                            (bx + 1) * blockW * lodMul, (by + 1) * blockH * lodMul);
                    canvas.drawBitmap(pg.bmp, null, pageRect, bitmapPaint);
                }
            }
            inFrameRaster = false;
        }

        if (shaping) drawShapePreview(canvas);

        if (movingSelection) drawSelectionPreview(canvas);
        if (hasSelection) drawSelectionChrome(canvas);
        if (lassoing) {
            selPaint.setStyle(Paint.Style.STROKE);
            selPaint.setColor(darkPaper ? 0xFF8FC3C4 : 0xFF2E5E63);
            float s = 1.6f / viewport.scale;
            selPaint.setStrokeWidth(s);
            ensureDash(viewport.scale);
            selPaint.setPathEffect(dashLasso);
            canvas.drawPath(lassoPath, selPaint);
            selPaint.setPathEffect(null);
        }
        if (erasing && cursorX >= 0) {
            canvas.drawCircle(cursorX, cursorY, eraseRadiusWorld, cursorFill);
            canvas.drawCircle(cursorX, cursorY, eraseRadiusWorld, cursorPaint);
        }
        canvas.restore();
        if (layered && layerBmp != null) {
            canvas.drawBitmap(layerBmp, 0, 0, layerPaint);
        }
        afterDraw(canvas, hudT0);
    }

    /** Cierre comun de cuadro: HUD, contadores y programacion del snapshot en
     *  reposo. Se usa tanto en la ruta normal como en el modo gesto. */
    private void afterDraw(Canvas canvas, long hudT0) {
        if (!PERF_DIAG) return; // diagnostico apagado en la version publicada
        hudDrawMs += ((System.nanoTime() - hudT0) / 1000000f - hudDrawMs) * 0.15f;
        if (perfHud) drawPerfHud(canvas);
        // Registro automatico por segundo: permite diagnosticar tirones desde
        // logcat sin depender de capturas de pantalla.
        perfFrameCount++;
        long pNow = System.nanoTime();
        if (pNow - perfLastLogNs >= 1000000000L) {
            perfLastLogNs = pNow;
            Runtime rt = Runtime.getRuntime();
            android.util.Log.i("NotasPerf", String.format(java.util.Locale.US,
                    "draw=%.1fms fps=%d zoom=%.2f lod=%d cs=%.2f %s blk=%d cache=%d pool=%d pend=%d tr=%d heap=%dMB",
                    hudDrawMs, perfFrameCount, viewport.scale, lodMul, cacheScale,
                    hudSnapshot ? "SNAP" : (hudDirect ? "DIRECT" : "CACHE"),
                    hudBlocks, caches.size(), bitmapPool.size(), pendingJobs.size(),
                    strokes.size(),
                    (rt.totalMemory() - rt.freeMemory()) / 1048576L));
            perfFrameCount = 0;
        }
    }

    /** HUD de diagnostico: ms de dibujo, zoom, ruta de tinta y contadores. */
    private void drawPerfHud(Canvas canvas) {
        String route = hudSnapshot ? "SNAP" : (hudDirect ? "DIRECTO" : "CACHE");
        String s = String.format(java.util.Locale.US,
                "%.1f ms | zoom %.2f | %s | blk %d | cache %d | trazos %d",
                hudDrawMs, viewport.scale, route,
                hudBlocks, caches.size(), strokes.size());
        float w = hudPaint.measureText(s) + 16f;
        canvas.drawRect(8f, 8f, 8f + w, 38f, hudBg);
        canvas.drawText(s, 16f, 28f, hudPaint);
    }

    // ---------------------------------------------------------------- respaldo de gestos

    /** El snapshot ya no representa el contenido actual (nota, tinta, estilo). */
    private void invalidateGestureSnapshot() {
        gestureReady = false;
        settling = false;
    }

    /**
     * Congela el cuadro actual en un bitmap de pantalla. Se dibuja solo con
     * caches ya listas (nada vectorial), asi que en reposo cuesta pocos ms.
     * Durante el gesto este bitmap se transforma con el viewport: el zoom
     * responde al instante aunque la tinta se vea pixelada un momento.
     */
    private void captureGestureSnapshot(boolean force) {
        if (capturing || viewW <= 0f || viewH <= 0f) return;
        if (!force && (pinchGesture || settling || drawing)) return;
        int w = Math.max(1, Math.round(viewW * SNAPSHOT_FRAC));
        int h = Math.max(1, Math.round(viewH * SNAPSHOT_FRAC));
        if (gestureBmp == null || gestureBmp.isRecycled()
                || gestureBmp.getWidth() != w || gestureBmp.getHeight() != h
                || gestureBmp.getConfig() != Bitmap.Config.RGB_565) {
            if (gestureBmp != null) gestureBmp.recycle();
            // RGB_565: el snapshot es solo para mover durante el gesto. La
            // mitad de memoria/escritura que ARGB y sin canal alfa (el fondo
            // ya se rellena), suficiente para que se vea "pixelado" un momento.
            gestureBmp = Bitmap.createBitmap(w, h, Bitmap.Config.RGB_565);
            gestureCanvas = new Canvas(gestureBmp);
        }
        gestureBmp.eraseColor(paperColor);
        capturing = true;
        int csave = gestureCanvas.save();
        try {
            // Dibujo directo al bitmap (sin View.draw): el fondo ya esta
            // borrado arriba y nos ahorramos una pasada completa de pantalla.
            gestureCanvas.scale(SNAPSHOT_FRAC, SNAPSHOT_FRAC);
            drawSnapshotScene(gestureCanvas);
            gestureScale = viewport.scale;
            gestureTx = viewport.tx;
            gestureTy = viewport.ty;
            gestureReady = true;
        } catch (Throwable ignored) {
            gestureReady = false;
        } finally {
            gestureCanvas.restoreToCount(csave);
            capturing = false;
        }
    }

    /** Contenido estable en coordenadas del viewport; nunca rasteriza ni
     *  encola trabajo (se usa dentro del snapshot). */
    private void drawSnapshotScene(Canvas canvas) {
        canvas.save();
        canvas.translate(viewport.tx, viewport.ty);
        canvas.scale(viewport.scale, viewport.scale);
        float worldTop = -viewport.ty / viewport.scale;
        float worldBottom = (-viewport.ty + viewH) / viewport.scale;
        float worldL = isFree() ? -viewport.tx / viewport.scale : 0f;
        float worldR = isFree() ? (-viewport.tx + viewW) / viewport.scale : rightEdge();
        int oldSave = canvas.save();
        canvas.clipRect(worldL, worldTop, worldR, worldBottom);
        float ps = paperSpacing();
        if (ps * viewport.scale < 5f) ps = 0f;
        paperRenderer.draw(canvas, paperStyle, worldL, worldTop, worldR, worldBottom,
                ps, density, darkPaper);
        canvas.restoreToCount(oldSave);

        drawFunctions(canvas, worldL, worldTop, worldR, worldBottom);
        drawImages(canvas, worldTop, worldBottom);
        drawTexts(canvas, worldTop, worldBottom);

        int fb = cacheXAt(worldL), lb = cacheXAt(worldR);
        int ft = cacheYAt(worldTop), lbt = cacheYAt(worldBottom);
        if (!isFree() && fb < 0) fb = 0;
        if (!isFree() && ft < 0) ft = 0;
        for (int by = ft; by <= lbt; by++) {
            for (int bx = fb; bx <= lb; bx++) {
                Page pg = caches.get(cacheKey(bx, by));
                if (pg == null || pg.bmp == null) continue;
                pageRect.set(bx * blockW * lodMul, by * blockH * lodMul,
                        (bx + 1) * blockW * lodMul, (by + 1) * blockH * lodMul);
                canvas.drawBitmap(pg.bmp, null, pageRect, bitmapPaint);
            }
        }
        canvas.restore();
    }

    /**
     * Dibujo del modo gesto: el snapshot estable se transforma con el
     * viewport actual y se recortan las zonas que ya tienen tile, para no
     * sumar la tinta dos veces. Los tiles actuales se pintan nitidos encima.
     */
    private void drawGestureFallback(Canvas canvas) {
        if (pinchGesture) enqueueVisibleForPinch();
        float worldL = -viewport.tx / viewport.scale;
        float worldR = (-viewport.tx + viewW) / viewport.scale;
        float worldT = -viewport.ty / viewport.scale;
        float worldB = (-viewport.ty + viewH) / viewport.scale;
        int fb = cacheXAt(worldL), lb = cacheXAt(worldR);
        int ft = cacheYAt(worldT), lbt = cacheYAt(worldB);
        if (!isFree() && fb < 0) fb = 0;
        if (!isFree() && ft < 0) ft = 0;
        hudSnapshot = true;
        hudDirect = false;
        hudBlocks = (lb - fb + 1) * (lbt - ft + 1);
        float bw = blockW * lodMul * viewport.scale;
        float bh = blockH * lodMul * viewport.scale;
        int save = canvas.save();
        // Recorta del snapshot todas las zonas con bitmap actual: se veran
        // nitidas y sin doble alpha.
        for (int by = ft; by <= lbt; by++) {
            for (int bx = fb; bx <= lb; bx++) {
                Page pg = caches.get(cacheKey(bx, by));
                if (pg == null || pg.bmp == null) continue;
                float l = bx * bw + viewport.tx;
                float t = by * bh + viewport.ty;
                canvas.clipRect(l, t, l + bw, t + bh, Region.Op.DIFFERENCE);
            }
        }
        if (gestureBmp != null && !gestureBmp.isRecycled()) {
            float r = viewport.scale / gestureScale;
            canvas.translate(viewport.tx - gestureTx * r, viewport.ty - gestureTy * r);
            canvas.scale(r, r);
            pageRect.set(0f, 0f, viewW, viewH);
            canvas.drawBitmap(gestureBmp, null, pageRect, gesturePaint);
        }
        canvas.restoreToCount(save);

        save = canvas.save();
        canvas.translate(viewport.tx, viewport.ty);
        canvas.scale(viewport.scale, viewport.scale);
        for (int by = ft; by <= lbt; by++) {
            for (int bx = fb; bx <= lb; bx++) {
                Page pg = caches.get(cacheKey(bx, by));
                if (pg == null || pg.bmp == null) continue;
                pageRect.set(bx * blockW * lodMul, by * blockH * lodMul,
                        (bx + 1) * blockW * lodMul, (by + 1) * blockH * lodMul);
                canvas.drawBitmap(pg.bmp, null, pageRect, bitmapPaint);
            }
        }
        canvas.restoreToCount(save);
    }

    /** Encola (sin dibujar vectorial) los bloques visibles que falten durante
     *  el pinch. Cuando su bitmap llega, el tile sustituye al snapshot. */
    private void enqueueVisibleForPinch() {
        if (pendingJobs.size() >= PENDING_MAX) return;
        float worldL = -viewport.tx / viewport.scale;
        float worldR = (-viewport.tx + viewW) / viewport.scale;
        float worldT = -viewport.ty / viewport.scale;
        float worldB = (-viewport.ty + viewH) / viewport.scale;
        int fb = cacheXAt(worldL), lb = cacheXAt(worldR);
        int ft = cacheYAt(worldT), lbt = cacheYAt(worldB);
        if (!isFree() && fb < 0) fb = 0;
        if (!isFree() && ft < 0) ft = 0;
        float cs = Math.min(cacheScale, PREFETCH_SCALE);
        for (int by = ft; by <= lbt; by++) {
            for (int bx = fb; bx <= lb; bx++) {
                int key = cacheKey(bx, by);
                if (pendingJobs.containsKey(key)) continue;
                if (caches.get(key) != null) continue;
                if (drawing && key == cacheKey(liveBx, liveBy)) continue;
                ArrayList<Stroke> touch = collectBlockStrokes(bx, by);
                if (touch == null || touch.isEmpty()) {
                    caches.put(key, new Page());
                } else {
                    enqueueBlockAsync(bx, by, touch, cs, false);
                }
            }
        }
    }

    /** Hay una entrada de cache para cada bloque visible (aunque sea vacio o
     *  de baja resolucion): ya se puede abandonar el snapshot sin huecos. */
    private boolean visibleCachesReady() {
        float worldL = -viewport.tx / viewport.scale;
        float worldR = (-viewport.tx + viewW) / viewport.scale;
        float worldT = -viewport.ty / viewport.scale;
        float worldB = (-viewport.ty + viewH) / viewport.scale;
        int fb = cacheXAt(worldL), lb = cacheXAt(worldR);
        int ft = cacheYAt(worldT), lbt = cacheYAt(worldB);
        if (!isFree() && fb < 0) fb = 0;
        if (!isFree() && ft < 0) ft = 0;
        for (int by = ft; by <= lbt; by++) {
            for (int bx = fb; bx <= lb; bx++) {
                if (caches.get(cacheKey(bx, by)) == null) return false;
            }
        }
        return true;
    }

    /** Pinch terminado: si la tinta aun no esta, se mantiene el snapshot hasta
     *  que los tiles visibles esten listos (o venza el plazo de seguridad). */
    private void finishPinchGesture() {
        pinchGesture = false;
        if (!gestureReady) captureGestureSnapshot(true);
        if (visibleCachesReady()) {
            settling = false;
            invalidate();
        } else {
            settling = true;
            settleDeadlineNs = System.nanoTime() + SETTLE_TIMEOUT_NS;
            invalidate();
        }
    }

    /** Sale del modo snapshot en cuanto todos los bloques visibles tienen
     *  cache; si algo falla, el plazo evita quedarse congelado para siempre. */
    private void maybeFinishSettling() {
        if (!settling) return;
        if (!visibleCachesReady() && System.nanoTime() < settleDeadlineNs) return;
        settling = false;
        // Los tiles que acaban de llegar suelen ser el prefetch de 0.5x:
        // se refinan a la resolucion actual en segundo plano.
        refineLowQuality();
        invalidate();
    }

    /**
     * Tinta visible dibujada directo (zoom muy alejado, sin caches). Usa el
     * indice espacial: solo se visitan los bloques visibles y cada trazo se
     * pinta una sola vez (renderStamp). Barrer todas las trazas de la nota
     * por cuadro era O(N) y con cientos de trazos = tirones seguros.
     */
    private void drawStrokesDirect(Canvas canvas, float wl, float wt,
                                   float wr, float wb) {
        ensureGrid();
        renderStamp++;
        // Decimacion a ~1.5 px de pantalla (3 px durante el pinch, donde la
        // nitidez importa menos que la fluidez). A lo lejos los puntos
        // sobrantes caen en el mismo pixel y el rasterizado baja a la cuarta.
        float step = (pinchMode ? 3f : 1.5f) / viewport.scale;
        int fb = blockXAt(wl), lb = blockXAt(wr);
        int ft = blockYAt(wt), lbt = blockYAt(wb);
        for (int by = ft; by <= lbt; by++) {
            for (int bx = fb; bx <= lb; bx++) {
                ArrayList<Stroke> bucket = grid.get(gridKey(bx, by));
                if (bucket == null) continue;
                for (int i = 0; i < bucket.size(); i++) {
                    Stroke st = bucket.get(i);
                    if (st.renderStamp == renderStamp) continue;
                    st.renderStamp = renderStamp;
                    cacheRenderer.renderStrokeFast(canvas, st, step);
                }
            }
        }
        for (int i = 0; i < gridOverflow.size(); i++) {
            Stroke st = gridOverflow.get(i);
            if (st.renderStamp == renderStamp) continue;
            float pad = st.width + 4f;
            if (st.maxX + pad < wl || st.minX - pad > wr) continue;
            if (st.maxY + pad < wt || st.minY - pad > wb) continue;
            st.renderStamp = renderStamp;
            cacheRenderer.renderStrokeFast(canvas, st, step);
        }
    }

    private void drawImages(Canvas canvas, float top, float bottom) {
        for (int i = 0; i < images.size(); i++) {
            PageImage im = images.get(i);
            if (movingSelection && selImages.contains(im.id)) continue;
            if (im.y > bottom || im.y + im.h < top) continue;
            Bitmap bmp = imageBitmap(im);
            if (bmp == null) continue;
            imageDst.set(im.x, im.y, im.x + im.w, im.y + im.h);
            canvas.drawBitmap(bmp, null, imageDst, imagePaint);
        }
    }

    private void drawTexts(Canvas canvas, float top, float bottom) {
        for (int i = 0; i < texts.size(); i++) {
            TextItem t = texts.get(i);
            if (movingSelection && selTexts.contains(t.id)) continue;
            if (t.y > bottom) continue;
            StaticLayout l = layoutFor(t);
            if (t.y + l.getHeight() < top) continue;
            TextRenderer.draw(canvas, t, l);
        }
    }

    /** Planos + funciones graficadas (coords de mundo, bajo la tinta). */
    private void drawFunctions(Canvas canvas, float wl, float wt, float wr, float wb) {
        if (plots.isEmpty()) return;
        if ((movingSelection || resizing) && selPlot >= 0) {
            // la gráfica en edición la pinta la vista previa
            for (int gi = 0; gi < plots.size(); gi++) {
                if (gi == selPlot) continue;
                drawPlotContent(canvas, gi, wl, wt, wr, wb, true);
            }
            return;
        }
        for (int gi = 0; gi < plots.size(); gi++) {
            drawPlotContent(canvas, gi, wl, wt, wr, wb, false);
        }
    }

    /** Pinta una gráfica (plano + funciones) con la transformación actual. */
    private void drawPlotContent(Canvas canvas, int gi, float wl, float wt,
                                 float wr, float wb, boolean noCull) {
        if (gi < 0 || gi >= plots.size()) return;
        FuncPlot pl = plots.get(gi);
        float x0 = pl.plane[0], x1 = pl.plane[1];
        float y0 = pl.plane[2], y1 = pl.plane[3];
        if (x1 <= x0 || y1 <= y0) return;
        if (!noCull && (x1 < wl || x0 > wr || y1 < wt || y0 > wb)) return;

        int save = canvas.save();
        // Recorte exacto al rectangulo del plano: nada se pinta fuera (ni el
        // medio trazo del borde ni superficies/sobresalientes), como pidio el
        // usuario: lo que queda afuera del espacio del grafico no se ve.
        canvas.clipRect(x0, y0, x1, y1);

        FunctionRenderer.drawPlane(canvas, x0, x1, y0, y1,
                pl.range[0], pl.range[1], pl.range[2], pl.range[3],
                viewport.scale, darkPaper, wl, wt, wr, wb, funcPlanePaint);

        HashMap<Long, FunctionRenderer.Rendered> rendered = funcRendered;
        if (rendered != null && !pl.funcs.isEmpty()) {
            funcCurvePaint.setStyle(Paint.Style.STROKE);
            funcCurvePaint.setStrokeJoin(Paint.Join.ROUND);
            funcCurvePaint.setStrokeCap(Paint.Cap.ROUND);
            funcCurvePaint.setStrokeWidth(2.6f);
            for (int i = 0; i < pl.funcs.size(); i++) {
                FunctionItem f = pl.funcs.get(i);
                funcCurvePaint.setColor(f.color); // cada funcion con su color
                FunctionRenderer.drawRendered(canvas, f, rendered.get(f.id),
                        funcCurvePaint, funcFillPaint);
            }
        }
        canvas.restoreToCount(save);
    }

    /** Plano sugerido para una funcion nueva: centrado en lo que el usuario
     *  esta viendo, del tamaño de la vista x 0.5; en modo hojas queda dentro
     *  de la pagina actual. */
    public float[] functionPlaneAtView() {
        float vw = (viewW > 0f ? viewW : 768f) / viewport.scale;
        float vh = (viewH > 0f ? viewH : 1024f) / viewport.scale;
        float cx = (-viewport.tx + (viewW > 0f ? viewW : 768f) * 0.5f) / viewport.scale;
        float cy = (-viewport.ty + (viewH > 0f ? viewH : 1024f) * 0.5f) / viewport.scale;
        float w = Math.max(40f, vw * 0.5f);
        float h = Math.max(40f, vh * 0.5f);
        if (!isFree()) {
            float pageW = getCanvasPageWidth();
            float ph = basePageH > 0f ? basePageH : (viewH > 0f ? viewH : 1024f);
            int page = (int) Math.floor(cy / ph);
            if (w > pageW) w = pageW;
            if (h > ph) h = ph;
            float x0 = (pageW - w) * 0.5f;
            float y0 = page * ph + (ph - h) * 0.5f;
            return new float[] { x0, x0 + w, y0, y0 + h };
        }
        return new float[] { cx - w * 0.5f, cx + w * 0.5f,
                cy - h * 0.5f, cy + h * 0.5f };
    }

    /** Selecciona la última gráfica (queda lista para mover/escalar). */
    public void selectFunctionPlane() {
        if (plots.isEmpty()) return;
        selectPlot(plots.size() - 1);
    }

    /** Selecciona una gráfica por índice (lazo/lista: mover/escalar/borrar). */
    public void selectPlot(int index) {
        if (index < 0 || index >= plots.size()) return;
        clearSelectionInternal();
        selPlot = index;
        hasSelection = true;
        capturePlaneEdit();
        recomputeSelectionBounds();
        notifySelectionState();
        invalidate();
    }

    /** Guarda el plano/rango de la gráfica seleccionada como estado "antes". */
    private void capturePlaneEdit() {
        if (selPlot >= 0 && selPlot < plots.size()) {
            plotEditBefore = selPlot;
            planeEditBefore = plots.get(selPlot).plane.clone();
            rangeEditBefore = plots.get(selPlot).range.clone();
        }
    }

    /** Avisa a la Activity del cambio de plano para registrarlo en deshacer. */
    private void commitPlaneEdit() {
        if (planeEditBefore == null || rangeEditBefore == null) return;
        if (plotEditBefore < 0 || plotEditBefore >= plots.size()) {
            plotEditBefore = -1;
            planeEditBefore = null;
            rangeEditBefore = null;
            return;
        }
        int pi = plotEditBefore;
        float[] bp = planeEditBefore, br = rangeEditBefore;
        plotEditBefore = -1;
        planeEditBefore = null;
        rangeEditBefore = null;
        if (callback != null) {
            FuncPlot pl = plots.get(pi);
            callback.onFuncPlaneCommitted(pi, bp, br,
                    pl.plane.clone(), pl.range.clone());
        }
    }

    /** Vista previa al arrastrar: cubre el original (con su fondo) y pinta movido. */
    private void drawSelectionPreview(Canvas canvas) {
        float pad = 10f / viewport.scale;
        int save = canvas.save();
        canvas.clipRect(selL - pad, selT - pad, selR + pad, selB + pad);
        selFill.setStyle(Paint.Style.FILL);
        selFill.setColor(paperColor);
        canvas.drawRect(selL - pad, selT - pad, selR + pad, selB + pad, selFill);
        paperRenderer.draw(canvas, paperStyle, selL - pad, selT - pad,
                selR + pad, selB + pad, paperSpacing(), density, darkPaper);
        canvas.restoreToCount(save);

        save = canvas.save();
        if (resizing) {
            canvas.scale(resKx, resKy, resAnchorX, resAnchorY);
        } else {
            canvas.translate(moveDx, moveDy);
        }
        for (int i = 0; i < selStrokes.size(); i++) {
            int idx = selStrokes.get(i);
            if (idx >= 0 && idx < strokes.size()) {
                cacheRenderer.renderStroke(canvas, strokes.get(idx));
            }
        }
        for (int i = 0; i < images.size(); i++) {
            PageImage im = images.get(i);
            if (!selImages.contains(im.id)) continue;
            Bitmap bmp = imageBitmap(im);
            if (bmp == null) continue;
            imageDst.set(im.x, im.y, im.x + im.w, im.y + im.h);
            canvas.drawBitmap(bmp, null, imageDst, imagePaint);
        }
        for (int i = 0; i < texts.size(); i++) {
            TextItem t = texts.get(i);
            if (selTexts.contains(t.id)) TextRenderer.draw(canvas, t, layoutFor(t));
        }
        if (selPlot >= 0 && selPlot < plots.size()) {
            // sin culling: la gráfica seleccionada va con la transformacion
            drawPlotContent(canvas, selPlot, -1e9f, -1e9f, 1e9f, 1e9f, true);
        }
        canvas.restoreToCount(save);
    }

    private void drawSelectionChrome(Canvas canvas) {
        float pad = 6f / viewport.scale;
        float l, t, r, b;
        if (resizing) {
            l = resAnchorX + (selL - resAnchorX) * resKx;
            r = resAnchorX + (selR - resAnchorX) * resKx;
            t = resAnchorY + (selT - resAnchorY) * resKy;
            b = resAnchorY + (selB - resAnchorY) * resKy;
        } else {
            float offX = movingSelection ? moveDx : 0f;
            float offY = movingSelection ? moveDy : 0f;
            l = selL + offX;
            t = selT + offY;
            r = selR + offX;
            b = selB + offY;
        }
        l -= pad; t -= pad; r += pad; b += pad;
        selPaint.setStyle(Paint.Style.STROKE);
        selPaint.setColor(darkPaper ? 0xFF8FC3C4 : 0xFF2E5E63);
        selPaint.setStrokeWidth(1.4f / viewport.scale);
        ensureDash(viewport.scale);
        selPaint.setPathEffect(dashSel);
        canvas.drawRect(l, t, r, b, selPaint);
        selPaint.setPathEffect(null);
        float hr = Math.max(3f, 4f / viewport.scale);
        handlePaint.setStyle(Paint.Style.FILL);
        handlePaint.setColor(darkPaper ? 0xFF8FC3C4 : 0xFF2E5E63);
        canvas.drawCircle(l, t, hr, handlePaint);
        canvas.drawCircle(r, t, hr, handlePaint);
        canvas.drawCircle(l, b, hr, handlePaint);
        canvas.drawCircle(r, b, hr, handlePaint);
    }

    private Bitmap imageBitmap(PageImage im) {
        Bitmap b = imageCache.get(im.id);
        if (b != null) return b;
        // Decodificacion ASINCRONA: el hilo de la UI nunca toca el archivo. Si
        // la foto no esta lista, este cuadro la omite y el callback la pinta al
        // terminar (invalidate). imagePending garantiza una sola lectura por
        // foto (aunque se pida en varios cuadros seguidos).
        if (imagePending.add(im.id)) {
            final java.io.File f = Storage.imageFile(getContext(), im.file);
            final long id = im.id;
            if (f.exists()) {
                imageExec.execute(() -> {
                    final Bitmap bmp = decodeImageScaled(f, IMAGE_MAX_DIM);
                    post(() -> {
                        imagePending.remove(id);
                        if (bmp == null) return;
                        imageCache.put(id, bmp);
                        while (imageCache.size() > IMAGE_CACHE_MAX) {
                            java.util.Iterator<Long> it = imageCache.keySet().iterator();
                            if (!it.hasNext()) break;
                            it.next();
                            it.remove(); // deja que el GC libere; reciclar aqui puede cortar el dibujo
                        }
                        invalidate();
                    });
                });
            } else {
                imagePending.remove(id); // archivo ausente: no reintentar cada cuadro
            }
        }
        return null;
    }

    /** Decodifica acotando el lado mayor a ~maxDim px (muestreo por potencias de
      *  2). Se ejecuta en el hilo de fondo (imageExec), nunca en el de la UI. */
    private static Bitmap decodeImageScaled(java.io.File f, int maxDim) {
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(f.getAbsolutePath(), o);
        int w = o.outWidth, h = o.outHeight;
        if (w <= 0 || h <= 0) return null;
        int sample = 1;
        while ((h / 2 / sample) >= maxDim && (w / 2 / sample) >= maxDim) sample *= 2;
        o.inSampleSize = sample;
        o.inJustDecodeBounds = false;
        o.inPreferredConfig = Bitmap.Config.ARGB_8888;
        return BitmapFactory.decodeFile(f.getAbsolutePath(), o);
    }

    private StaticLayout layoutFor(TextItem t) {
        TextCache tc = textCache.get(t.id);
        if (tc == null || tc.item != t) {
            tc = new TextCache();
            tc.item = t;
            tc.layout = TextRenderer.layout(t);
            textCache.put(t.id, tc);
        }
        return tc.layout;
    }

    // ---------------------------------------------------------------- entrada

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        int action = event.getActionMasked();
        switch (action) {
            case MotionEvent.ACTION_DOWN:
            case MotionEvent.ACTION_POINTER_DOWN: {
                int idx = event.getActionIndex();
                int id = event.getPointerId(idx);
                int tool = event.getToolType(idx);
                if (tool == MotionEvent.TOOL_TYPE_FINGER) {
                    // palma/dedo mientras se escribe o se selecciona: ignorar
                    if (drawing || movingSelection || resizing || lassoing) break;
                    // Con seleccion activa (lazo), el dedo mueve desde adentro
                    // y escala desde las esquinas; fuera de ella, pan normal.
                    if (hasSelection && config != null
                            && config.getTool() == PenConfig.TOOL_LASSO) {
                        float wx = viewport.worldX(event.getX(idx));
                        float wy = viewport.worldY(event.getY(idx));
                        int corner = hitCorner(wx, wy);
                        if (corner >= 0) {
                            startSelectionResize(idx, corner);
                            break;
                        }
                        if (insideSelection(wx, wy)) {
                            startSelectionMove(idx, wx, wy);
                            break;
                        }
                    }
                    addFinger(id, event.getX(idx), event.getY(idx));
                    if (fingerCount == 1) {
                        panMode = true;
                        pinchMode = false;
                        panLastX = fingerX[0];
                        panLastY = fingerY[0];
                        tapPointerId = id;
                        tapDownX = fingerX[0];
                        tapDownY = fingerY[0];
                        fingerTap = true;
                    } else if (fingerCount == 2) {
                        panMode = false;
                        // Respaldo del cuadro actual antes de empezar a mover:
                        // durante el pinch se transforma este bitmap y no se
                        // espera a rasterizar nada.
                        captureGestureSnapshot(true);
                        pinchGesture = true;
                        settling = false;
                        pinchMode = true;
                        pinchStartDist = fingerDistance();
                        pinchStartScale = viewport.scale;
                        fingerTap = false; // dos dedos: es zoom, no toque
                    } else {
                        // 3+ dedos: palma, cancelar gesto
                        panMode = pinchMode = false;
                        pinchGesture = false;
                    }
                } else if (drawPointerId == -1 && lassoPointerId == -1
                        && movePointerId == -1 && resizePointerId == -1
                        && (fingerCount == 0 || (config != null
                            && config.getTool() == PenConfig.TOOL_SHAPE))) {
                    int mode = config != null ? config.getTool() : PenConfig.TOOL_PEN;
                    if (mode == PenConfig.TOOL_TEXT) {
                        handleTextTap(event.getX(idx), event.getY(idx));
                    } else if (mode == PenConfig.TOOL_SHAPE) {
                        // El lapiz manda: si habia dedos (palma) se cancela su gesto.
                        fingerCount = 0;
                        panMode = pinchMode = false;
                        pinchGesture = false;
                        tapPointerId = -1;
                        fingerTap = false;
                        beginShape(id, event.getX(idx), event.getY(idx));
                    } else if (mode == PenConfig.TOOL_LASSO) {
                        float wx = viewport.worldX(event.getX(idx));
                        float wy = viewport.worldY(event.getY(idx));
                        if (hasSelection) {
                            // Esquinas: escala (lapiz o dedo); dentro: mover;
                            // fuera: un lazo nuevo reemplaza la seleccion.
                            int corner = hitCorner(wx, wy);
                            if (corner >= 0) {
                                startSelectionResize(id, corner);
                            } else if (insideSelection(wx, wy)) {
                                startSelectionMove(id, wx, wy);
                            } else {
                                startLasso(id, wx, wy);
                            }
                        } else {
                            startLasso(id, wx, wy);
                        }
                    } else {
                        startStroke(id, event.getX(idx), event.getY(idx),
                                event.getPressure(idx), tool);
                    }
                }
                return true;
            }
            case MotionEvent.ACTION_MOVE: {
                if (resizing) {
                    int idx = event.findPointerIndex(resizePointerId);
                    if (idx >= 0) {
                        updateSelectionResize(viewport.worldX(event.getX(idx)),
                                viewport.worldY(event.getY(idx)));
                    }
                    return true;
                }
                if (movingSelection) {
                    int idx = event.findPointerIndex(movePointerId);
                    if (idx >= 0) {
                        updateSelectionMove(viewport.worldX(event.getX(idx)),
                                viewport.worldY(event.getY(idx)));
                    }
                    return true;
                }
                if (lassoing) {
                    int idx = event.findPointerIndex(lassoPointerId);
                    if (idx >= 0) appendLasso(event.getX(idx), event.getY(idx));
                    return true;
                }
                if (drawing) {
                    int idx = event.findPointerIndex(drawPointerId);
                    if (idx >= 0) {
                        appendPoint(event.getX(idx), event.getY(idx), event.getPressure(idx));
                    }
                    return true;
                }
                if (shaping) {
                    int idx = event.findPointerIndex(shapePointerId);
                    if (idx >= 0
                            && event.getToolType(idx) != MotionEvent.TOOL_TYPE_FINGER) {
                        updateShape(event.getX(idx), event.getY(idx));
                        return true;
                    }
                    // El puntero de la figura no esta en este evento (o es un
                    // dedo con el mismo id): los dedos quedan libres para
                    // panear/zoom. Antes se tragaban por colision de ids.
                }
                for (int i = 0; i < fingerCount; i++) {
                    int fi = event.findPointerIndex(fingerIds[i]);
                    if (fi >= 0) {
                        fingerX[i] = event.getX(fi);
                        fingerY[i] = event.getY(fi);
                        if (fingerTap && fingerIds[i] == tapPointerId) {
                            float dx = fingerX[i] - tapDownX;
                            float dy = fingerY[i] - tapDownY;
                            if (dx * dx + dy * dy > TAP_SLOP * TAP_SLOP) fingerTap = false;
                        }
                    }
                }
                if (pinchMode && fingerCount == 2) {
                    float dist = fingerDistance();
                    if (dist > 10f && pinchStartDist > 10f) {
                        float midX = (fingerX[0] + fingerX[1]) * 0.5f;
                        float midY = (fingerY[0] + fingerY[1]) * 0.5f;
                        viewport.zoomAt(midX, midY, pinchStartScale * dist / pinchStartDist);
                        viewport.clampTranslation();
                        // Sin cambios de LOD durante el pinch: se pinta directo
                        // y al soltar se reconstruyen las caches repartidas.
                        notifyViewport();
                        invalidate();
                    }
                } else if (panMode && fingerCount == 1) {
                    viewport.pan(fingerX[0] - panLastX, fingerY[0] - panLastY);
                    panLastX = fingerX[0];
                    panLastY = fingerY[0];
                    viewport.clampTranslation();
                    notifyViewport();
                    invalidate();
                }
                return true;
            }
            case MotionEvent.ACTION_POINTER_UP:
            case MotionEvent.ACTION_UP: {
                int idx = event.getActionIndex();
                int id = event.getPointerId(idx);
                if (id == movePointerId) {
                    finishSelectionMove();
                } else if (id == resizePointerId) {
                    finishSelectionResize();
                } else if (id == lassoPointerId) {
                    finishLasso();
                } else if (id == drawPointerId) {
                    endStroke();
                } else if (id == shapePointerId) {
                    endShape();
                } else {
                    boolean wasTap = fingerTap && id == tapPointerId;
                    removeFinger(id);
                    tapPointerId = -1;
                    fingerTap = false;
                    if (fingerCount == 1 && pinchMode) {
                        pinchMode = false;
                        panMode = true;
                        panLastX = fingerX[0];
                        panLastY = fingerY[0];
                    } else if (fingerCount == 0) {
                        boolean wasPinch = pinchGesture;
                        if (panMode || pinchMode) onGestureEnd();
                        panMode = pinchMode = false;
                        if (wasPinch) {
                            finishPinchGesture();
                        } else {
                            pinchGesture = false;
                        }
                        // Un toque (sin arrastre) en modo Formas coloca un punto
                        // del conector: el dedo sirve para panear (arrastre) y
                        // tambien para marcar puntos.
                        if (wasTap && config != null
                                && config.getTool() == PenConfig.TOOL_SHAPE
                                && config.getShape() >= PenConfig.SHAPE_POLYLINE) {
                            addShapePoint(event.getX(idx), event.getY(idx));
                            hudLastTapNs = 0;
                        } else {
                            // Doble toque con dedo: alternar el HUD de
                            // rendimiento (solo si PERF_DIAG esta activo).
                            if (PERF_DIAG) {
                                long now = System.nanoTime();
                                float tx = event.getX(idx), ty = event.getY(idx);
                                if (now - hudLastTapNs < 350000000L) {
                                    float dx = tx - hudLastTapX, dy = ty - hudLastTapY;
                                    if (dx * dx + dy * dy < 3600f) perfHud = !perfHud;
                                }
                                hudLastTapNs = now;
                                hudLastTapX = tx;
                                hudLastTapY = ty;
                            }
                            invalidate();
                        }
                    }
                }
                return true;
            }
            case MotionEvent.ACTION_CANCEL: {
                if (drawing) endStroke();
                cancelShape();
                cancelSelectionGesture();
                fingerCount = 0;
                boolean wasPinch = pinchGesture;
                if (panMode || pinchMode) onGestureEnd();
                panMode = pinchMode = false;
                if (wasPinch) {
                    finishPinchGesture();
                } else {
                    pinchGesture = false;
                }
                return true;
            }
            case MotionEvent.ACTION_BUTTON_PRESS: {
                // Boton lateral del S Pen. Solo actua en reposo (sin trazo,
                // lazo, movimiento ni escalado en curso) para no romper el gesto.
                handlePenButton(event);
                return true;
            }
            case MotionEvent.ACTION_BUTTON_RELEASE: {
                return true;
            }
        }
        return true;
    }

    /** Tambien llega como evento generico cuando el lapiz esta en el aire. */
    @Override
    public boolean onGenericMotionEvent(MotionEvent event) {
        if (event.getActionMasked() == MotionEvent.ACTION_BUTTON_PRESS
                && handlePenButton(event)) {
            return true;
        }
        return super.onGenericMotionEvent(event);
    }

    /**
     * En el Note 10.1 2014 (SM-P350) el sistema INTERCEPTA el boton del S Pen
     * cuando la punta toca la pantalla; solo se puede detectar con el lapiz
     * VOLANDO sobre el visor (los eventos hover llevan el estado del boton).
     * Ahi se dispara la accion configurada.
     */
    @Override
    public boolean onHoverEvent(MotionEvent event) {
        int am = event.getActionMasked();
        if (am == MotionEvent.ACTION_HOVER_ENTER || am == MotionEvent.ACTION_HOVER_MOVE
                || am == MotionEvent.ACTION_HOVER_EXIT) {
            int bs = event.getButtonState();
            if (am == MotionEvent.ACTION_HOVER_EXIT) {
                hoverButtonWasDown = false; // el lapiz se alejo: reset del flanco
            } else if (bs != 0) {
                // Solo en el flanco de pulsacion (0 -> presionado): los
                // HOVER_MOVE se repiten mientras se mantiene el boton y
                // sin flanco la accion se dispararia en bucle.
                if (!hoverButtonWasDown) {
                    hoverButtonWasDown = true;
                    if (handlePenButton(event)) return true;
                }
            } else {
                hoverButtonWasDown = false;
            }
        }
        return super.onHoverEvent(event);
    }

    /** Devuelve si el evento era el boton del lapiz (y lo consume). */
    private boolean handlePenButton(MotionEvent event) {
        int bs = event.getButtonState();
        int ab = event.getActionButton();
        boolean penButton = (bs & MotionEvent.BUTTON_SECONDARY) != 0
                || (bs & MotionEvent.BUTTON_STYLUS_PRIMARY) != 0
                || (bs & MotionEvent.BUTTON_STYLUS_SECONDARY) != 0
                || ab == MotionEvent.BUTTON_SECONDARY
                || ab == MotionEvent.BUTTON_STYLUS_PRIMARY
                || ab == MotionEvent.BUTTON_STYLUS_SECONDARY;
        if (!penButton) return false;
        long now = System.nanoTime();
        if (now - lastPenButtonNs < 250000000L) return true; // duplicado
        lastPenButtonNs = now;
        if (drawPointerId == -1 && lassoPointerId == -1
                && movePointerId == -1 && resizePointerId == -1
                && callback != null) {
            callback.onPenButtonAction(penButtonAction);
        }
        return true;
    }

    private float fingerDistance() {
        float dx = fingerX[0] - fingerX[1];
        float dy = fingerY[0] - fingerY[1];
        return (float) Math.sqrt(dx * dx + dy * dy);
    }

    private void addFinger(int id, float x, float y) {
        if (fingerCount >= fingerIds.length) return;
        fingerIds[fingerCount] = id;
        fingerX[fingerCount] = x;
        fingerY[fingerCount] = y;
        fingerCount++;
    }

    private void removeFinger(int id) {
        for (int i = 0; i < fingerCount; i++) {
            if (fingerIds[i] == id) {
                System.arraycopy(fingerIds, i + 1, fingerIds, i, fingerCount - i - 1);
                System.arraycopy(fingerX, i + 1, fingerX, i, fingerCount - i - 1);
                System.arraycopy(fingerY, i + 1, fingerY, i, fingerCount - i - 1);
                fingerCount--;
                return;
            }
        }
    }

    /**
     * Pinta directo (sin cache) la tinta del bloque (bx, by), recortada a su
     * rectangulo. Se usa cuando el presupuesto de rasterizacion del cuadro se
     * agoto: cero asignaciones, la tinta aparece al instante y el bloque se
     * rasteriza en otro cuadro. El renderStamp evita repintar trazas que tocan
     * varios bloques sin cache.
     */
    private void drawBlockDirect(Canvas canvas, int bx, int by) {
        float l = bx * blockW * lodMul, t = by * blockH * lodMul;
        float r = l + blockW * lodMul, b = t + blockH * lodMul;
        ensureGrid();
        renderStamp++; // cada bloque necesita su propia marca (clip propio)
        float step = (pinchMode ? 3f : 1.5f) / viewport.scale; // decimacion en pantalla
        int save = canvas.save();
        canvas.clipRect(l, t, r, b);
        // El bloque abarca varias celdas BASE de la cuadricula.
        int gx0 = (int) Math.floor(l / blockW);
        int gx1 = (int) Math.floor((r - 0.01f) / blockW);
        int gy0 = (int) Math.floor(t / blockH);
        int gy1 = (int) Math.floor((b - 0.01f) / blockH);
        for (int gy = gy0; gy <= gy1; gy++) {
            for (int gx = gx0; gx <= gx1; gx++) {
                ArrayList<Stroke> bucket = grid.get(gridKey(gx, gy));
                if (bucket == null) continue;
                for (int i = 0; i < bucket.size(); i++) {
                    Stroke st = bucket.get(i);
                    if (st.renderStamp == renderStamp) continue;
                    st.renderStamp = renderStamp;
                    cacheRenderer.renderStrokeFast(canvas, st, step);
                }
            }
        }
        for (int i = 0; i < gridOverflow.size(); i++) {
            Stroke st = gridOverflow.get(i);
            if (st.renderStamp == renderStamp) continue;
            if (!strokeTouchesBlock(st, l, t, r, b)) continue;
            st.renderStamp = renderStamp;
            cacheRenderer.renderStrokeFast(canvas, st, step);
        }
        canvas.restoreToCount(save);
    }

    // ---------------------------------------------------------------- gestos

    /** Bloques visibles con un multiplicador de LOD dado. */
    private int lodCount(int mul) {
        float bw = blockW * mul, bh = blockH * mul;
        float wl = -viewport.tx / viewport.scale;
        float wr = (-viewport.tx + viewW) / viewport.scale;
        float wt = -viewport.ty / viewport.scale;
        float wb = (-viewport.ty + viewH) / viewport.scale;
        int cols = (int) Math.floor(wr / bw) - (int) Math.floor(wl / bw) + 1;
        int rows = (int) Math.floor(wb / bh) - (int) Math.floor(wt / bh) + 1;
        return cols * rows;
    }

    /** Ajusta el LOD de las caches con HISTERESIS: solo sube de nivel si ya
     *  hay mas de 12 bloques visibles, y solo baja si al bajar el nivel
     *  siguen quedando <= 9. Sin histéresis el LOD bailaba (1->2->4->2->1)
     *  durante un solo pinch y cada baile tiraba todas las caches. */
    private void updateLodForScale() {
        if (blockW <= 0f || blockH <= 0f) return;
        int mul = lodMul;
        while (mul < 8 && lodCount(mul) > 12) mul <<= 1;
        while (mul > 1 && lodCount(mul >> 1) <= 9) mul >>= 1;
        if (mul != lodMul) {
            lodMul = mul;
            // La cuadricula espacial NO depende del LOD (celdas base): no se
            // reconstruye. Solo mueren las caches, y el pool reutiliza memoria.
            clearCaches();
        }
    }

    /** Fin de gesto: si el zoom cambio bastante, re-rasterizar el cache nitido.
     *  El piso de resolucion ya no necesita ser alto: el LOD agranda los
     *  bloques al alejar, asi que los bitmaps se mantienen pequenos y nítidos
     *  a la vez. Umbral amplio: un zoom pequeno no justifica rehacer caches.
     *  La re-rasterizacion queda acotada por el presupuesto por cuadro. */
    private void onGestureEnd() {
        updateLodForScale();
        float target = Math.min(Math.max(viewport.scale, 0.1f), CACHE_SCALE_MAX);
        if (target > cacheScale + 0.2f) {
            // Al ACERCAR antes se vaciaba TODA la cache y se re-rasterizaba
            // (la rafaga de "pintar lo que va a mostrar"). Pero la resolucion ya
            // esta acotada por MAX_CACHE_DIM, asi que vaciar NO produce mas
            // nitidez: el refinado progresivo (refineLowQuality, abajo) sube los
            // bitmaps existentes a la misma resolucion topeada sin borrar nada.
            // Se conserva la cache vieja (algo borrosa un instante) y se refina
            // en el hilo de fondo: cero rafaga, la tinta nunca desaparece.
            cacheScale = target;
            invalidate();
        } else if (target < cacheScale - 0.05f) {
            cacheScale = target;
            invalidate();
        }
        // Prefetch + refinado en el hilo de fondo: los bloques visibles +
        // anillo de 1 se rasterizan a baja resolucion (llegan rapidisimos);
        // los que ya tienen cache de prefetch se refinan a la resolucion
        // actual. Ninguno pica el hilo UI.
        prefetchVisible();
        refineLowQuality();
        prefetchFar(); // anillo exterior a calidad minima: contexto instantaneo
    }

    // ---------------------------------------------------------------- formas

    private void beginShape(int pointerId, float sx, float sy) {
        int kind = config.getShape();
        if (kind >= PenConfig.SHAPE_POLYLINE) {
            shapePointerId = pointerId;
            addShapePoint(sx, sy);
            return;
        }
        float x = viewport.worldX(sx), y = viewport.worldY(sy);
        shaping = true;
        shapePointerId = pointerId;
        shapeX0 = shapeX1 = x;
        shapeY0 = shapeY1 = y;
        invalidate();
    }

    /** Agrega un punto al conector; tocar el ultimo punto lo cierra. */
    private void addShapePoint(float sx, float sy) {
        float x = viewport.worldX(sx), y = viewport.worldY(sy);
        float tol = 22f / viewport.scale;
        if (!shapePts.isEmpty()) {
            float[] last = shapePts.get(shapePts.size() - 1);
            float dx = x - last[0], dy = y - last[1];
            if (dx * dx + dy * dy < tol * tol) {
                finishPointShape();
                return;
            }
        }
        shapePts.add(new float[] { x, y });
        connectorPreviewDirty = true;
        shaping = true;
        invalidate();
    }

    private void updateShape(float sx, float sy) {
        if (config.getShape() >= PenConfig.SHAPE_POLYLINE) return; // solo toques
        shapeX1 = viewport.worldX(sx);
        shapeY1 = viewport.worldY(sy);
        invalidate();
    }

    private void cancelShape() {
        if (!shaping && shapePts.isEmpty()) return;
        shaping = false;
        shapePointerId = -1;
        shapePts.clear();
        connectorPreview = null;
        connectorPreviewDirty = false;
        invalidate();
    }

    /** Compromete la figura como una traza normal: lazo, mover, borrar,
     *  deshacer, texturas y PDF funcionan sin cambios. */
    private void endShape() {
        if (!shaping) return;
        // El lapiz ya no esta apoyado. Critico: los ids de puntero se
        // reutilizan (el dedo suele recibir el 0 que tenia el lapiz); si se
        // conserva, el dedo se confunde con el lapiz y su paneo se traga.
        shapePointerId = -1;
        if (config.getShape() >= PenConfig.SHAPE_POLYLINE) return; // espera mas puntos
        shaping = false;
        float dx = shapeX1 - shapeX0, dy = shapeY1 - shapeY0;
        if (dx * dx + dy * dy < 36f) { invalidate(); return; } // toque sin arrastre
        float[] pts = buildShapePoints(config.getShape(),
                shapeX0, shapeY0, shapeX1, shapeY1);
        commitShape(pts);
    }

    /** Cierra el conector de puntos y lo compromete. */
    private void finishPointShape() {
        shaping = false;
        shapePointerId = -1;
        connectorPreview = null;
        connectorPreviewDirty = false;
        if (shapePts.size() < 2) {
            shapePts.clear();
            invalidate();
            return;
        }
        float[] pts = buildConnectorPoints(config.getShape(), shapePts);
        shapePts.clear();
        commitShape(pts);
    }

    private void commitShape(float[] pts) {
        Stroke st = new Stroke(pts, config.getColor(),
                config.getEffectiveWidthPx(), config.getTexture());
        // La figura se pinta SOLO dentro de las caches ya existentes, igual
        // que un trazo translucido en vivo. Antes se invalidaban los bloques
        // que cruzaba y el siguiente cuadro re-rasterizaba TODA la escritura
        // de la pagina (miles de trazos con presion = miles de drawPath):
        // la app se quedaba congelada varios segundos al comprometer figuras.
        commitMode = 2;
        strokes.add(st);
        rasterizeIntoCaches(st);
        invalidate();
    }

    /** Une los puntos con el estilo pedido (rectas, curva suave u ondulada). */
    private static float[] buildConnectorPoints(int kind, ArrayList<float[]> ps) {
        if (kind == PenConfig.SHAPE_POLYLINE) {
            Flex f = new Flex();
            for (int i = 0; i + 1 < ps.size(); i++) {
                float[] a = ps.get(i), b = ps.get(i + 1);
                appendEdge(f, a[0], a[1], b[0], b[1]);
            }
            return f.trim();
        }
        // Catmull-Rom con extremos duplicados: pasa por todos los puntos.
        Flex f = new Flex();
        int n = ps.size();
        for (int i = 0; i + 1 < n; i++) {
            float[] p0 = ps.get(Math.max(0, i - 1));
            float[] p1 = ps.get(i);
            float[] p2 = ps.get(i + 1);
            float[] p3 = ps.get(Math.min(n - 1, i + 2));
            float dx = p2[0] - p1[0], dy = p2[1] - p1[1];
            int steps = Math.max(8, (int) (Math.sqrt(dx * dx + dy * dy) / 2.5f));
            for (int s = 0; s <= steps; s++) {
                float t = s / (float) steps;
                float t2 = t * t, t3 = t2 * t;
                float x = 0.5f * (2 * p1[0] + (-p0[0] + p2[0]) * t
                        + (2 * p0[0] - 5 * p1[0] + 4 * p2[0] - p3[0]) * t2
                        + (-p0[0] + 3 * p1[0] - 3 * p2[0] + p3[0]) * t3);
                float y = 0.5f * (2 * p1[1] + (-p0[1] + p2[1]) * t
                        + (2 * p0[1] - 5 * p1[1] + 4 * p2[1] - p3[1]) * t2
                        + (-p0[1] + 3 * p1[1] - 3 * p2[1] + p3[1]) * t3);
                f.add(x, y);
            }
        }
        return f.trim();
    }

    private static void appendEdge(Flex f, float xa, float ya, float xb, float yb) {
        float dx = xb - xa, dy = yb - ya;
        int n = Math.max(2, (int) (Math.sqrt(dx * dx + dy * dy) / 3f));
        for (int i = 0; i <= n; i++) {
            float t = i / (float) n;
            f.add(xa + dx * t, ya + dy * t);
        }
    }

    /** Puntos (x,y,presion=1) de la figura pedida. */
    private static float[] buildShapePoints(int kind, float x0, float y0,
                                            float x1, float y1) {
        Flex f = new Flex();
        if (kind == PenConfig.SHAPE_RECT) {
            float l = Math.min(x0, x1), r = Math.max(x0, x1);
            float t = Math.min(y0, y1), b = Math.max(y0, y1);
            appendEdge(f, l, t, r, t);
            appendEdge(f, r, t, r, b);
            appendEdge(f, r, b, l, b);
            appendEdge(f, l, b, l, t);
        } else if (kind == PenConfig.SHAPE_TRIANGLE) {
            float mx = (x0 + x1) * 0.5f;
            appendEdge(f, x0, y1, x1, y1);
            appendEdge(f, x1, y1, mx, y0);
            appendEdge(f, mx, y0, x0, y1);
        } else if (kind == PenConfig.SHAPE_ELLIPSE) {
            float cx = (x0 + x1) * 0.5f, cy = (y0 + y1) * 0.5f;
            float rx = Math.abs(x1 - x0) * 0.5f, ry = Math.abs(y1 - y0) * 0.5f;
            int n = 72;
            for (int i = 0; i <= n; i++) {
                double a = Math.PI * 2.0 * i / n;
                f.add(cx + rx * (float) Math.cos(a), cy + ry * (float) Math.sin(a));
            }
        } else { // linea
            appendEdge(f, x0, y0, x1, y1);
        }
        return f.trim();
    }

    /** Buffer float creciente para sintetizar figuras (una por gesto). */
    private static final class Flex {
        float[] data = new float[96];
        int n;
        void add(float x, float y) {
            if (n * 3 + 3 > data.length) {
                float[] bigger = new float[data.length * 2];
                System.arraycopy(data, 0, bigger, 0, n * 3);
                data = bigger;
            }
            data[n * 3] = x;
            data[n * 3 + 1] = y;
            data[n * 3 + 2] = 1f;
            n++;
        }
        float[] trim() {
            float[] e = new float[n * 3];
            System.arraycopy(data, 0, e, 0, n * 3);
            return e;
        }
    }

    private final Path shapePath = new Path();
    private final Paint shapePaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    private void drawShapePreview(Canvas canvas) {
        int kind = config.getShape();
        if (kind >= PenConfig.SHAPE_POLYLINE) {
            drawConnectorPreview(canvas, kind);
            return;
        }
        float[] pts = buildShapePoints(kind,
                shapeX0, shapeY0, shapeX1, shapeY1);
        shapePath.reset();
        shapePath.moveTo(pts[0], pts[1]);
        for (int i = 3; i + 1 < pts.length; i += 3) shapePath.lineTo(pts[i], pts[i + 1]);
        int tex = config.getTexture();
        shapePaint.setStyle(Paint.Style.STROKE);
        shapePaint.setColor(config.getColor());
        shapePaint.setAlpha(PenConfig.TEXTURE_ALPHA[tex]);
        shapePaint.setStrokeWidth(config.getEffectiveWidthPx());
        shapePaint.setStrokeCap(Paint.Cap.ROUND);
        shapePaint.setStrokeJoin(Paint.Join.ROUND);
        canvas.drawPath(shapePath, shapePaint);
    }

    private void drawConnectorPreview(Canvas canvas, int kind) {
        if (shapePts.isEmpty()) return;
        int tex = config.getTexture();
        // puntos colocados
        shapePaint.setStyle(Paint.Style.FILL);
        shapePaint.setColor(config.getColor());
        shapePaint.setAlpha(PenConfig.TEXTURE_ALPHA[tex]);
        float r = Math.max(3f / viewport.scale, config.getEffectiveWidthPx() * 0.55f);
        for (int i = 0; i < shapePts.size(); i++) {
            float[] p = shapePts.get(i);
            canvas.drawCircle(p[0], p[1], r, shapePaint);
        }
        // conexion (si hay al menos 2 puntos)
        if (shapePts.size() < 2) return;
        if (connectorPreview == null || connectorPreviewDirty
                || connectorPreviewKind != kind) {
            connectorPreview = buildConnectorPoints(kind, shapePts);
            connectorPreviewKind = kind;
            connectorPreviewDirty = false;
        }
        float[] pts = connectorPreview;
        shapePath.reset();
        shapePath.moveTo(pts[0], pts[1]);
        for (int i = 3; i + 1 < pts.length; i += 3) shapePath.lineTo(pts[i], pts[i + 1]);
        shapePaint.setStyle(Paint.Style.STROKE);
        shapePaint.setAlpha(PenConfig.TEXTURE_ALPHA[tex]);
        shapePaint.setStrokeWidth(config.getEffectiveWidthPx());
        shapePaint.setStrokeCap(Paint.Cap.ROUND);
        shapePaint.setStrokeJoin(Paint.Join.ROUND);
        canvas.drawPath(shapePath, shapePaint);
    }

    // ---------------------------------------------------------------- trazo de lapiz

    private void startStroke(int pointerId, float sx, float sy, float pressure, int toolType) {
        float x = viewport.worldX(sx);
        float y = viewport.worldY(sy);
        if (!isFree()) {
            float right = rightEdge();
            if (x < 0f || x > right || y < 0f) {
                drawing = false;
                drawPointerId = -1;
                return;
            }
        }
        drawing = true;
        drawPointerId = pointerId;
        // Un trazo anterior no puede dejar canvas abiertos: se cierran por si
        // una interrupcion (cancel, cambio de herramienta) los dejo vivos.
        if (overflowCanvas != null) {
            overflowCanvas.restore();
            overflowCanvas = null;
        }
        liveKeys.clear();
        erasing = config.getTool() == PenConfig.TOOL_ERASER
                || toolType == MotionEvent.TOOL_TYPE_ERASER;
        current.begin();
        current.add(x, y, pressure);
        if (erasing) {
            eraserPathCount = 0;
            addEraserPoint(x, y);
            cursorX = x;
            cursorY = y;
            invalidateScreenAroundCursor(sx, sy);
            return;
        }
        int tex = config.getTexture();
        float width = config.getEffectiveWidthPx();
        if (tex == PenConfig.TEX_PEN) {
            liveBx = cacheXAt(x);
            liveBy = isFree() ? cacheYAt(y) : Math.max(0, cacheYAt(y));
            Page livePage = ensureCache(liveBx, liveBy, true); // canvas limpio
            liveCanvas = livePage.c;
            liveKeys.add(cacheKey(liveBx, liveBy));
            liveCanvas.save();                    // par de endStroke/switch
            liveCanvas.scale(livePage.cs, livePage.cs);
            liveCanvas.translate(-liveBx * blockW * lodMul, -liveBy * blockH * lodMul);
            renderer.begin(config.getColor(), width);
            renderer.point(liveCanvas, x, y, pressure);
        } else {
            // translucida: capa en vivo opaca en coords de pantalla
            layered = true;
            ensureLayer();
            layerPaint.setAlpha(PenConfig.TEXTURE_ALPHA[tex]);
            renderer.begin(config.getColor() | 0xFF000000, width);
            renderer.point(layerCanvas, sx, sy, pressure);
        }
    }

    private void ensureLayer() {
        if (layerBmp == null || layerBmp.getWidth() != (int) viewW || layerBmp.getHeight() != (int) viewH) {
            layerBmp = Bitmap.createBitmap(Math.max(1, (int) viewW), Math.max(1, (int) viewH),
                    Bitmap.Config.ARGB_8888);
        }
        layerCanvas = new Canvas(layerBmp);
        layerBmp.eraseColor(0);
    }

    private void appendPoint(float sx, float sy, float pressure) {
        if (erasing) {
            float ex = viewport.worldX(sx);
            float ey = viewport.worldY(sy);
            addEraserPoint(ex, ey);
            invalidateScreenAroundCursor(sx, sy);
            cursorX = ex;
            cursorY = ey;
            return;
        }
        // (El auto-scroll con lapiz se quito a pedido: el lienzo solo se
        // mueve con los dedos.)
        float x = clampPageX(viewport.worldX(sx));
        float y = isFree() ? viewport.worldY(sy) : Math.max(0f, viewport.worldY(sy));
        current.add(x, y, pressure);
        if (liveCanvas != null) {
            // si el trazo cruza de bloque, cambiar de canvas al vuelo
            int nbx = cacheXAt(x);
            int nby = isFree() ? cacheYAt(y) : Math.max(0, cacheYAt(y));
            if (nbx != liveBx || nby != liveBy) {
                // Pinta el segmento en el bloque actual ANTES de cambiar.
                renderer.point(liveCanvas, x, y, pressure);
                unionDirtyWorld(renderer.lastSegmentBounds);
                // El bloque anterior pendiente (si lo hay) recibe este mismo
                // segmento: su arranque cae antes de la frontera y completa la
                // pizca que el segmento del cruce no alcanzo a cubrir.
                if (overflowCanvas != null) {
                    renderer.replayLastSegment(overflowCanvas);
                    overflowCanvas.restore();
                    overflowCanvas = null;
                }
                // El canvas actual NO se cierra: queda como overflow para el
                // siguiente punto, que rellenara hasta la frontera.
                Canvas prev = liveCanvas;
                int obx = liveBx, oby = liveBy;
                liveBx = nbx;
                liveBy = nby;
                Page livePage = ensureCache(nbx, nby, true); // canvas limpio
                liveCanvas = livePage.c;
                liveCanvas.save();
                liveCanvas.scale(livePage.cs, livePage.cs);
                liveCanvas.translate(-nbx * blockW * lodMul, -nby * blockH * lodMul);
                renderer.replayLastSegment(liveCanvas);
                // Un evento muy espaciado puede saltar varios bloques: los
                // intermedios tambien reciben el segmento.
                replayLiveSegmentBetween(renderer.lastSegmentBounds,
                        obx, oby, nbx, nby);
                overflowCanvas = prev;
                liveKeys.add(cacheKey(nbx, nby));
            } else {
                renderer.point(liveCanvas, x, y, pressure);
                if (overflowCanvas != null) {
                    // Segundo segmento tras la frontera: completa el bloque
                    // anterior hasta el borde y ya no hace falta mantenerlo.
                    renderer.replayLastSegment(overflowCanvas);
                    overflowCanvas.restore();
                    overflowCanvas = null;
                }
                unionDirtyWorld(renderer.lastSegmentBounds);
            }
            flushDirty();
        } else if (layerCanvas != null) {
            renderer.point(layerCanvas, sx, sy, pressure);
            unionDirtyScreen(renderer.lastSegmentBounds);
            flushDirty();
        }
    }

    /** Repinta el ultimo segmento en los bloques intermedios cuando un evento
     *  salta mas de un bloque (raro con lapiz, posible con muestras espaciadas). */
    private void replayLiveSegmentBetween(float[] b, int oldBx, int oldBy,
                                          int newBx, int newBy) {
        int fb = cacheXAt(b[0]), lb = cacheXAt(b[2]);
        int ft = cacheYAt(b[1]), lbt = cacheYAt(b[3]);
        if (!isFree()) {
            if (fb < 0) fb = 0;
            if (ft < 0) ft = 0;
        }
        for (int by = ft; by <= lbt; by++) {
            for (int bx = fb; bx <= lb; bx++) {
                if ((bx == oldBx && by == oldBy)
                        || (bx == newBx && by == newBy)) continue;
                Page pg = ensureCache(bx, by, true);
                if (pg == null || pg.c == null) continue;
                Canvas c = pg.c;
                c.save();
                c.scale(pg.cs, pg.cs);
                c.translate(-bx * blockW * lodMul, -by * blockH * lodMul);
                renderer.replayLastSegment(c);
                c.restore();
            }
        }
    }

    private void endStroke() {
        if (!drawing) return;
        drawing = false;
        drawPointerId = -1;

        if (erasing) {
            erasing = false;
            cursorX = cursorY = -1;
            liveKeys.clear();
            applyEraser();
            invalidate();
            return;
        }
        if (liveCanvas != null) {
            if (overflowCanvas != null) {
                // El ultimo punto cayo justo tras la frontera y no hubo un
                // segmento mas: el remate se pinta tambien en el bloque
                // anterior para cerrar el trazo hasta el borde.
                renderer.end(liveCanvas, overflowCanvas);
                overflowCanvas.restore();
                overflowCanvas = null;
            } else {
                renderer.end(liveCanvas);
            }
            liveCanvas.restore();
            liveCanvas = null;
            unionDirtyWorld(renderer.lastSegmentBounds);
            flushDirty();
        } else if (layerCanvas != null) {
            renderer.end(layerCanvas);
            layerCanvas = null;
            // el trazo se composiciona con alpha al reconstruir la cache
            layerBmp.eraseColor(0);
            layered = false;
        }
        Stroke st = new Stroke(current, config.getColor(),
                config.getEffectiveWidthPx(), config.getTexture());
        // commitMode ANTES del add: onInkChanged no limpiara ninguna cache.
        commitMode = st.texture == PenConfig.TEX_PEN ? 1 : 2;
        strokes.add(st);
        if (st.texture == PenConfig.TEX_PEN) {
            // La tinta se pinto en vivo; si algun bloque se desalojo durante
            // el trazo, se rehacen esas zonas (la traza ya esta en strokes).
            // Ademas se anulan los rasterizados en vuelo de esos bloques: su
            // snapshot es anterior a la traza y, al publicarse (replace), la
            // borraria de la cache al pisar la pagina con tinta en vivo.
            float pad = st.width * 2f + 4f;
            int fb = cacheXAt(st.minX - pad), lb = cacheXAt(st.maxX + pad);
            int ft = cacheYAt(st.minY - pad), lbt = cacheYAt(st.maxY + pad);
            if (!isFree()) {
                if (fb < 0) fb = 0;
                if (ft < 0) ft = 0;
            }
            for (int by = ft; by <= lbt; by++) {
                for (int bx = fb; bx <= lb; bx++) {
                    pendingJobs.remove(cacheKey(bx, by));
                }
            }
            if (!strokeBlocksIntact(st)) {
                invalidateCachesAround(st.minX - pad, st.minY - pad,
                        st.maxX + pad, st.maxY + pad);
            }
        } else {
            // translucidas: sumar solo a caches existentes (la traza ya esta
            // en strokes, asi que un bloque vacio se rehace con ella dentro).
            rasterizeIntoCaches(st);
        }
        liveKeys.clear();
    }

    /** True si todos los bloques que cruza la traza siguen en cache con tinta. */
    private boolean strokeBlocksIntact(Stroke st) {
        float pad = st.width * 2f + 4f;
        int fb = cacheXAt(st.minX - pad), lb = cacheXAt(st.maxX + pad);
        int ft = cacheYAt(st.minY - pad), lbt = cacheYAt(st.maxY + pad);
        if (!isFree()) {
            if (fb < 0) fb = 0;
            if (ft < 0) ft = 0;
        }
        for (int by = ft; by <= lbt; by++) {
            for (int bx = fb; bx <= lb; bx++) {
                Page pg = caches.get(cacheKey(bx, by));
                if (pg == null || pg.bmp == null) return false;
            }
        }
        return true;
    }

    /** Pinta un trazo nuevo solo en las caches ya existentes (sin reconstruir). */
    private void rasterizeIntoCaches(Stroke st) {
        if (blockH <= 0f) return;
        float pad = st.width * 2f + 4f;
        int fb = cacheXAt(st.minX - pad);
        int lb = cacheXAt(st.maxX + pad);
        int ft = cacheYAt(st.minY - pad);
        int lbt = cacheYAt(st.maxY + pad);
        if (!isFree()) {
            if (fb < 0) fb = 0;
            if (ft < 0) ft = 0;
        }
        for (int by = ft; by <= lbt; by++) {
            for (int bx = fb; bx <= lb; bx++) {
                int key = cacheKey(bx, by);
                Page pg = caches.get(key);
                if (pg != null && pg.c != null) {
                    pg.c.save();
                    pg.c.scale(pg.cs, pg.cs);
                    pg.c.translate(-bx * blockW * lodMul, -by * blockH * lodMul);
                    cacheRenderer.renderStroke(pg.c, st);
                    pg.c.restore();
                } else if (pg != null) {
                    // Bloque cacheado como vacio: se descarta. Al volver a
                    // rasterizarse incluira la traza (ya esta en strokes).
                    pendingJobs.remove(key); // trabajo en vuelo: snapshot viejo
                    caches.delete(key);
                } else {
                    // Bloque inexistente: no se reconstruye aqui (re-rasterizaria
                    // toda su escritura en pleno commit). onDraw lo hara, y la
                    // traza ya forma parte de strokes. Si habia un rasterizado
                    // en vuelo, su snapshot es anterior a la traza: se anula
                    // para que el proxima frame lo reencola con ella dentro.
                    pendingJobs.remove(key);
                }
            }
        }
    }

    // ---------------------------------------------------------------- borrador

    private void addEraserPoint(float x, float y) {
        if (eraserPathCount < eraserPath.length / 2) {
            eraserPath[eraserPathCount * 2] = x;
            eraserPath[eraserPathCount * 2 + 1] = y;
            eraserPathCount++;
        }
    }

    private void applyEraser() {
        if (eraserPathCount == 0) return;
        updateEraserRadiusWorld();
        List<Stroke> currentList = strokes.asUnmodifiableList();
        List<Stroke> erased = Eraser.erase(currentList, eraserPath, eraserPathCount, eraseRadiusWorld);
        if (erased != currentList) {
            strokes.replaceAll(erased); // onInkChanged -> invalida solo lo borrado
        }
        eraserPathCount = 0;
    }

    /** Radio del borrador en mundo: tamano elegido por el usuario o automatico. */
    private void updateEraserRadiusWorld() {
        if (config == null) return;
        float configured = config.getEraserRadiusPx();
        if (configured > 0f) {
            eraseRadiusWorld = configured / Math.max(0.01f, viewport.scale);
        } else {
            eraseRadiusWorld = Math.max(config.getEffectiveWidthPx() * 3f / viewport.scale,
                    28f / viewport.scale);
        }
    }

    private void invalidateScreenAroundCursor(float sx, float sy) {
        float r = eraseRadiusWorld * viewport.scale + 4f;
        invalidate((int) (sx - r), (int) (sy - r), (int) (sx + r), (int) (sy + r));
    }

    // ---------------------------------------------------------------- imagenes, texto y seleccion

    /** Inserta una imagen ya importada, centrada en la vista actual. */
    public void addImage(String file, float srcW, float srcH) {
        if (viewW <= 0 || srcW <= 0 || srcH <= 0) return;
        float maxW = Math.max(64f, getCanvasPageWidth() * 0.62f);
        float k = Math.min(1f, maxW / srcW);
        float dw = Math.max(1f, srcW * k);
        float dh = Math.max(1f, srcH * k);
        float cx = viewport.worldX(viewW * 0.5f);
        float cy = viewport.worldY(viewH * 0.5f);
        float x = cx - dw * 0.5f;
        float y = cy - dh * 0.5f;
        if (!isFree()) {
            float right = rightEdge();
            if (x < 0f) x = 0f;
            if (x + dw > right) x = Math.max(0f, right - dw);
            y = Math.max(0f, y);
        }
        List<PageImage> next = new ArrayList<>(images);
        next.add(new PageImage(Ids.next(), file, x, y, dw, dh));
        commitContentChange(new ArrayList<>(strokes.asUnmodifiableList()), next,
                new ArrayList<>(texts));
    }

    /** Inserta texto real en la posicion tocada con el lapiz. */
    public void addTextAt(String text, float wx, float wy, float size,
                          int color, int font, int style) {
        if (text == null || text.trim().length() == 0 || viewW <= 0) return;
        float width = Math.min(getCanvasPageWidth() - 32f, Math.max(140f, viewW * 0.55f));
        float x = wx;
        float y = wy;
        if (!isFree()) {
            float right = rightEdge();
            if (x + width > right) x = Math.max(0f, right - width - 8f);
            if (x < 8f) x = 8f;
            y = Math.max(0f, wy);
        }
        List<TextItem> next = new ArrayList<>(texts);
        next.add(new TextItem(Ids.next(), text, x, y, width, size, color, font, style));
        commitContentChange(new ArrayList<>(strokes.asUnmodifiableList()),
                new ArrayList<>(images), next);
    }

    /** Reemplaza un texto editado conservando su identidad. */
    public void updateTextItem(TextItem updated) {
        if (updated == null) return;
        List<TextItem> next = new ArrayList<>(texts);
        for (int i = 0; i < next.size(); i++) {
            if (next.get(i).id == updated.id) {
                next.set(i, updated);
                break;
            }
        }
        commitContentChange(new ArrayList<>(strokes.asUnmodifiableList()),
                new ArrayList<>(images), next);
    }

    public boolean hasSelection() { return hasSelection; }

    /** Texto unico seleccionado (para editar contenido), o null. */
    public TextItem getSelectedTextItem() {
        if (!hasSelection || selTexts.size() != 1
                || !selStrokes.isEmpty() || !selImages.isEmpty()) return null;
        long id = selTexts.iterator().next();
        for (int i = 0; i < texts.size(); i++) {
            if (texts.get(i).id == id) return texts.get(i);
        }
        return null;
    }

    /** Texto que contiene el punto de mundo, para editar tocando directamente. */
    public TextItem textAt(float wx, float wy) {
        for (int i = texts.size() - 1; i >= 0; i--) {
            TextItem t = texts.get(i);
            if (wx < t.x || wx > t.x + t.width || wy < t.y) continue;
            if (wy <= t.y + layoutFor(t).getHeight()) return t;
        }
        return null;
    }

    public void clearSelection() {
        if (!hasSelection && !lassoing && !movingSelection && !resizing) return;
        lassoing = false;
        lassoPointerId = -1;
        movingSelection = false;
        movePointerId = -1;
        moveDx = moveDy = 0;
        resizing = false;
        resizePointerId = -1;
        resKx = resKy = 1f;
        lassoCount = 0;
        lassoPath.reset();
        clearSelectionInternal();
        invalidate();
    }

    public void deleteSelection() {
        if (!hasSelection) return;
        if (selPlot >= 0 && selPlot < plots.size()) {
            // el lazo selecciono una gráfica: se borra completa
            int pi = selPlot;
            plots.remove(pi);
            selPlot = -1;
            clearSelectionInternal();
            invalidate();
            if (callback != null) callback.onFuncPlotRemoved(pi);
            return;
        }
        List<Stroke> ns = new ArrayList<>(strokes.asUnmodifiableList());
        List<Integer> idx = new ArrayList<>(selStrokes);
        java.util.Collections.sort(idx);
        for (int i = idx.size() - 1; i >= 0; i--) {
            int at = idx.get(i);
            if (at >= 0 && at < ns.size()) ns.remove(at);
        }
        List<PageImage> ni = new ArrayList<>();
        for (int i = 0; i < images.size(); i++) {
            PageImage im = images.get(i);
            if (!selImages.contains(im.id)) ni.add(im);
        }
        List<TextItem> nt = new ArrayList<>();
        for (int i = 0; i < texts.size(); i++) {
            TextItem t = texts.get(i);
            if (!selTexts.contains(t.id)) nt.add(t);
        }
        commitContentChange(ns, ni, nt);
    }

    public void duplicateSelection() {
        if (!hasSelection) return;
        // Si el lazo seleciono una gráfica: se duplica (la Activity la copia en
        // note.plots con un desplazamiento). Igual que deleteSelection: la
        // gráfica tiene prioridad sobre el resto del contenido selecionado.
        if (selPlot >= 0 && selPlot < plots.size()) {
            int pi = selPlot;
            selPlot = -1;
            clearSelectionInternal();
            invalidate();
            if (callback != null) callback.onFuncPlotDuplicated(pi);
            return;
        }
        float dx = 34f, dy = 34f;
        List<Stroke> ns = new ArrayList<>(strokes.asUnmodifiableList());
        ArrayList<Integer> copyStrokes = new ArrayList<>();
        for (int i = 0; i < selStrokes.size(); i++) {
            int at = selStrokes.get(i);
            if (at >= 0 && at < strokes.size()) {
                copyStrokes.add(ns.size());
                ns.add(strokes.get(at).translated(dx, dy));
            }
        }
        List<PageImage> ni = new ArrayList<>(images);
        Set<Long> copyImages = new HashSet<>();
        for (int i = 0; i < images.size(); i++) {
            PageImage im = images.get(i);
            if (selImages.contains(im.id)) {
                PageImage cp = new PageImage(Ids.next(), im.file,
                        im.x + dx, im.y + dy, im.w, im.h);
                ni.add(cp);
                copyImages.add(cp.id);
            }
        }
        List<TextItem> nt = new ArrayList<>(texts);
        Set<Long> copyTexts = new HashSet<>();
        for (int i = 0; i < texts.size(); i++) {
            TextItem t = texts.get(i);
            if (selTexts.contains(t.id)) {
                TextItem cp = t.withId(Ids.next(), dx, dy);
                nt.add(cp);
                copyTexts.add(cp.id);
            }
        }
        // solo hay gráfica seleccionada: no hay tinta que copiar (y no se
        // debe dejar una operación vacía en el historial)
        if (copyStrokes.isEmpty() && copyImages.isEmpty() && copyTexts.isEmpty()) return;

        commitContentChange(ns, ni, nt);

        // la copia queda seleccionada, lista para moverla con el dedo
        selStrokes.clear();
        selImages.clear();
        selTexts.clear();
        selStrokes.addAll(copyStrokes);
        selImages.addAll(copyImages);
        selTexts.addAll(copyTexts);
        selPlot = -1;
        hasSelection = true;
        recomputeSelectionBounds();
        notifySelectionState();
        invalidate();
    }

    private void commitContentChange(List<Stroke> ns, List<PageImage> ni,
                                     List<TextItem> nt) {
        final List<Stroke> beforeS = new ArrayList<>(strokes.asUnmodifiableList());
        final List<PageImage> beforeI = new ArrayList<>(images);
        final List<TextItem> beforeT = new ArrayList<>(texts);
        final List<Stroke> afterS = new ArrayList<>(ns);
        final List<PageImage> afterI = new ArrayList<>(ni);
        final List<TextItem> afterT = new ArrayList<>(nt);
        strokes.executeExternal(new EditOp() {
            @Override public void redo() {
                strokes.setAllInternal(afterS);
                images.clear();
                images.addAll(afterI);
                texts.clear();
                texts.addAll(afterT);
            }
            @Override public void undo() {
                strokes.setAllInternal(beforeS);
                images.clear();
                images.addAll(beforeI);
                texts.clear();
                texts.addAll(beforeT);
            }
        });
    }

    private void clearSelectionInternal() {
        boolean had = hasSelection;
        selStrokes.clear();
        selImages.clear();
        selTexts.clear();
        selPlot = -1;
        hasSelection = false;
        plotEditBefore = -1;
        planeEditBefore = null;
        rangeEditBefore = null;
        if (had) notifySelectionState();
    }

    private void notifySelectionState() {
        if (callback == null) return;
        boolean editable = getSelectedTextItem() != null;
        callback.onSelectionChanged(hasSelection, editable);
    }

    private void handleTextTap(float sx, float sy) {
        if (callback == null) return;
        float x = viewport.worldX(sx);
        float y = viewport.worldY(sy);
        if (!isFree()) {
            float right = rightEdge();
            if (x < 0f || x > right || y < 0f) return;
        }
        callback.onTextTapped(x, y);
    }

    // ---- lazo

    private void startLasso(int id, float wx, float wy) {
        clearSelectionInternal();
        lassoing = true;
        lassoPointerId = id;
        lassoCount = 0;
        lassoPath.reset();
        addLassoPoint(wx, wy);
        lassoPath.moveTo(wx, wy);
        invalidate();
    }

    private void appendLasso(float sx, float sy) {
        float wx = viewport.worldX(sx);
        float wy = viewport.worldY(sy);
        if (lassoCount > 0) {
            float lx = lassoPts[(lassoCount - 1) * 2];
            float ly = lassoPts[(lassoCount - 1) * 2 + 1];
            float dx = (wx - lx) * viewport.scale;
            float dy = (wy - ly) * viewport.scale;
            if (dx * dx + dy * dy < 6f) return;
        }
        addLassoPoint(wx, wy);
        lassoPath.lineTo(wx, wy);
        invalidate();
    }

    private void addLassoPoint(float x, float y) {
        if ((lassoCount + 1) * 2 > lassoPts.length) {
            float[] bigger = new float[lassoPts.length * 2];
            System.arraycopy(lassoPts, 0, bigger, 0, lassoCount * 2);
            lassoPts = bigger;
        }
        lassoPts[lassoCount * 2] = x;
        lassoPts[lassoCount * 2 + 1] = y;
        lassoCount++;
    }

    private void finishLasso() {
        lassoing = false;
        lassoPointerId = -1;
        float minArea = (12f / Math.max(0.01f, viewport.scale));
        minArea *= minArea;
        if (lassoCount >= 3 && Math.abs(polygonArea()) > minArea) {
            selectInLasso();
        } else {
            clearSelectionInternal();
        }
        lassoCount = 0;
        lassoPath.reset();
        invalidate();
    }

    private void cancelSelectionGesture() {
        lassoing = false;
        lassoPointerId = -1;
        movingSelection = false;
        movePointerId = -1;
        moveDx = moveDy = 0;
        resizing = false;
        resizePointerId = -1;
        resKx = resKy = 1f;
        lassoCount = 0;
        lassoPath.reset();
        invalidate();
    }

    private float polygonArea() {
        double area = 0;
        for (int i = 0; i < lassoCount; i++) {
            int j = (i + lassoCount - 1) % lassoCount;
            area += lassoPts[j * 2] * lassoPts[i * 2 + 1]
                    - lassoPts[i * 2] * lassoPts[j * 2 + 1];
        }
        return (float) (area * 0.5);
    }

    private void selectInLasso() {
        float lx0 = Float.MAX_VALUE, ly0 = Float.MAX_VALUE;
        float lx1 = -Float.MAX_VALUE, ly1 = -Float.MAX_VALUE;
        for (int i = 0; i < lassoCount; i++) {
            float x = lassoPts[i * 2], y = lassoPts[i * 2 + 1];
            if (x < lx0) lx0 = x;
            if (y < ly0) ly0 = y;
            if (x > lx1) lx1 = x;
            if (y > ly1) ly1 = y;
        }

        for (int i = 0; i < strokes.size(); i++) {
            Stroke st = strokes.get(i);
            float pad = st.width + 2f;
            if (st.maxX + pad < lx0 || st.minX - pad > lx1
                    || st.maxY + pad < ly0 || st.minY - pad > ly1) continue;
            if (strokeInLasso(st)) selStrokes.add(i);
        }
        for (int i = 0; i < images.size(); i++) {
            PageImage im = images.get(i);
            if (rectInLasso(im.x, im.y, im.x + im.w, im.y + im.h)) selImages.add(im.id);
        }
        for (int i = 0; i < texts.size(); i++) {
            TextItem t = texts.get(i);
            float h = layoutFor(t).getHeight();
            if (rectInLasso(t.x, t.y, t.x + t.width, t.y + h)) selTexts.add(t.id);
        }
        for (int gi = 0; gi < plots.size(); gi++) {
            float[] gp = plots.get(gi).plane;
            if (rectInLasso(gp[0], gp[2], gp[1], gp[3])) selPlot = gi;
        }

        if (selStrokes.isEmpty() && selImages.isEmpty() && selTexts.isEmpty()
                && selPlot < 0) {
            clearSelectionInternal();
            return;
        }
        hasSelection = true;
        recomputeSelectionBounds();
        notifySelectionState();
    }

    private boolean strokeInLasso(Stroke st) {
        for (int p = 0; p < st.pointCount(); p++) {
            if (pointInLasso(st.x(p), st.y(p))) return true;
        }
        return false;
    }

    private boolean rectInLasso(float x0, float y0, float x1, float y1) {
        float cx = (x0 + x1) * 0.5f, cy = (y0 + y1) * 0.5f;
        return pointInLasso(cx, cy)
                || pointInLasso(x0, y0) || pointInLasso(x1, y0)
                || pointInLasso(x0, y1) || pointInLasso(x1, y1);
    }

    private boolean pointInLasso(float x, float y) {
        boolean inside = false;
        for (int i = 0, j = lassoCount - 1; i < lassoCount; j = i++) {
            float xi = lassoPts[i * 2], yi = lassoPts[i * 2 + 1];
            float xj = lassoPts[j * 2], yj = lassoPts[j * 2 + 1];
            if (((yi > y) != (yj > y))
                    && (x < (xj - xi) * (y - yi) / (yj - yi) + xi)) {
                inside = !inside;
            }
        }
        return inside;
    }

    private boolean recomputeSelectionBounds() {
        float l = Float.MAX_VALUE, t = Float.MAX_VALUE;
        float r = -Float.MAX_VALUE, b = -Float.MAX_VALUE;
        for (int i = 0; i < selStrokes.size(); i++) {
            int idx = selStrokes.get(i);
            if (idx < 0 || idx >= strokes.size()) continue;
            Stroke st = strokes.get(idx);
            float pad = st.width * 0.8f + 3f;
            l = Math.min(l, st.minX - pad);
            t = Math.min(t, st.minY - pad);
            r = Math.max(r, st.maxX + pad);
            b = Math.max(b, st.maxY + pad);
        }
        for (int i = 0; i < images.size(); i++) {
            PageImage im = images.get(i);
            if (!selImages.contains(im.id)) continue;
            l = Math.min(l, im.x);
            t = Math.min(t, im.y);
            r = Math.max(r, im.x + im.w);
            b = Math.max(b, im.y + im.h);
        }
        for (int i = 0; i < texts.size(); i++) {
            TextItem tx = texts.get(i);
            if (!selTexts.contains(tx.id)) continue;
            l = Math.min(l, tx.x);
            t = Math.min(t, tx.y);
            r = Math.max(r, tx.x + tx.width);
            b = Math.max(b, tx.y + layoutFor(tx).getHeight());
        }
        if (selPlot >= 0 && selPlot < plots.size()) {
            float[] gp = plots.get(selPlot).plane;
            l = Math.min(l, gp[0]);
            t = Math.min(t, gp[2]);
            r = Math.max(r, gp[1]);
            b = Math.max(b, gp[3]);
        }
        if (l == Float.MAX_VALUE) {
            hasSelection = false;
            return false;
        }
        selL = l;
        selT = t;
        selR = r;
        selB = b;
        hasSelection = true;
        return true;
    }

    // ---- mover la seleccion

    private boolean insideSelection(float wx, float wy) {
        if (!hasSelection) return false;
        float p = 12f / Math.max(0.01f, viewport.scale);
        return wx >= selL - p && wx <= selR + p
                && wy >= selT - p && wy <= selB + p;
    }

    private void startSelectionMove(int id, float wx, float wy) {
        capturePlaneEdit();
        movingSelection = true;
        movePointerId = id;
        moveStartX = wx;
        moveStartY = wy;
        moveDx = moveDy = 0;
        invalidate();
    }

    private void updateSelectionMove(float wx, float wy) {
        moveDx = wx - moveStartX;
        moveDy = wy - moveStartY;
        if (!isFree()) {
            float w = selR - selL;
            float right = rightEdge();
            if (w <= right) {
                if (selL + moveDx < 0f) moveDx = -selL;
                if (selR + moveDx > right) moveDx = right - selR;
            }
            if (selT + moveDy < 0f) moveDy = -selT;
        }
        invalidate();
    }

    private void finishSelectionMove() {
        if (!movingSelection) return;
        movingSelection = false;
        movePointerId = -1;
        float dx = moveDx, dy = moveDy;
        moveDx = moveDy = 0;
        if (Math.abs(dx) < 0.01f && Math.abs(dy) < 0.01f) {
            invalidate();
            return;
        }
        List<Integer> keepStrokes = new ArrayList<>(selStrokes);
        Set<Long> keepImages = new HashSet<>(selImages);
        Set<Long> keepTexts = new HashSet<>(selTexts);

        List<Stroke> ns = new ArrayList<>(strokes.asUnmodifiableList());
        for (int i = 0; i < selStrokes.size(); i++) {
            int idx = selStrokes.get(i);
            if (idx >= 0 && idx < ns.size()) ns.set(idx, ns.get(idx).translated(dx, dy));
        }
        List<PageImage> ni = new ArrayList<>(images);
        for (int i = 0; i < ni.size(); i++) {
            PageImage im = ni.get(i);
            if (selImages.contains(im.id)) ni.set(i, im.moved(dx, dy));
        }
        List<TextItem> nt = new ArrayList<>(texts);
        for (int i = 0; i < nt.size(); i++) {
            TextItem tx = nt.get(i);
            if (selTexts.contains(tx.id)) nt.set(i, tx.moved(dx, dy));
        }
        boolean any = !selStrokes.isEmpty() || !selImages.isEmpty()
                || !selTexts.isEmpty();
        if (any) commitContentChange(ns, ni, nt);
        if (selPlot >= 0 && selPlot < plots.size()) {
            float[] gp = plots.get(selPlot).plane;
            gp[0] += dx; gp[1] += dx;
            gp[2] += dy; gp[3] += dy;
            recomputeFunctions();
            commitPlaneEdit();
            if (callback != null) callback.onInkChanged();
        }

        selStrokes.addAll(keepStrokes);
        selImages.addAll(keepImages);
        selTexts.addAll(keepTexts);
        if (recomputeSelectionBounds()) notifySelectionState();
        invalidate();
    }

    // ---- redimensionar la seleccion (esquinas, con dedo o lapiz)

    /** Esquina tocada (0=TL 1=TR 2=BL 3=BR) o -1. Radio generoso. */
    private int hitCorner(float wx, float wy) {
        if (!hasSelection) return -1;
        float r = 30f * density / viewport.scale;
        if (wx >= selL - r && wx <= selL + r && wy >= selT - r && wy <= selT + r) return 0;
        if (wx >= selR - r && wx <= selR + r && wy >= selT - r && wy <= selT + r) return 1;
        if (wx >= selL - r && wx <= selL + r && wy >= selB - r && wy <= selB + r) return 2;
        if (wx >= selR - r && wx <= selR + r && wy >= selB - r && wy <= selB + r) return 3;
        return -1;
    }

    private void startSelectionResize(int id, int corner) {
        capturePlaneEdit();
        resizing = true;
        resizePointerId = id;
        resCorner = corner;
        boolean left = corner == 0 || corner == 2;
        boolean top = corner == 0 || corner == 1;
        resAnchorX = left ? selR : selL;
        resAnchorY = top ? selB : selT;
        resBaseW = Math.abs(selR - selL);
        resBaseH = Math.abs(selB - selT);
        resKx = resKy = 1f;
        invalidate();
    }

    private void updateSelectionResize(float wx, float wy) {
        boolean left = resCorner == 0 || resCorner == 2;
        boolean top = resCorner == 0 || resCorner == 1;
        if (resBaseW > 2f) {
            resKx = left ? (resAnchorX - wx) / resBaseW
                         : (wx - resAnchorX) / resBaseW;
        }
        if (resBaseH > 2f) {
            resKy = top ? (resAnchorY - wy) / resBaseH
                        : (wy - resAnchorY) / resBaseH;
        }
        resKx = Math.min(8f, Math.max(0.08f, resKx));
        resKy = Math.min(8f, Math.max(0.08f, resKy));
        invalidate();
    }

    private void finishSelectionResize() {
        if (!resizing) return;
        resizing = false;
        resizePointerId = -1;
        float kx = resKx, ky = resKy;
        resKx = resKy = 1f;
        if (Math.abs(kx - 1f) < 0.01f && Math.abs(ky - 1f) < 0.01f) {
            invalidate();
            return;
        }
        final float ax = resAnchorX, ay = resAnchorY;
        List<Integer> keepStrokes = new ArrayList<>(selStrokes);
        Set<Long> keepImages = new HashSet<>(selImages);
        Set<Long> keepTexts = new HashSet<>(selTexts);

        List<Stroke> ns = new ArrayList<>(strokes.asUnmodifiableList());
        for (int i = 0; i < selStrokes.size(); i++) {
            int idx = selStrokes.get(i);
            if (idx >= 0 && idx < ns.size()) {
                ns.set(idx, ns.get(idx).scaled(ax, ay, kx, ky));
            }
        }
        List<PageImage> ni = new ArrayList<>(images);
        for (int i = 0; i < ni.size(); i++) {
            PageImage im = ni.get(i);
            if (selImages.contains(im.id)) ni.set(i, im.scaled(ax, ay, kx, ky));
        }
        List<TextItem> nt = new ArrayList<>(texts);
        for (int i = 0; i < nt.size(); i++) {
            TextItem tx = nt.get(i);
            if (selTexts.contains(tx.id)) nt.set(i, tx.scaled(ax, ay, kx, ky));
        }
        boolean any = !selStrokes.isEmpty() || !selImages.isEmpty()
                || !selTexts.isEmpty();
        if (any) commitContentChange(ns, ni, nt);
        if (selPlot >= 0 && selPlot < plots.size()) {
            float[] gp = plots.get(selPlot).plane;
            gp[0] = ax + (gp[0] - ax) * kx;
            gp[1] = ax + (gp[1] - ax) * kx;
            gp[2] = ay + (gp[2] - ay) * ky;
            gp[3] = ay + (gp[3] - ay) * ky;
            recomputeFunctions();
            commitPlaneEdit();
            if (callback != null) callback.onInkChanged();
        }

        selStrokes.addAll(keepStrokes);
        selImages.addAll(keepImages);
        selTexts.addAll(keepTexts);
        if (recomputeSelectionBounds()) notifySelectionState();
        invalidate();
    }

    // ---------------------------------------------------------------- PenConfig.Listener

    @Override
    public void onConfigChanged() {
        // Si se sale del modo Formas con puntos pendientes, se descartan.
        if (config != null && config.getTool() != PenConfig.TOOL_SHAPE
                && (!shapePts.isEmpty() || shaping)) {
            cancelShape();
        }
        if (config != null && config.getTool() != PenConfig.TOOL_LASSO && hasSelection) {
            clearSelection();
        }
        updateEraserRadiusWorld();
        invalidate();
    }

    // ---------------------------------------------------------------- StrokeList.Listener

    @Override
    public void onInkChanged() {
        gridDirty = true; // la proxima reconstruccion de cache usa el indice nuevo
        if (hasSelection) {
            clearSelectionInternal();
            invalidate();
        }
        // Si el trazo nuevo ya quedo rasterizado (en vivo o incremental), no
        // se reconstruye ninguna cache: escribir no se vuelve mas lento.
        if (commitMode == 0) {
            // Cambio estructural (borrador, deshacer, mover...): descartar solo
            // los bloques afectados, no todo. Imagenes y texto se dibujan
            // directo, asi que si solo cambio eso no hay caches que tocar.
            float[] b = strokes.lastChangedBounds();
            if (b != null) invalidateCachesAround(b[0], b[1], b[2], b[3]);
        }
        commitMode = 0;
        invalidate();
        if (callback != null) callback.onInkChanged();
    }

    // ---------------------------------------------------------------- dirty rect

    private void unionDirtyWorld(float[] b) {
        float l = b[0] * viewport.scale + viewport.tx;
        float t = b[1] * viewport.scale + viewport.ty;
        float r = b[2] * viewport.scale + viewport.tx;
        float bo = b[3] * viewport.scale + viewport.ty;
        unionDirtyScreenRaw(l, t, r, bo);
    }

    private void unionDirtyScreen(float[] b) {
        unionDirtyScreenRaw(b[0], b[1], b[2], b[3]);
    }

    private void unionDirtyScreenRaw(float l, float t, float r, float bo) {
        if (!dirtyValid) {
            dirtyL = l; dirtyT = t; dirtyR = r; dirtyB = bo;
            dirtyValid = true;
        } else {
            if (l < dirtyL) dirtyL = l;
            if (t < dirtyT) dirtyT = t;
            if (r > dirtyR) dirtyR = r;
            if (bo > dirtyB) dirtyB = bo;
        }
    }

    private void flushDirty() {
        if (!dirtyValid) return;
        invalidate((int) Math.floor(dirtyL), (int) Math.floor(dirtyT),
                (int) Math.ceil(dirtyR), (int) Math.ceil(dirtyB));
        dirtyValid = false;
    }
}