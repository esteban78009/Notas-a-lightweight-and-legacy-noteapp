package com.lyaomisu.notas;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.content.pm.ActivityInfo;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.drawable.ColorDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.PopupWindow;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import com.lyaomisu.notas.calc.FunctionParser;
import com.lyaomisu.notas.calc.Inequality;
import com.lyaomisu.notas.calc.MathInput;
import com.lyaomisu.notas.config.PenConfig;
import com.lyaomisu.notas.data.FuncPlot;
import com.lyaomisu.notas.data.FunctionItem;
import com.lyaomisu.notas.data.ImageImporter;
import com.lyaomisu.notas.data.Note;
import com.lyaomisu.notas.data.Notebook;
import com.lyaomisu.notas.data.PageImage;
import com.lyaomisu.notas.data.TextItem;
import com.lyaomisu.notas.export.PdfExporter;
import com.lyaomisu.notas.export.XojExporter;
import com.lyaomisu.notas.ink.EditOp;
import com.lyaomisu.notas.ink.InkView;
import com.lyaomisu.notas.ink.PaperRenderer;
import com.lyaomisu.notas.prefs.AppSettings;
import com.lyaomisu.notas.prefs.LocaleHelper;
import com.lyaomisu.notas.ui.MathKeyboard;
import com.lyaomisu.notas.ui.ToolbarController;
import com.lyaomisu.notas.ui.UiKit;

import java.util.ArrayList;
import java.util.List;

/**
 * Composition root. Conecta lienzo, barra flotante, notas, ajustes y
 * exportacion. La UI usa el sistema visual "Tinta" (UiKit).
 */
public class InkNoteActivity extends Activity
        implements InkView.Callback, ToolbarController.Actions {

    private PenConfig config;
    private Notebook notebook;
    private Note note;
    private ToolbarController toolbar;
    private InkView inkView;
    private boolean dark;

    private View root;
    private View topBar;
    private TextView noteTitle;
    private TextView pageChip;
    private ImageButton btnMore;
    private PopupWindow overflowPopup;
    private AlertDialog notesDialog;
    private AlertDialog settingsDialog;
    private AlertDialog newNoteDialog;
    private AlertDialog funcsDialog;
    private LinearLayout selectionBar;
    private ImageButton selEdit;

    private static final int REQ_IMAGE = 4101;
    private static final int REQ_BACKUP = 4102;
    private static final int REQ_RESTORE = 4103;

    /** Alternativa a Consumer (API 24+) para seguir soportando Android 6. */
    private interface Toggle { void onChanged(boolean value); }
    /** Alternativa a IntConsumer para elegir una opcion. */
    private interface Choice { void onChosen(int value); }

    private final Handler saveHandler = new Handler(Looper.getMainLooper());
    /** Planos y rangos en vigor en el lienzo (la reparacion de franja los
     *  cambia dentro de InkView): se vuelcan a la nota al guardar. */
    private void syncPlotsToNote() {
        if (note == null) return;
        java.util.List<FuncPlot> live = inkView.getPlots();
        if (live.size() != note.plots.size()) return; // lo estructural va por callbacks
        for (int i = 0; i < live.size(); i++) {
            FuncPlot a = live.get(i), b = note.plots.get(i);
            System.arraycopy(a.plane, 0, b.plane, 0, 4);
            System.arraycopy(a.range, 0, b.range, 0, 4);
            b.rangeSet = a.rangeSet;
        }
    }

    private final Runnable saveTask = new Runnable() {
        @Override public void run() {
            syncPlotsToNote();
            notebook.saveCurrentAsync(InkNoteActivity.this);
        }
    };

    /** Aplica el idioma elegido (sistema / espanol / ingles) antes de crear
     *  la vista: cada recreate() vuelve a envolver con el idioma vigente.
     *  L10n se re-inicializa con el contexto envuelto para que los errores
     *  del parser (codigo sin Context) tambien sigan el idioma elegido. */
    @Override
    protected void attachBaseContext(Context newBase) {
        Context wrapped = LocaleHelper.wrap(newBase);
        L10n.init(wrapped);
        super.attachBaseContext(wrapped);
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        dark = AppSettings.get(this).isDark();
        setTheme(dark ? R.style.Theme_Notas_Dark : R.style.Theme_Notas);
        super.onCreate(savedInstanceState);
        applyOrientationPref();
        setContentView(R.layout.activity_main);

        // Pantalla completa real: todo el espacio es papel.
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        getWindow().setNavigationBarColor(UiKit.paper(dark));
        UiKit.immersive(getWindow());

        float density = getResources().getDisplayMetrics().density;
        int paper = UiKit.paper(dark);
        int on = UiKit.onSurface(dark);
        int soft = UiKit.soft(dark);

        root = findViewById(R.id.rootContainer);
        root.setBackgroundColor(paper);

        config = new PenConfig();
        config.setBaseWidthPx(4f * density);
        config.setAllowFingerDraw(!AppSettings.get(this).isPalmRejection());
        config.setEraserRadiusPx(AppSettings.get(this).eraserRadiusDp() * density);
        if (dark && config.getColor() == PenConfig.PALETTE[0]) {
            config.setColor(PenConfig.PALETTE[1]); // blanco sobre papel oscuro
        }

        // barra superior flotante
        topBar = findViewById(R.id.topBar);
        topBar.setBackgroundTintList(ColorStateList.valueOf(UiKit.surfaceSolid(dark)));
        View brandDot = findViewById(R.id.brandDot);
        brandDot.setBackgroundTintList(ColorStateList.valueOf(UiKit.accent(dark)));
        noteTitle = findViewById(R.id.noteTitle);
        noteTitle.setTextColor(on);
        noteTitle.setOnLongClickListener(v -> {
            showRenameDialog(note, false);
            return true;
        });
        pageChip = findViewById(R.id.pageChip);
        pageChip.setTextColor(UiKit.accent(dark));
        pageChip.setBackgroundTintList(ColorStateList.valueOf(UiKit.accentSoft(dark)));
        btnMore = findViewById(R.id.btnMore);
        UiKit.tint(btnMore, on);
        LinearLayout titleArea = findViewById(R.id.titleArea);
        for (int i = 0; i < titleArea.getChildCount(); i++) {
            if (titleArea.getChildAt(i) instanceof ImageView) {
                UiKit.tint((ImageView) titleArea.getChildAt(i), soft);
            }
        }

        // lienzo
        inkView = findViewById(R.id.inkView);
        inkView.setBackgroundColor(paper);
        inkView.setPaperColor(paper);
        inkView.setConfig(config);
        inkView.setCallback(this);
        inkView.setPenButtonAction(AppSettings.get(this).penAction());
        inkView.setDarkPaper(dark);

        notebook = new Notebook();
        notebook.load(this);
        note = notebook.getCurrent();

        inkView.setCanvasMode(note.canvas);
        inkView.setStrokes(note.strokes);
        inkView.setItems(note.images, note.texts);
        inkView.setPlotsFromDisk(note.plots);
        inkView.setPaperStyle(note.background);

        toolbar = new ToolbarController(
                (LinearLayout) findViewById(R.id.toolDock),
                config, note.strokes, dark, this);

        buildSelectionBar();

        // Las barras flotan sobre el papel: deja subir la hoja para leer/escribir
        // tambien en el borde superior e inferior.
        // El reset va tras aplicar los insets: antes de ese post() el borde
        // superior todavia vale 0 y la tinta quedaria recortada arriba.
        inkView.post(() -> {
            inkView.setOverlayInsets(UiKit.dp(this, 64), UiKit.dp(this, 74));
            inkView.resetViewportForNote(); // arriba del contenido desde el inicio
        });

        titleArea.setOnClickListener(v -> showNotes());
        pageChip.setOnClickListener(v -> showPageJump());
        btnMore.setOnClickListener(v -> showOverflow());

        updateTitle();
        updatePageChip(inkView.getCurrentSheet());
        updateCanvasChip();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        // Al volver de un dialogo, del teclado o de otra app: pantalla
        // completa otra vez (la ventana recupera el foco y hay que
        // re-aplicar los flags inmersivos).
        if (hasFocus) UiKit.immersive(getWindow());
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        // Algunos S Pen (sobre todo en el aire) entregan el boton como tecla.
        if ((keyCode == KeyEvent.KEYCODE_STYLUS_BUTTON_PRIMARY
                || keyCode == KeyEvent.KEYCODE_STYLUS_BUTTON_SECONDARY)
                && event.getRepeatCount() == 0) {
            if (toolbar != null) toolbar.performAction(AppSettings.get(this).penAction());
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    @Override
    protected void onPause() {
        super.onPause();
        saveHandler.removeCallbacks(saveTask);
        syncPlotsToNote();
        notebook.saveCurrent(this);
    }

    // ---------------------------------------------------------------- InkView.Callback

    @Override
    public void onInkChanged() {
        // Defensivo: igual que onSheetChanged, puede llegar antes de que
        // exista el toolbar (carga de nota). Evita un NPE temprano.
        if (toolbar != null) toolbar.refresh();
        scheduleSave();
    }

    @Override
    public void onSheetChanged(int sheet) {
        updatePageChip(sheet);
        // el undo/redo es por pagina: el estado de los botones depende de la
        // hoja visible. Puede llegar durante onCreate (setStrokes ->
        // notifyViewport), antes de que exista el toolbar.
        if (toolbar != null) toolbar.refresh();
    }

    private void updatePageChip(int sheet) {
        pageChip.setText(getString(R.string.sheet_number, Math.max(1, sheet)));
        pageChip.setContentDescription(getString(R.string.sheet_number, Math.max(1, sheet)));
    }

    /** El chip de hoja no tiene sentido en el lienzo libre. */
    private void updateCanvasChip() {
        pageChip.setVisibility(note.canvas == Note.CANVAS_FREE ? View.GONE : View.VISIBLE);
    }

    // ---------------------------------------------------------------- seleccion

    private void buildSelectionBar() {
        selectionBar = new LinearLayout(this);
        selectionBar.setOrientation(LinearLayout.HORIZONTAL);
        selectionBar.setGravity(Gravity.CENTER_VERTICAL);
        selectionBar.setPadding(UiKit.dp(this, 4), 0, UiKit.dp(this, 4), 0);
        selectionBar.setBackground(UiKit.roundRect(UiKit.surfaceSolid(dark), UiKit.dp(this, 26)));
        selectionBar.setElevation(UiKit.dp(this, 10));
        selectionBar.setVisibility(View.GONE);

        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, UiKit.dp(this, 48),
                Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        lp.bottomMargin = UiKit.dp(this, 80);
        ((FrameLayout) root).addView(selectionBar, lp);

        selEdit = UiKit.iconButton(this, R.drawable.ic_edit_text, 44);
        UiKit.tint(selEdit, UiKit.accent(dark));
        selEdit.setContentDescription(getString(R.string.edit_text));
        selEdit.setOnClickListener(v -> editSelectedText());
        selEdit.setVisibility(View.GONE);
        selectionBar.addView(selEdit);

        ImageButton dup = UiKit.iconButton(this, R.drawable.ic_duplicate, 44);
        UiKit.tint(dup, UiKit.onSurface(dark));
        dup.setContentDescription(getString(R.string.duplicate));
        dup.setOnClickListener(v -> inkView.duplicateSelection());
        selectionBar.addView(dup);

        ImageButton del = UiKit.iconButton(this, R.drawable.ic_delete, 44);
        UiKit.tint(del, UiKit.danger(dark));
        del.setContentDescription(getString(R.string.delete));
        del.setOnClickListener(v -> inkView.deleteSelection());
        selectionBar.addView(del);

        ImageButton close = UiKit.iconButton(this, R.drawable.ic_close, 44);
        UiKit.tint(close, UiKit.soft(dark));
        close.setContentDescription(getString(R.string.selection_close));
        close.setOnClickListener(v -> inkView.clearSelection());
        selectionBar.addView(close);
    }

    @Override
    public void onSelectionChanged(boolean hasSelection, boolean hasText) {
        if (selectionBar == null) return;
        selectionBar.setVisibility(hasSelection ? View.VISIBLE : View.GONE);
        selEdit.setVisibility(hasText ? View.VISIBLE : View.GONE);
    }

    /** Mover/escalar el plano de una gráfica con el lazo: deshacer. */
    @Override
    public void onFuncPlaneCommitted(int plot, float[] beforePlane, float[] beforeRange,
                                     float[] afterPlane, float[] afterRange) {
        if (plot < 0 || plot >= note.plots.size()) return;
        // mover el plano no cambia el rango ni si esta fijado
        final Object[] before = funcState();
        FuncPlot pl = note.plots.get(plot);
        System.arraycopy(afterPlane, 0, pl.plane, 0, 4);
        System.arraycopy(afterRange, 0, pl.range, 0, 4);
        final Object[] after = funcState();
        inkView.getStrokes().getHistory().execute(new EditOp() {
            @Override public void redo() { applyFuncState(after); }
            @Override public void undo() { applyFuncState(before); }
        });
        toolbar.refresh();
    }

    /** Borrar una gráfica desde el lazo (barra de seleccion). */
    @Override
    public void onFuncPlotRemoved(int plot) {
        Object[] before = funcState();
        if (plot >= 0 && plot < note.plots.size()) note.plots.remove(plot);
        applyFuncs();
        pushFuncEdit(before);
    }

    /** Duplicar una gráfica desde el lazo (barra de selección): copia
     *  desplazada del original, con su deshacer. */
    @Override
    public void onFuncPlotDuplicated(int plot) {
        Object[] before = funcState();
        if (plot >= 0 && plot < note.plots.size()) {
            FuncPlot cp = note.plots.get(plot).copy();
            cp.id = com.lyaomisu.notas.data.Ids.next();
            float d = 34f; // mismo desplazamiento que tinta/texto/imagen
            cp.plane[0] += d; cp.plane[1] += d; cp.plane[2] += d; cp.plane[3] += d;
            note.plots.add(cp);
        }
        applyFuncs();
        pushFuncEdit(before);
    }

    /** Boton lateral del lapiz: ejecuta la accion elegida en Ajustes. */
    @Override
    public void onPenButtonAction(int action) {
        if (toolbar != null) toolbar.performAction(action);
    }

    private void editSelectedText() {
        TextItem t = inkView.getSelectedTextItem();
        if (t == null) return;
        showTextDialog(t, 0, 0);
    }

    // ---------------------------------------------------------------- texto real

    @Override
    public void onTextTapped(float worldX, float worldY) {
        TextItem hit = inkView.textAt(worldX, worldY);
        if (hit != null) {
            showTextDialog(hit, 0, 0);
        } else {
            showTextDialog(null, worldX, worldY);
        }
    }

    private void showTextDialog(final TextItem existing, final float wx, final float wy) {
        final float density = getResources().getDisplayMetrics().density;

        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(UiKit.dp(this, 18), UiKit.dp(this, 4),
                UiKit.dp(this, 18), UiKit.dp(this, 8));

        final EditText input = new EditText(this);
        input.setText(existing != null ? existing.text : "");
        input.setHint(R.string.text_hint);
        input.setMinLines(3);
        input.setGravity(Gravity.TOP | Gravity.START);
        input.setInputType(InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_FLAG_MULTI_LINE
                | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        input.setPadding(UiKit.dp(this, 12), UiKit.dp(this, 10),
                UiKit.dp(this, 12), UiKit.dp(this, 10));
        input.setBackground(UiKit.roundRect(UiKit.accentSoft(dark), UiKit.dp(this, 12)));
        body.addView(input, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, UiKit.dp(this, 118)));

        final int initialSp = existing != null
                ? Math.max(8, Math.min(48, Math.round(existing.size / density))) : 18;
        final TextView sizeLabel = UiKit.text(this,
                getString(R.string.text_size, initialSp), 12f, UiKit.soft(dark), false);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        slp.topMargin = UiKit.dp(this, 12);
        body.addView(sizeLabel, slp);

        final SeekBar sizeBar = new SeekBar(this);
        sizeBar.setMax(40);
        sizeBar.setProgress(initialSp - 8);
        sizeBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar sb, int p, boolean fromUser) {
                sizeLabel.setText(getString(R.string.text_size, p + 8));
            }
            @Override public void onStartTrackingTouch(SeekBar sb) {}
            @Override public void onStopTrackingTouch(SeekBar sb) {}
        });
        body.addView(sizeBar);

        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(existing != null ? R.string.edit_text : R.string.insert_text)
                .setView(body)
                .setPositiveButton(R.string.done, (d, w) -> {
                    String text = input.getText().toString();
                    if (text.trim().length() == 0) return;
                    float size = (sizeBar.getProgress() + 8) * density;
                    if (existing == null) {
                        inkView.addTextAt(text, wx, wy, size, config.getColor(),
                                TextItem.FONT_SANS, TextItem.STYLE_NORMAL);
                    } else {
                        inkView.updateTextItem(existing.edited(text, size, existing.color,
                                existing.font, existing.style));
                    }
                })
                .setNegativeButton(R.string.cancel, null)
                .create();
        dialog.setOnShowListener(d -> {
            Window w = dialog.getWindow();
            if (w != null) {
                w.setBackgroundDrawable(UiKit.roundRect(
                        UiKit.surfaceSolid(dark), UiKit.dp(this, 22)));
                UiKit.immersive(w); // sin barra de estado sobre el dialogo
            }
            input.requestFocus();
            input.setSelection(input.getText().length());
        });
        dialog.show();
    }

    // ---------------------------------------------------------------- imagenes

    private void pickImage() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("image/*");
        try {
            startActivityForResult(intent, REQ_IMAGE);
        } catch (Exception e) {
            Toast.makeText(this, R.string.import_error, Toast.LENGTH_SHORT).show();
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (resultCode != RESULT_OK || data == null || data.getData() == null) return;
        final Uri uri = data.getData();
        if (requestCode == REQ_BACKUP) { doBackup(uri); return; }
        if (requestCode == REQ_RESTORE) { confirmRestore(uri); return; }
        if (requestCode != REQ_IMAGE) return;
        final int noteId = note != null ? note.id : -1;
        Toast.makeText(this, R.string.importing_image, Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            final PageImage img = ImageImporter.importImage(
                    getApplicationContext(), uri, noteId);
            runOnUiThread(() -> {
                if (note == null || note.id != noteId) return;
                if (img == null) {
                    Toast.makeText(this, R.string.import_error, Toast.LENGTH_SHORT).show();
                    return;
                }
                inkView.addImage(img.file, img.w, img.h);
                scheduleSave();
            });
        }).start();
    }

    private void updateTitle() {
        noteTitle.setText(note.title);
    }

    private void scheduleSave() {
        saveHandler.removeCallbacks(saveTask);
        saveHandler.postDelayed(saveTask, 800);
    }

    // ---------------------------------------------------------------- copia de seguridad

    /** Exporta todas las notas (contenido + imagenes + indices) a un .zip
     *  elegido por el usuario (Storage Access Framework). Solo lectura: no
     *  toca las notas. */
    private void onBackup() {
        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("application/zip");
        String stamp = new java.text.SimpleDateFormat("yyyyMMdd-HHmm",
                java.util.Locale.US).format(new java.util.Date());
        intent.putExtra(Intent.EXTRA_TITLE, "notas-" + stamp + ".zip");
        try {
            startActivityForResult(intent, REQ_BACKUP);
        } catch (Exception e) {
            Toast.makeText(this, R.string.backup_error, Toast.LENGTH_SHORT).show();
        }
    }

    private void doBackup(final Uri uri) {
        final Context app = getApplicationContext();
        new Thread(() -> {
            String err = null;
            try {
                java.io.File dir = new java.io.File(app.getFilesDir(), "notas");
                java.io.OutputStream os = app.getContentResolver().openOutputStream(uri, "w");
                java.util.zip.ZipOutputStream zos = new java.util.zip.ZipOutputStream(
                        new java.io.BufferedOutputStream(os, 16384));
                zipDir(zos, dir, "");
                zos.finish();
                zos.close();
            } catch (Exception e) {
                err = String.valueOf(e.getMessage());
            }
            final String result = err;
            runOnUiThread(() -> Toast.makeText(this,
                    result == null ? R.string.backup_done : R.string.backup_error,
                    Toast.LENGTH_SHORT).show());
        }).start();
    }

    /** Importa un .zip de copia: reemplaza las notas actuales. Pide
     *  confirmacion y guarda una copia de seguridad de las actuales. */
    private void onRestore() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("application/zip");
        try {
            startActivityForResult(intent, REQ_RESTORE);
        } catch (Exception e) {
            Toast.makeText(this, R.string.restore_error, Toast.LENGTH_SHORT).show();
        }
    }

    private void confirmRestore(final Uri uri) {
        AlertDialog dlg = new AlertDialog.Builder(this)
                .setTitle(R.string.restore_backup)
                .setMessage(R.string.restore_confirm)
                .setPositiveButton(R.string.restore, (d, w) -> doRestore(uri))
                .setNegativeButton(R.string.cancel, null)
                .create();
        dlg.setOnShowListener(x -> UiKit.immersive(dlg.getWindow()));
        dlg.show();
    }

    private void doRestore(final Uri uri) {
        final Context app = getApplicationContext();
        new Thread(() -> {
            String err = null;
            try {
                java.io.File base = app.getFilesDir();
                java.io.File notas = new java.io.File(base, "notas");
                java.io.File tmp = new java.io.File(base, "notas_restore_tmp");
                java.io.File pre = new java.io.File(base, "notas_pre_restore");
                // 1) extrae a temporal y valida
                if (tmp.exists()) deleteDir(tmp);
                tmp.mkdirs();
                java.io.InputStream in = app.getContentResolver().openInputStream(uri);
                if (in == null) throw new IllegalStateException("no se pudo leer el archivo");
                unzipDir(in, tmp);
                in.close();
                if (!new java.io.File(tmp, "notes.json").exists()) {
                    throw new IllegalStateException("la copia no trae notes.json");
                }
                // 2) aparta lo actual (respaldo) y coloca la copia
                if (pre.exists()) deleteDir(pre);
                if (notas.exists() && !notas.renameTo(pre)) {
                    throw new IllegalStateException("no se pudo respaldar lo actual");
                }
                if (!tmp.renameTo(notas)) {
                    if (pre.exists()) pre.renameTo(notas); // rollback
                    throw new IllegalStateException("no se pudo colocar la copia");
                }
            } catch (Exception e) {
                err = String.valueOf(e.getMessage());
            }
            final String result = err;
            runOnUiThread(() -> {
                if (result == null) {
                    Toast.makeText(this, R.string.restore_done, Toast.LENGTH_SHORT).show();
                    recreate(); // recarga todo desde los archivos restaurados
                } else {
                    Toast.makeText(this, R.string.restore_error, Toast.LENGTH_SHORT).show();
                }
            });
        }).start();
    }

    private static void zipDir(java.util.zip.ZipOutputStream zos, java.io.File dir,
                               String prefix) throws Exception {
        java.io.File[] files = dir.listFiles();
        if (files == null) return;
        for (java.io.File f : files) {
            String name = prefix + f.getName();
            if (f.isDirectory()) {
                zipDir(zos, f, name + "/");
            } else {
                zos.putNextEntry(new java.util.zip.ZipEntry(name));
                java.io.FileInputStream in = new java.io.FileInputStream(f);
                byte[] buf = new byte[8192];
                int r;
                while ((r = in.read(buf)) > 0) zos.write(buf, 0, r);
                in.close();
                zos.closeEntry();
            }
        }
    }

    private static void unzipDir(java.io.InputStream in, java.io.File dest) throws Exception {
        java.util.zip.ZipInputStream zis = new java.util.zip.ZipInputStream(in);
        java.util.zip.ZipEntry e;
        byte[] buf = new byte[8192];
        String canon = dest.getCanonicalPath();
        while ((e = zis.getNextEntry()) != null) {
            java.io.File out = new java.io.File(dest, e.getName());
            if (!out.getCanonicalPath().startsWith(canon)) { zis.closeEntry(); continue; }
            if (e.isDirectory()) {
                out.mkdirs();
            } else {
                java.io.File parent = out.getParentFile();
                if (parent != null) parent.mkdirs();
                java.io.FileOutputStream fos = new java.io.FileOutputStream(out);
                int r;
                while ((r = zis.read(buf)) > 0) fos.write(buf, 0, r);
                fos.close();
            }
            zis.closeEntry();
        }
        zis.close();
    }

    private static void deleteDir(java.io.File dir) {
        java.io.File[] files = dir.listFiles();
        if (files != null) {
            for (java.io.File f : files) {
                if (f.isDirectory()) deleteDir(f);
                else f.delete();
            }
        }
        dir.delete();
    }

    // ---------------------------------------------------------------- ToolbarController.Actions

    @Override
    public void onBackground() {
        showBackgroundDialog();
    }

    // ---------------------------------------------------------------- navegacion

    private void showPageJump() {
        EditText input = new EditText(this);
        input.setInputType(InputType.TYPE_CLASS_NUMBER);
        input.setHint(R.string.jump_sheet_hint);
        input.setText(String.valueOf(inkView.getCurrentSheet()));
        input.setSelectAllOnFocus(true);
        input.setPadding(UiKit.dp(this, 20), UiKit.dp(this, 8),
                UiKit.dp(this, 20), UiKit.dp(this, 8));

        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(R.string.jump_sheet)
                .setView(input)
                .setPositiveButton(R.string.go, (d, w) -> {
                    try {
                        inkView.goToSheet(Integer.parseInt(input.getText().toString().trim()));
                    } catch (Exception ignored) {
                    }
                })
                .setNegativeButton(R.string.cancel, null)
                .create();
        styleDialog(dialog);
        dialog.show();
    }

    // ---------------------------------------------------------------- menus

    private void showOverflow() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(0, UiKit.dp(this, 6), 0, UiKit.dp(this, 6));
        card.setBackground(UiKit.roundRect(UiKit.surfaceSolid(dark), UiKit.dp(this, 18)));
        card.setElevation(UiKit.dp(this, 10));

        addMenuRow(card, R.drawable.ic_image, getString(R.string.insert_image),
                this::pickImage);
        addMenuRow(card, R.drawable.ic_calc, getString(R.string.functions),
                this::showFunctionsDialog);
        addMenuRow(card, R.drawable.ic_share, getString(R.string.action_pdf),
                () -> onExportPdf());
        addMenuRow(card, R.drawable.ic_share, getString(R.string.action_xoj),
                this::onExportXoj);
        addMenuRow(card, R.drawable.ic_share, getString(R.string.backup),
                this::onBackup);
        addMenuRow(card, R.drawable.ic_undo, getString(R.string.restore_backup),
                this::onRestore);
        addMenuRow(card, R.drawable.ic_background, getString(R.string.paper_style),
                this::showBackgroundDialog);
        addMenuRow(card, R.drawable.ic_moon,
                getString(dark ? R.string.light_mode : R.string.dark_mode),
                () -> { AppSettings.get(this).setDark(!dark); recreate(); });
        addMenuRow(card, R.drawable.ic_settings, getString(R.string.settings),
                this::showSettings);

        overflowPopup = new PopupWindow(card,
                UiKit.dp(this, 248), LinearLayout.LayoutParams.WRAP_CONTENT, true);
        overflowPopup.setBackgroundDrawable(new ColorDrawable(0));
        overflowPopup.setOutsideTouchable(true);
        overflowPopup.setElevation(UiKit.dp(this, 8));
        overflowPopup.showAsDropDown(btnMore,
                UiKit.dp(this, 4) - UiKit.dp(this, 248), UiKit.dp(this, 2));
    }

    private void addMenuRow(LinearLayout card, int icon, String label, Runnable action) {
        LinearLayout row = UiKit.menuRow(this, icon, label,
                UiKit.onSurface(dark), UiKit.soft(dark));
        row.setOnClickListener(v -> {
            if (overflowPopup != null) overflowPopup.dismiss();
            action.run();
        });
        card.addView(row);
    }

    private void showBackgroundDialog() {
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(UiKit.dp(this, 12), UiKit.dp(this, 6),
                UiKit.dp(this, 12), UiKit.dp(this, 14));
        addPaperPicker(body, note.background, style -> {
            note.background = style;
            inkView.setPaperStyle(style);
            scheduleSave();
        });

        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(R.string.paper_style)
                .setView(body)
                .setNegativeButton(R.string.close, null)
                .create();
        styleDialog(dialog);
        dialog.show();
    }

    /** Rejilla 2x3 de papeles reutilizable (cambiar fondo y nota nueva). */
    private void addPaperPicker(LinearLayout body, final int selectedStyle,
                                final OnPaperPicked picker) {
        final int[] styles = {
                PaperRenderer.STYLE_BLANK, PaperRenderer.STYLE_RULED,
                PaperRenderer.STYLE_GRID, PaperRenderer.STYLE_DOTS,
                PaperRenderer.STYLE_COLUMNS, PaperRenderer.STYLE_MARGIN,
        };
        for (int rowI = 0; rowI < 2; rowI++) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            for (int col = 0; col < 3; col++) {
                final int style = styles[rowI * 3 + col];
                final String name = paperName(style);
                LinearLayout item = new LinearLayout(this);
                item.setOrientation(LinearLayout.VERTICAL);
                item.setGravity(Gravity.CENTER_HORIZONTAL);
                item.setPadding(UiKit.dp(this, 4), UiKit.dp(this, 6),
                        UiKit.dp(this, 4), UiKit.dp(this, 6));
                item.setBackground(UiKit.rippleBorderless(this));
                item.setContentDescription(name);
                PaperPreview preview = new PaperPreview(this, style, dark,
                        selectedStyle == style);
                LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, UiKit.dp(this, 62));
                item.addView(preview, plp);
                TextView label = UiKit.text(this, name, 12f,
                        selectedStyle == style ? UiKit.accent(dark) : UiKit.soft(dark), false);
                label.setGravity(Gravity.CENTER);
                LinearLayout.LayoutParams llp = new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT);
                llp.topMargin = UiKit.dp(this, 7);
                item.addView(label, llp);
                item.setOnClickListener(v -> picker.onPicked(style));
                LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(
                        0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
                ilp.setMargins(UiKit.dp(this, 2), UiKit.dp(this, 2),
                        UiKit.dp(this, 2), UiKit.dp(this, 2));
                row.addView(item, ilp);
            }
            body.addView(row);
        }
    }

    private interface OnPaperPicked { void onPicked(int style); }

    private String canvasName(int mode) {
        switch (mode) {
            case Note.CANVAS_PORTRAIT: return getString(R.string.canvas_portrait);
            case Note.CANVAS_FREE: return getString(R.string.canvas_free);
            default: return getString(R.string.canvas_landscape);
        }
    }

    private String paperName(int style) {
        switch (style) {
            case PaperRenderer.STYLE_RULED: return getString(R.string.paper_ruled);
            case PaperRenderer.STYLE_GRID: return getString(R.string.paper_grid);
            case PaperRenderer.STYLE_DOTS: return getString(R.string.paper_dots);
            case PaperRenderer.STYLE_COLUMNS: return getString(R.string.paper_columns);
            case PaperRenderer.STYLE_MARGIN: return getString(R.string.paper_margin);
            default: return getString(R.string.paper_blank);
        }
    }

    private void showSettings() {
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);

        body.addView(sectionLabel(getString(R.string.settings_appearance)));

        body.addView(switchRow(R.drawable.ic_moon, getString(R.string.dark_mode),
                dark, checked -> {
                    AppSettings.get(this).setDark(checked);
                    recreate();
                }));

        final LinearLayout langRow = UiKit.menuRow(this, R.drawable.ic_language,
                languageRowLabel(), UiKit.onSurface(dark), UiKit.soft(dark));
        langRow.setOnClickListener(v -> showLanguageDialog());
        body.addView(langRow);

        body.addView(switchRow(R.drawable.ic_pen, getString(R.string.palm_rejection),
                !config.isAllowFingerDraw(), checked -> {
                    config.setAllowFingerDraw(!checked);
                    AppSettings.get(this).setPalmRejection(checked);
                }));

        body.addView(UiKit.divider(this, UiKit.outline(dark)));
        body.addView(sectionLabel(getString(R.string.settings_pen_dock)));

        final LinearLayout penActionRow = UiKit.menuRow(this, R.drawable.ic_pen,
                penActionRowLabel(), UiKit.onSurface(dark), UiKit.soft(dark));
        penActionRow.setOnClickListener(v -> showPenActionDialog(() ->
                ((TextView) penActionRow.getChildAt(1)).setText(penActionRowLabel())));
        body.addView(penActionRow);

        final LinearLayout orientationRow = UiKit.menuRow(this, R.drawable.ic_format,
                orientationRowLabel(), UiKit.onSurface(dark), UiKit.soft(dark));
        orientationRow.setOnClickListener(v -> showOrientationDialog(() ->
                ((TextView) orientationRow.getChildAt(1)).setText(orientationRowLabel())));
        body.addView(orientationRow);

        TextView dockHint = UiKit.text(this, getString(R.string.dock_hint), 11.5f,
                UiKit.soft(dark), false);
        dockHint.setPadding(UiKit.dp(this, 18), UiKit.dp(this, 2),
                UiKit.dp(this, 18), UiKit.dp(this, 8));
        body.addView(dockHint);

        body.addView(UiKit.divider(this, UiKit.outline(dark)));

        LinearLayout del = UiKit.menuRow(this, R.drawable.ic_delete,
                getString(R.string.delete_note), UiKit.danger(dark), UiKit.danger(dark));
        del.setOnClickListener(v -> confirmDeleteCurrent());
        body.addView(del);

        TextView about = UiKit.text(this, getString(R.string.about), 12f,
                UiKit.soft(dark), false);
        about.setGravity(Gravity.CENTER);
        about.setPadding(0, UiKit.dp(this, 18), 0, UiKit.dp(this, 6));
        body.addView(about);

        ScrollView sc = new ScrollView(this);
        sc.addView(body);

        settingsDialog = new AlertDialog.Builder(this)
                .setTitle(R.string.settings)
                .setView(sc)
                .setNegativeButton(R.string.close, null)
                .create();
        styleDialog(settingsDialog);
        settingsDialog.show();
    }

    private LinearLayout switchRow(int iconRes, String label, boolean checked,
                                   final Toggle onChange) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(UiKit.dp(this, 18), UiKit.dp(this, 4),
                UiKit.dp(this, 18), UiKit.dp(this, 4));
        row.setMinimumHeight(UiKit.dp(this, 50));

        ImageView ic = new ImageView(this);
        ic.setImageResource(iconRes);
        UiKit.tint(ic, UiKit.soft(dark));
        LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(
                UiKit.dp(this, 21), UiKit.dp(this, 21));
        ilp.setMarginEnd(UiKit.dp(this, 14));
        row.addView(ic, ilp);

        TextView t = UiKit.text(this, label, 15f, UiKit.onSurface(dark), false);
        row.addView(t, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        Switch sw = new Switch(this);
        sw.setChecked(checked);
        sw.setThumbTintList(ColorStateList.valueOf(UiKit.accent(dark)));
        sw.setTrackTintList(ColorStateList.valueOf(UiKit.accentSoft(dark)));
        sw.setOnCheckedChangeListener((b, v) -> onChange.onChanged(v));
        row.addView(sw);
        return row;
    }

    private String penActionRowLabel() {
        return getString(R.string.pen_button_action) + " · "
                + actionName(AppSettings.get(this).penAction());
    }

    private String orientationRowLabel() {
        int mode = AppSettings.get(this).orientation();
        String name = mode == 1 ? getString(R.string.orientation_portrait)
                : mode == 2 ? getString(R.string.orientation_landscape)
                : getString(R.string.orientation_system);
        return getString(R.string.orientation) + " · " + name;
    }

    private String languageRowLabel() {
        int mode = AppSettings.get(this).language();
        String name = mode == 1 ? getString(R.string.language_es)
                : mode == 2 ? getString(R.string.language_en)
                : getString(R.string.language_auto);
        return getString(R.string.language) + " · " + name;
    }

    /** Elige el idioma y recrea la actividad: attachBaseContext vuelve a
     *  envolver los recursos con el idioma nuevo (toda la UI se traduce). */
    private void showLanguageDialog() {
        final int[] modes = { 0, 1, 2 };
        final String[] names = {
                getString(R.string.language_auto),
                getString(R.string.language_es),
                getString(R.string.language_en),
        };
        int checked = Math.max(0, Math.min(2, AppSettings.get(this).language()));
        final int[] pick = { checked };
        AlertDialog d = new AlertDialog.Builder(this)
                .setTitle(R.string.language_title)
                .setSingleChoiceItems(names, checked, (dlg, w) -> pick[0] = w)
                .setPositiveButton(R.string.done, (dlg, w) -> {
                    AppSettings.get(this).setLanguage(modes[pick[0]]);
                    recreate();
                })
                .setNegativeButton(R.string.cancel, null)
                .create();
        styleDialog(d);
        d.show();
    }

    private String actionName(int action) {
        switch (action) {
            case PenConfig.ACTION_UNDO: return getString(R.string.undo);
            case PenConfig.ACTION_REDO: return getString(R.string.redo);
            case PenConfig.ACTION_PEN: return getString(R.string.tool_pen);
            case PenConfig.ACTION_ERASER: return getString(R.string.tool_eraser);
            case PenConfig.ACTION_LASSO: return getString(R.string.tool_lasso);
            case PenConfig.ACTION_TEXT: return getString(R.string.tool_text);
            case PenConfig.ACTION_SHAPE: return getString(R.string.tool_shape);
            case PenConfig.ACTION_COLOR: return getString(R.string.color);
            case PenConfig.ACTION_SIZE: return getString(R.string.tool_size);
            case PenConfig.ACTION_BACKGROUND: return getString(R.string.paper_style);
            default: return getString(R.string.action_none);
        }
    }

    private void showPenActionDialog(final Runnable onChanged) {
        final int[] order = {
                PenConfig.ACTION_NONE, PenConfig.ACTION_UNDO, PenConfig.ACTION_REDO,
                PenConfig.ACTION_PEN, PenConfig.ACTION_ERASER, PenConfig.ACTION_LASSO,
                PenConfig.ACTION_TEXT, PenConfig.ACTION_SHAPE, PenConfig.ACTION_COLOR,
                PenConfig.ACTION_SIZE, PenConfig.ACTION_BACKGROUND,
        };
        String[] names = new String[order.length];
        int checked = 0;
        int current = AppSettings.get(this).penAction();
        for (int i = 0; i < order.length; i++) {
            names[i] = actionName(order[i]);
            if (order[i] == current) checked = i;
        }
        final int[] pick = { checked };
        AlertDialog d = new AlertDialog.Builder(this)
                .setTitle(R.string.pen_action_title)
                .setSingleChoiceItems(names, checked, (dlg, w) -> pick[0] = w)
                .setPositiveButton(R.string.done, (dlg, w) -> {
                    int a = order[pick[0]];
                    AppSettings.get(this).setPenAction(a);
                    inkView.setPenButtonAction(a);
                    if (onChanged != null) onChanged.run();
                })
                .setNegativeButton(R.string.cancel, null)
                .create();
        styleDialog(d);
        d.show();
    }

    private void showOrientationDialog(final Runnable onChanged) {
        final int[] modes = { 0, 1, 2 };
        final String[] names = {
                getString(R.string.orientation_system),
                getString(R.string.orientation_portrait),
                getString(R.string.orientation_landscape),
        };
        int checked = Math.max(0, Math.min(2, AppSettings.get(this).orientation()));
        final int[] pick = { checked };
        AlertDialog d = new AlertDialog.Builder(this)
                .setTitle(R.string.orientation)
                .setSingleChoiceItems(names, checked, (dlg, w) -> pick[0] = w)
                .setPositiveButton(R.string.done, (dlg, w) -> {
                    AppSettings.get(this).setOrientation(modes[pick[0]]);
                    applyOrientationPref();
                    if (onChanged != null) onChanged.run();
                })
                .setNegativeButton(R.string.cancel, null)
                .create();
        styleDialog(d);
        d.show();
    }

    /** 0 = seguir al sistema; 1 = vertical; 2 = horizontal. */
    private void applyOrientationPref() {
        int pref = AppSettings.get(this).orientation();
        int o;
        if (pref == 1) {
            o = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT;
        } else if (pref == 2) {
            o = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE;
        } else {
            o = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED;
        }
        if (getRequestedOrientation() != o) setRequestedOrientation(o);
    }

    private void confirmDeleteCurrent() {
        AlertDialog dlg = new AlertDialog.Builder(this)
                .setTitle(R.string.delete_note)
                .setMessage(R.string.delete_note_confirm)
                .setPositiveButton(R.string.delete, (d, w) -> {
                    if (settingsDialog != null) settingsDialog.dismiss();
                    notebook.remove(this, note.id);
                    switchTo(notebook.getCurrent());
                })
                .setNegativeButton(R.string.cancel, null)
                .create();
        dlg.setOnShowListener(x -> UiKit.immersive(dlg.getWindow()));
        dlg.show();
    }

    // ---------------------------------------------------------------- notas

    private void showNotes() {
        syncPlotsToNote();
        notebook.saveCurrentAsync(this);
        buildNotesList("");
    }

    /**
     * Lista de notas con un campo de busqueda arriba. Al escribir filtra las
     * filas en el sitio (sin reabrir el dialogo). El teclado NO aparece solo
     * al abrir (STATE_HIDDEN); sale al tocar el campo.
     */
    private void buildNotesList(final String query) {
        LinearLayout list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        final java.util.List<Note> notes = notebook.getNotes();

        final EditText search = new EditText(this);
        search.setHint(R.string.search_notes);
        search.setSingleLine(true);
        search.setInputType(InputType.TYPE_CLASS_TEXT);
        search.setText(query);
        search.setSelection(query.length());
        search.setTextSize(15f);
        search.setTextColor(UiKit.onSurface(dark));
        search.setHintTextColor(UiKit.soft(dark));
        search.setPadding(UiKit.dp(this, 14), UiKit.dp(this, 11),
                UiKit.dp(this, 14), UiKit.dp(this, 11));
        search.setBackground(UiKit.roundRect(UiKit.accentSoft(dark), UiKit.dp(this, 12)));
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        slp.setMargins(UiKit.dp(this, 15), UiKit.dp(this, 8),
                UiKit.dp(this, 15), UiKit.dp(this, 4));
        list.addView(search, slp);

        final LinearLayout rows = new LinearLayout(this);
        rows.setOrientation(LinearLayout.VERTICAL);
        list.addView(rows);
        fillNoteRows(rows, notes, query);

        search.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void afterTextChanged(android.text.Editable s) {
                fillNoteRows(rows, notes, s.toString());
            }
        });

        // nueva nota (dialogo de un paso: formato + papel)
        LinearLayout add = UiKit.menuRow(this, R.drawable.ic_add_page,
                getString(R.string.new_note), UiKit.accent(dark), UiKit.accent(dark));
        add.setPadding(UiKit.dp(this, 18), 0, UiKit.dp(this, 18), 0);
        list.addView(add);

        // papelera: acceso a las notas borradas (se conservan 1 dia)
        int trashCount = notebook.getTrash().size();
        LinearLayout trashBtn = UiKit.menuRow(this, R.drawable.ic_delete,
                getString(R.string.trash) + (trashCount > 0 ? " (" + trashCount + ")" : ""),
                UiKit.onSurface(dark), UiKit.soft(dark));
        trashBtn.setPadding(UiKit.dp(this, 18), 0, UiKit.dp(this, 18), 0);
        list.addView(trashBtn);
        trashBtn.setOnClickListener(v -> {
            if (notesDialog != null) { notesDialog.dismiss(); notesDialog = null; }
            showTrash();
        });

        ScrollView sc = new ScrollView(this);
        sc.addView(list);

        add.setOnClickListener(v -> {
            syncPlotsToNote();
            notebook.saveCurrentAsync(this);
            if (notesDialog != null) {
                notesDialog.dismiss();
                notesDialog = null;
            }
            showNewNoteDialog();
        });

        notesDialog = new AlertDialog.Builder(this)
                .setTitle(R.string.action_notes)
                .setView(sc)
                .setNegativeButton(R.string.close, null)
                .create();
        notesDialog.setOnShowListener(x -> {
            Window w = notesDialog.getWindow();
            if (w != null) {
                w.setBackgroundDrawable(UiKit.roundRect(
                        UiKit.surfaceSolid(dark), UiKit.dp(this, 22)));
                UiKit.immersive(w);
                w.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN
                        | WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
                android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
                w.setLayout((int) (dm.widthPixels * 0.86f),
                        WindowManager.LayoutParams.WRAP_CONTENT);
            }
        });
        notesDialog.show();
    }

    /** Muestra en `rows` las notas cuyo titulo casa con `query` (sin acentos
     *  ni mayusculas). Si no hay ninguna y hubo consulta, avisa. */
    private void fillNoteRows(LinearLayout rows, java.util.List<Note> notes,
                              String query) {
        rows.removeAllViews();
        String q = norm(query);
        // Orden "recientes": lo ultimo abierto primero (orden estable; las
        // empates quedan en orden de creacion).
        java.util.List<Note> sorted = new java.util.ArrayList<>(notes);
        java.util.Collections.sort(sorted,
                (a, b) -> Long.compare(b.lastOpened, a.lastOpened));
        int shown = 0;
        for (Note n : sorted) {
            if (!q.isEmpty() && !norm(n.title).contains(q)) continue;
            rows.addView(noteRow(n, notes.size() > 1));
            shown++;
        }
        if (shown == 0 && !q.isEmpty()) {
            TextView empty = UiKit.text(this, getString(R.string.notes_empty),
                    14f, UiKit.soft(dark), false);
            empty.setGravity(Gravity.CENTER);
            empty.setPadding(UiKit.dp(this, 18), UiKit.dp(this, 18),
                    UiKit.dp(this, 18), UiKit.dp(this, 18));
            rows.addView(empty);
        }
    }

    /** Minusculas y sin tildes, para buscar ignorando acentos. */
    private static String norm(String s) {
        if (s == null) return "";
        String n = java.text.Normalizer.normalize(s.toLowerCase(),
                java.text.Normalizer.Form.NFD);
        return n.replaceAll("\\p{M}", "");
    }

    /** Crear nota en un paso: formato arriba, papeles abajo; un toque crea. */
    private void showNewNoteDialog() {
        AppSettings settings = AppSettings.get(this);
        final int[] sel = { Math.max(0, Math.min(2, settings.lastCanvas())) };

        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(0, UiKit.dp(this, 6), 0, UiKit.dp(this, 12));

        body.addView(sectionLabel(getString(R.string.canvas_format)));

        LinearLayout chips = new LinearLayout(this);
        chips.setOrientation(LinearLayout.HORIZONTAL);
        chips.setPadding(UiKit.dp(this, 15), 0, UiKit.dp(this, 15), 0);
        final int[] modes = {
                Note.CANVAS_LANDSCAPE, Note.CANVAS_PORTRAIT, Note.CANVAS_FREE,
        };
        final String[] names = {
                getString(R.string.canvas_landscape),
                getString(R.string.canvas_portrait),
                getString(R.string.canvas_free),
        };
        for (int i = 0; i < modes.length; i++) {
            final int idx = i;
            boolean selected = sel[0] == modes[i];
            TextView chip = UiKit.text(this, names[i], 13f,
                    selected ? UiKit.accent(dark) : UiKit.onSurface(dark), false);
            chip.setGravity(Gravity.CENTER);
            chip.setSingleLine(true);
            chip.setPadding(UiKit.dp(this, 4), UiKit.dp(this, 9),
                    UiKit.dp(this, 4), UiKit.dp(this, 9));
            chip.setBackground(UiKit.roundRect(
                    selected ? UiKit.accentSoft(dark) : UiKit.paper(dark),
                    UiKit.dp(this, 12)));
            chip.setOnClickListener(v -> {
                sel[0] = modes[idx];
                for (int k = 0; k < chips.getChildCount(); k++) {
                    TextView c = (TextView) chips.getChildAt(k);
                    boolean on = k == idx;
                    c.setTextColor(on ? UiKit.accent(dark) : UiKit.onSurface(dark));
                    c.setBackground(UiKit.roundRect(
                            on ? UiKit.accentSoft(dark) : UiKit.paper(dark),
                            UiKit.dp(this, 12)));
                }
            });
            LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
            clp.setMargins(UiKit.dp(this, 3), 0, UiKit.dp(this, 3), 0);
            chips.addView(chip, clp);
        }
        body.addView(chips);

        body.addView(sectionLabel(getString(R.string.paper_style)));
        addPaperPicker(body, settings.lastPaper(), style -> createNote(sel[0], style));

        newNoteDialog = new AlertDialog.Builder(this)
                .setTitle(R.string.new_note)
                .setView(body)
                .setNegativeButton(R.string.close, null)
                .create();
        styleDialog(newNoteDialog);
        newNoteDialog.show();
    }

    /** Crea la nota con el formato y papel elegidos y cambia a ella al instante. */
    private void createNote(int canvas, int style) {
        if (newNoteDialog != null) {
            newNoteDialog.dismiss();
            newNoteDialog = null;
        }
        syncPlotsToNote();
        notebook.saveCurrentAsync(this);
        AppSettings settings = AppSettings.get(this);
        settings.setLastCanvas(canvas);
        settings.setLastPaper(style);
        switchTo(notebook.newNote(canvas, style));
    }

    private TextView sectionLabel(String text) {
        TextView t = UiKit.text(this, text, 11.5f, UiKit.soft(dark), false);
        t.setPadding(UiKit.dp(this, 18), UiKit.dp(this, 4),
                UiKit.dp(this, 18), UiKit.dp(this, 6));
        return t;
    }

    private View noteRow(final Note n, boolean canDelete) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(UiKit.dp(this, 54));
        row.setPadding(UiKit.dp(this, 18), 0, UiKit.dp(this, 10), 0);
        row.setBackground(UiKit.rippleBorderless(this));

        if (n.id == note.id) {
            View dot = new View(this);
            dot.setBackground(UiKit.circle(UiKit.accent(dark)));
            LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(
                    UiKit.dp(this, 8), UiKit.dp(this, 8));
            dlp.setMarginEnd(UiKit.dp(this, 10));
            row.addView(dot, dlp);
        }

        TextView title = UiKit.text(this, n.title, 16f, UiKit.onSurface(dark), true);
        row.addView(title, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        TextView paper = UiKit.text(this, paperName(n.background),
                12f, UiKit.soft(dark), false);
        LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        plp.setMarginEnd(UiKit.dp(this, 6));
        row.addView(paper, plp);

        TextView fmt = UiKit.text(this, canvasName(n.canvas),
                12f, UiKit.accent(dark), false);
        LinearLayout.LayoutParams flp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        flp.setMarginEnd(UiKit.dp(this, 6));
        row.addView(fmt, flp);

        ImageButton dup = UiKit.iconButton(this, R.drawable.ic_duplicate, 34);
        UiKit.tint(dup, UiKit.soft(dark));
        dup.setContentDescription(getString(R.string.duplicate_note));
        dup.setOnClickListener(v -> {
            if (notesDialog != null) {
                notesDialog.dismiss();
                notesDialog = null;
            }
            notebook.duplicate(this, n.id,
                    getString(R.string.note_duplicated_title, n.title));
            showNotes(); // reabrir la lista ya con la copia
        });
        row.addView(dup);

        ImageButton rename = UiKit.iconButton(this, R.drawable.ic_edit_text, 34);
        UiKit.tint(rename, UiKit.soft(dark));
        rename.setContentDescription(getString(R.string.rename_note));
        rename.setOnClickListener(v -> {
            if (notesDialog != null) {
                notesDialog.dismiss();
                notesDialog = null;
            }
            showRenameDialog(n, true);
        });
        row.addView(rename);

        if (canDelete) {
            ImageButton trash = UiKit.iconButton(this, R.drawable.ic_delete, 34);
            UiKit.tint(trash, UiKit.soft(dark));
            trash.setOnClickListener(v -> confirmDelete(n));
            row.addView(trash);
        }

        row.setOnClickListener(v -> {
            if (notesDialog != null) notesDialog.dismiss();
            syncPlotsToNote();
            notebook.saveCurrentAsync(this);
            notebook.select(n.id);
            switchTo(notebook.getCurrent());
        });
        return row;
    }

    private void confirmDelete(final Note n) {
        AlertDialog dlg = new AlertDialog.Builder(this)
                .setTitle(R.string.delete_note)
                .setMessage(getString(R.string.delete_note_confirm) + "\n" + n.title
                        + "\n\n" + getString(R.string.note_trashed_info))
                .setPositiveButton(R.string.delete, (d, w) -> {
                    if (notesDialog != null) notesDialog.dismiss();
                    boolean wasCurrent = n.id == note.id;
                    notebook.remove(this, n.id);
                    if (wasCurrent) switchTo(notebook.getCurrent());
                    Toast.makeText(this, R.string.note_trashed, Toast.LENGTH_SHORT).show();
                    showNotes();
                })
                .setNegativeButton(R.string.cancel, null)
                .create();
        dlg.setOnShowListener(x -> UiKit.immersive(dlg.getWindow()));
        dlg.show();
    }

    /** Papelera: notas borradas (se conservan 1 dia). Se pueden restaurar o
     *  vaciar; pasadas 24 h se eliminan definitivamente (al cargar la app). */
    private void showTrash() {
        LinearLayout list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        final java.util.List<Notebook.Trashed> trash = notebook.getTrash();
        if (trash.isEmpty()) {
            TextView empty = UiKit.text(this, getString(R.string.trash_empty),
                    14f, UiKit.soft(dark), false);
            empty.setGravity(Gravity.CENTER);
            empty.setPadding(UiKit.dp(this, 18), UiKit.dp(this, 24),
                    UiKit.dp(this, 18), UiKit.dp(this, 24));
            list.addView(empty);
        } else {
            for (int i = 0; i < trash.size(); i++) {
                list.addView(trashRow(trash.get(i)));
            }
            LinearLayout emptyAll = UiKit.menuRow(this, R.drawable.ic_delete,
                    getString(R.string.empty_trash), UiKit.danger(dark), UiKit.danger(dark));
            emptyAll.setPadding(UiKit.dp(this, 18), 0, UiKit.dp(this, 18), 0);
            emptyAll.setOnClickListener(v -> confirmEmptyTrash());
            list.addView(emptyAll);
        }
        ScrollView sc = new ScrollView(this);
        sc.addView(list);
        final AlertDialog dlg = new AlertDialog.Builder(this)
                .setTitle(R.string.trash)
                .setView(sc)
                .setNegativeButton(R.string.close, null)
                .create();
        dlg.setOnShowListener(x -> {
            Window w = dlg.getWindow();
            if (w != null) {
                w.setBackgroundDrawable(UiKit.roundRect(
                        UiKit.surfaceSolid(dark), UiKit.dp(this, 22)));
                UiKit.immersive(w);
                android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
                w.setLayout((int) (dm.widthPixels * 0.86f),
                        WindowManager.LayoutParams.WRAP_CONTENT);
            }
        });
        dlg.show();
    }

    private View trashRow(final Notebook.Trashed t) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(UiKit.dp(this, 54));
        row.setPadding(UiKit.dp(this, 18), 0, UiKit.dp(this, 10), 0);
        TextView title = UiKit.text(this, t.title, 16f, UiKit.onSurface(dark), true);
        row.addView(title, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        ImageButton restore = UiKit.iconButton(this, R.drawable.ic_undo, 34);
        UiKit.tint(restore, UiKit.accent(dark));
        restore.setContentDescription(getString(R.string.restore));
        restore.setOnClickListener(v -> {
            notebook.restore(this, t.id);
            showTrash(); // refresca: la nota sale de la papelera
        });
        row.addView(restore);
        return row;
    }

    private void confirmEmptyTrash() {
        AlertDialog dlg = new AlertDialog.Builder(this)
                .setTitle(R.string.empty_trash)
                .setMessage(R.string.empty_trash_confirm)
                .setPositiveButton(R.string.delete, (d, w) -> {
                    notebook.emptyTrash(this);
                    showTrash(); // refresca (queda vacia)
                })
                .setNegativeButton(R.string.cancel, null)
                .create();
        dlg.setOnShowListener(x -> UiKit.immersive(dlg.getWindow()));
        dlg.show();
    }

    /**
     * Renombrar una nota. Si se vino de la lista de notas (reopenList) se
     * reabre al terminar; si fue desde el titulo de la barra superior, no.
     */
    private void showRenameDialog(final Note target, final boolean reopenList) {
        if (target == null) return;
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(UiKit.dp(this, 18), UiKit.dp(this, 4),
                UiKit.dp(this, 18), UiKit.dp(this, 8));

        final EditText input = new EditText(this);
        input.setText(target.title);
        input.setHint(R.string.note_title_hint);
        input.setSingleLine(true);
        input.setInputType(InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        input.setPadding(UiKit.dp(this, 12), UiKit.dp(this, 10),
                UiKit.dp(this, 12), UiKit.dp(this, 10));
        input.setBackground(UiKit.roundRect(UiKit.accentSoft(dark), UiKit.dp(this, 12)));
        body.addView(input);

        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(R.string.rename_note)
                .setView(body)
                .setPositiveButton(R.string.done, (d, w) -> {
                    String title = input.getText().toString().trim();
                    if (title.length() == 0 || title.equals(target.title)) return;
                    notebook.rename(this, target.id, title);
                    if (target.id == note.id) updateTitle();
                    if (reopenList) showNotes();
                })
                .setNegativeButton(R.string.cancel, null)
                .create();
        dialog.setOnShowListener(x -> {
            Window w = dialog.getWindow();
            if (w != null) {
                w.setBackgroundDrawable(UiKit.roundRect(
                        UiKit.surfaceSolid(dark), UiKit.dp(this, 22)));
                UiKit.immersive(w); // sin barra de estado sobre el dialogo
            }
            input.requestFocus();
            input.setSelection(0, input.getText().length()); // todo seleccionado
        });
        dialog.show();
    }

    private void styleDialog(AlertDialog d) {
        d.setOnShowListener(x -> {
            Window w = d.getWindow();
            if (w != null) {
                w.setBackgroundDrawable(UiKit.roundRect(
                        UiKit.surfaceSolid(dark), UiKit.dp(this, 22)));
                UiKit.immersive(w); // sin barra de estado sobre el dialogo
            }
        });
    }

    /** Diálogo más ancho; nunca abre el teclado del sistema (va el de la app). */
    private void styleDialogWide(AlertDialog d, final Runnable afterShow) {
        d.setOnShowListener(x -> {
            Window w = d.getWindow();
            if (w != null) {
                w.setBackgroundDrawable(UiKit.roundRect(
                        UiKit.surfaceSolid(dark), UiKit.dp(this, 22)));
                UiKit.immersive(w); // sin barra de estado sobre el dialogo
                w.setSoftInputMode(
                        WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN);
                android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
                w.setLayout((int) (dm.widthPixels * 0.86f),
                        WindowManager.LayoutParams.WRAP_CONTENT);
            }
            if (afterShow != null) afterShow.run();
        });
    }

    // ---------------------------------------------------------------- graficadora

    private void applyFuncs() {
        inkView.setPlots(note.plots);
        scheduleSave();
    }

    /** Estado completo de las gráficas (copia profunda de todas). */
    private Object[] funcState() {
        return new Object[] { FuncPlot.copyAll(note.plots) };
    }

    private void applyFuncState(Object[] state) {
        @SuppressWarnings("unchecked")
        java.util.List<FuncPlot> ps = (java.util.List<FuncPlot>) state[0];
        note.plots.clear();
        note.plots.addAll(FuncPlot.copyAll(ps));
        inkView.setPlots(note.plots);
        scheduleSave();
    }

    /** Registra en deshacer una edicion de gráficas. [before] es el estado
     *  capturado ANTES de mutar note.plots. */
    private void pushFuncEdit(final Object[] before) {
        final Object[] after = funcState();
        inkView.getStrokes().getHistory().execute(new EditOp() {
            @Override public void redo() { applyFuncState(after); }
            @Override public void undo() { applyFuncState(before); }
        });
        toolbar.refresh();
    }

    /** Lista de gráficas de la hoja: cada una abre su editor de funciones. */
    private void showFunctionsDialog() {
        if (funcsDialog != null) {
            funcsDialog.dismiss();
            funcsDialog = null;
        }
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(0, UiKit.dp(this, 6), 0, 0);

        for (int i = 0; i < note.plots.size(); i++) {
            body.addView(plotRow(i));
        }
        if (note.plots.isEmpty()) {
            TextView empty = UiKit.text(this, getString(R.string.plots_empty),
                    13f, UiKit.soft(dark), false);
            empty.setPadding(UiKit.dp(this, 18), UiKit.dp(this, 4),
                    UiKit.dp(this, 18), UiKit.dp(this, 8));
            body.addView(empty);
        }

        body.addView(UiKit.divider(this, UiKit.outline(dark)));

        LinearLayout add = UiKit.menuRow(this, R.drawable.ic_add_page,
                getString(R.string.add_plot), UiKit.accent(dark), UiKit.accent(dark));
        add.setOnClickListener(v -> addPlot());
        body.addView(add);

        ScrollView sc = new ScrollView(this);
        sc.addView(body);

        funcsDialog = new AlertDialog.Builder(this)
                .setTitle(R.string.plots)
                .setView(sc)
                .setNegativeButton(R.string.close, null)
                .create();
        styleDialog(funcsDialog);
        funcsDialog.show();
    }

    /** Fila de una gráfica: puntos de color por función + título + resumen. */
    private View plotRow(final int pi) {
        final FuncPlot plot = note.plots.get(pi);
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(UiKit.dp(this, 52));
        row.setPadding(UiKit.dp(this, 18), UiKit.dp(this, 4),
                UiKit.dp(this, 10), UiKit.dp(this, 4));
        row.setBackground(UiKit.rippleBorderless(this));
        row.setClickable(true);

        LinearLayout dots = new LinearLayout(this);
        dots.setOrientation(LinearLayout.HORIZONTAL);
        dots.setGravity(Gravity.CENTER_VERTICAL);
        int n = Math.min(plot.funcs.size(), 4);
        for (int i = 0; i < n; i++) {
            View dot = new View(this);
            dot.setBackground(UiKit.circle(plot.funcs.get(i).color));
            LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(
                    UiKit.dp(this, 9), UiKit.dp(this, 9));
            dlp.setMarginEnd(UiKit.dp(this, 4));
            dots.addView(dot, dlp);
        }
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        dlp.setMarginEnd(UiKit.dp(this, 12));
        row.addView(dots, dlp);

        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        TextView name = UiKit.text(this, getString(R.string.plot_n, pi + 1),
                15f, UiKit.onSurface(dark), true);
        col.addView(name);
        String resumen = plot.funcs.isEmpty()
                ? getString(R.string.plot_func_one)
                : getString(R.string.plot_func_many, plot.funcs.size());
        TextView sub = UiKit.text(this, resumen, 11.5f, UiKit.soft(dark), false);
        col.addView(sub);
        row.addView(col, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        ImageButton del = UiKit.iconButton(this, R.drawable.ic_delete, 34);
        UiKit.tint(del, UiKit.soft(dark));
        del.setContentDescription(getString(R.string.delete));
        del.setOnClickListener(v -> {
            Object[] before = funcState();
            note.plots.remove(pi);
            applyFuncs();
            pushFuncEdit(before);
            showFunctionsDialog(); // reabrir la lista actualizada
        });
        row.addView(del);

        row.setOnClickListener(v -> showPlotFuncsDialog(pi));
        return row;
    }

    /** Funciones de UNA gráfica: editar, borrar, anadir y su rango. */
    private void showPlotFuncsDialog(final int pi) {
        if (pi < 0 || pi >= note.plots.size()) return;
        final FuncPlot plot = note.plots.get(pi);
        if (funcsDialog != null) {
            funcsDialog.dismiss();
            funcsDialog = null;
        }
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(0, UiKit.dp(this, 6), 0, 0);

        for (int i = 0; i < plot.funcs.size(); i++) {
            body.addView(funcRow(pi, plot.funcs.get(i), i));
        }
        if (plot.funcs.isEmpty()) {
            TextView empty = UiKit.text(this, getString(R.string.functions_empty),
                    13f, UiKit.soft(dark), false);
            empty.setPadding(UiKit.dp(this, 18), UiKit.dp(this, 4),
                    UiKit.dp(this, 18), UiKit.dp(this, 8));
            body.addView(empty);
        }

        body.addView(UiKit.divider(this, UiKit.outline(dark)));

        LinearLayout range = UiKit.menuRow(this, R.drawable.ic_format,
                getString(R.string.function_range), UiKit.onSurface(dark), UiKit.soft(dark));
        range.setOnClickListener(v -> showRangeDialog(pi));
        body.addView(range);

        LinearLayout add = UiKit.menuRow(this, R.drawable.ic_add_page,
                getString(R.string.add_function), UiKit.accent(dark), UiKit.accent(dark));
        add.setOnClickListener(v -> showFunctionEditor(null, pi, null,
                FunctionItem.MODE_CURVE));
        body.addView(add);

        LinearLayout addIneq = UiKit.menuRow(this, R.drawable.ic_add_page,
                getString(R.string.add_inequality), UiKit.accent(dark), UiKit.accent(dark));
        addIneq.setOnClickListener(v -> showFunctionEditor(null, pi, null,
                FunctionItem.MODE_INEQ));
        body.addView(addIneq);

        TextView help = UiKit.text(this, getString(R.string.function_help),
                11.5f, UiKit.soft(dark), false);
        help.setPadding(UiKit.dp(this, 18), UiKit.dp(this, 10),
                UiKit.dp(this, 18), UiKit.dp(this, 6));
        body.addView(help);

        ScrollView sc = new ScrollView(this);
        sc.addView(body);

        funcsDialog = new AlertDialog.Builder(this)
                .setTitle(getString(R.string.plot_n, pi + 1))
                .setView(sc)
                .setNegativeButton(R.string.close, null)
                .create();
        styleDialog(funcsDialog);
        funcsDialog.show();
    }

    /** Crea una gráfica nueva colocada en la hoja que se esta viendo y abre
     *  su editor; si se cancela sin funciones, la gráfica se descarta. */
    private void addPlot() {
        if (funcsDialog != null) {
            funcsDialog.dismiss();
            funcsDialog = null;
        }
        final Object[] before = funcState();
        FuncPlot pl = new FuncPlot();
        pl.id = com.lyaomisu.notas.data.Ids.next();
        float[] vis = inkView.functionPlaneAtView();
        System.arraycopy(vis, 0, pl.plane, 0, 4);
        note.plots.add(pl);
        applyFuncs();
        showFunctionEditor(null, note.plots.size() - 1, before,
                FunctionItem.MODE_CURVE);
    }

    /** Texto de la lista: en inecuaciones se muestran los simbolos reales
     *  (la expresion guardada sigue en ASCII para el parser y el teclado). */
    private static String displayExpr(FunctionItem f) {
        if (f.mode != FunctionItem.MODE_INEQ) return f.expr;
        return f.expr.replace("<=", "≤").replace(">=", "≥");
    }

    private View funcRow(final int pi, final FunctionItem f, final int index) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(UiKit.dp(this, 52));
        row.setPadding(UiKit.dp(this, 18), 0, UiKit.dp(this, 10), 0);
        row.setBackground(UiKit.rippleBorderless(this));
        row.setClickable(true);

        View dot = new View(this);
        dot.setBackground(UiKit.circle(f.color));
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(
                UiKit.dp(this, 10), UiKit.dp(this, 10));
        dlp.setMarginEnd(UiKit.dp(this, 12));
        row.addView(dot, dlp);

        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        TextView name = UiKit.text(this, displayExpr(f), 15f, UiKit.onSurface(dark), true);
        name.setSingleLine(true);
        name.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
        col.addView(name);
        TextView mode = UiKit.text(this,
                f.mode == FunctionItem.MODE_IMPLICIT
                        ? getString(R.string.function_mode_fxy)
                        : f.mode == FunctionItem.MODE_INEQ
                                ? getString(R.string.function_mode_ineq)
                                : getString(R.string.function_mode_fx),
                11.5f, UiKit.soft(dark), false);
        col.addView(mode);
        row.addView(col, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        ImageButton del = UiKit.iconButton(this, R.drawable.ic_delete, 34);
        UiKit.tint(del, UiKit.soft(dark));
        del.setContentDescription(getString(R.string.delete));
        del.setOnClickListener(v -> {
            Object[] before = funcState();
            FuncPlot plot = note.plots.get(pi);
            plot.funcs.remove(index);
            if (plot.funcs.isEmpty()) {
                note.plots.remove(pi); // la gráfica sin funciones desaparece
            }
            applyFuncs();
            pushFuncEdit(before);
            if (note.plots.isEmpty() || pi >= note.plots.size()) {
                showFunctionsDialog();
            } else {
                showPlotFuncsDialog(pi);
            }
        });
        row.addView(del);

        row.setOnClickListener(v -> showFunctionEditor(f, pi, null,
                FunctionItem.MODE_CURVE));
        return row;
    }

    /** Editor de una funcion: expresion, modo f(x)/f(x,y) y color.
     *  [plot] es la gráfica destino; [beforeState] (opcional) es el estado a
     *  registrar en deshacer (se usa al crear una gráfica nueva). */
    private void showFunctionEditor(final FunctionItem existing, final int plot,
                                    final Object[] beforeState, final int initialMode) {
        if (plot < 0 || plot >= note.plots.size()) return;
        final String[] modeNames = {
                getString(R.string.function_mode_fx),
                getString(R.string.function_mode_fxy),
                getString(R.string.function_mode_ineq),
        };
        final String[] modeDescs = {
                getString(R.string.function_mode_fx_desc),
                getString(R.string.function_mode_fxy_desc),
                getString(R.string.function_mode_ineq_desc),
        };
        final int[] mode = { existing != null ? existing.mode : initialMode };
        final int[] color = {
                existing != null ? existing.color
                        : PenConfig.PALETTE_FULL[2 + note.plots.get(plot).funcs.size() % 5],
        };

        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(UiKit.dp(this, 18), UiKit.dp(this, 6),
                UiKit.dp(this, 18), UiKit.dp(this, 8));

        // expresion: fila con prefijo "f(x) =" + campo redondeado
        final TextView[] fxPrefix = new TextView[1];
        LinearLayout exprRow = new LinearLayout(this);
        exprRow.setOrientation(LinearLayout.HORIZONTAL);
        exprRow.setGravity(Gravity.CENTER_VERTICAL);
        exprRow.setBackground(UiKit.roundRect(UiKit.accentSoft(dark), UiKit.dp(this, 12)));
        exprRow.setPadding(UiKit.dp(this, 12), UiKit.dp(this, 2),
                UiKit.dp(this, 12), UiKit.dp(this, 2));
        TextView prefix = UiKit.text(this, "f(x) =", 16f, UiKit.accent(dark), false);
        prefix.setPadding(0, 0, UiKit.dp(this, 6), 0);
        exprRow.addView(prefix);
        fxPrefix[0] = prefix;

        final EditText input = new EditText(this);
        input.setText(existing != null ? existing.expr : "");
        input.setHint(R.string.function_expr_hint);
        input.setSingleLine(true);
        input.setBackground(null);
        input.setPadding(0, UiKit.dp(this, 12), 0, UiKit.dp(this, 12));
        input.setTextSize(16f);
        // TYPE_NULL: el IME del sistema NO se conecta a este campo (tampoco
        // al tocarlo), aunque siga mostrando cursor y seleccion. Se escribe
        // solo con el teclado matematico de la app.
        input.setRawInputType(InputType.TYPE_NULL);
        input.setShowSoftInputOnFocus(false);
        exprRow.addView(input, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        body.addView(exprRow);

        final TextView error = UiKit.text(this, "", 12f, UiKit.danger(dark), false);
        error.setVisibility(View.GONE);
        LinearLayout.LayoutParams elp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        elp.topMargin = UiKit.dp(this, 2);
        body.addView(error, elp);

        // vista previa del texto que se graficara (g(x)=x²+3 -> x^2+3)
        final TextView preview = UiKit.text(this, "", 11.5f, UiKit.soft(dark), false);
        preview.setVisibility(View.GONE);
        LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        plp.topMargin = UiKit.dp(this, 2);
        body.addView(preview, plp);

        // refreshMode se asigna mas abajo; validateExpr puede necesitarlo al
        // detectar una y en la expresion (pasa solo a f(x,y)).
        final Runnable[] refreshMode = new Runnable[1];

        // validacion en vivo: la usan el teclado, el watcher y los modos
        final Runnable validateExpr = () -> {
            String raw = input.getText().toString();
            MathInput.Result nr = MathInput.normalize(raw);
            String expr = nr.expr.trim();
            // si aparece <, >, <= o >= se pasa solo al modo inecuacion
            if (mode[0] != FunctionItem.MODE_INEQ
                    && Inequality.hasRelation(expr)) {
                mode[0] = FunctionItem.MODE_INEQ;
                if (refreshMode[0] != null) refreshMode[0].run();
            }
            if (mode[0] != FunctionItem.MODE_INEQ
                    && (nr.declaredXY || MathInput.usesY(expr))
                    && mode[0] != FunctionItem.MODE_IMPLICIT) {
                mode[0] = FunctionItem.MODE_IMPLICIT;
                if (refreshMode[0] != null) refreshMode[0].run();
            }
            if (!expr.isEmpty() && !expr.equals(raw.trim())) {
                preview.setText(getString(R.string.function_preview, expr));
                preview.setVisibility(View.VISIBLE);
            } else {
                preview.setVisibility(View.GONE);
            }
            String err = mode[0] == FunctionItem.MODE_INEQ
                    ? Inequality.errorOf(expr)
                    : FunctionParser.errorOf(expr,
                            mode[0] == FunctionItem.MODE_IMPLICIT);
            if (err == null) {
                error.setVisibility(View.GONE);
            } else {
                error.setText(err);
                error.setVisibility(View.VISIBLE);
            }
        };

        // modo: f(x), f(x,y) o inecuacion en R² (tres celdas con acento)
        // (viewSec[0] se rellena mas abajo; refreshMode la muestra/oculta)
        final LinearLayout[] viewSec = new LinearLayout[1];
        final LinearLayout[] modeCells = new LinearLayout[3];
        final TextView[] modeTitles = new TextView[3];
        LinearLayout modeRow = new LinearLayout(this);
        modeRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        mlp.topMargin = UiKit.dp(this, 10);
        body.addView(modeRow, mlp);
        for (int i = 0; i < 3; i++) {
            final int mi = i;
            LinearLayout cell = new LinearLayout(this);
            cell.setOrientation(LinearLayout.VERTICAL);
            cell.setGravity(Gravity.CENTER);
            cell.setPadding(UiKit.dp(this, 8), UiKit.dp(this, 7),
                    UiKit.dp(this, 8), UiKit.dp(this, 7));
            cell.setBackground(modeBg(mi == mode[0]));
            cell.setClickable(true);
            TextView t = UiKit.text(this, modeNames[i], 14f,
                    mi == mode[0] ? UiKit.accent(dark) : UiKit.onSurface(dark), false);
            cell.addView(t);
            TextView d = UiKit.text(this, modeDescs[i], 11f, UiKit.soft(dark), false);
            d.setGravity(Gravity.CENTER);
            cell.addView(d);
            LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(0,
                    LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
            clp.setMargins(UiKit.dp(this, 3), 0, UiKit.dp(this, 3), 0);
            modeRow.addView(cell, clp);
            modeCells[i] = cell;
            modeTitles[i] = t;
            cell.setOnClickListener(v -> {
                mode[0] = mi;
                refreshMode[0].run();
                validateExpr.run();
            });
        }
        refreshMode[0] = () -> {
            for (int i = 0; i < 3; i++) {
                modeCells[i].setBackground(modeBg(i == mode[0]));
                modeTitles[i].setTextColor(
                        i == mode[0] ? UiKit.accent(dark) : UiKit.onSurface(dark));
            }
            if (mode[0] == FunctionItem.MODE_IMPLICIT) {
                fxPrefix[0].setText("f(x,y) =");
            } else if (mode[0] == FunctionItem.MODE_INEQ) {
                fxPrefix[0].setText(getString(R.string.function_ineq_prefix));
            } else {
                fxPrefix[0].setText("f(x) =");
            }
            input.setHint(mode[0] == FunctionItem.MODE_INEQ
                    ? R.string.function_ineq_expr_hint
                    : R.string.function_expr_hint);
            if (viewSec[0] != null) {
                viewSec[0].setVisibility(mode[0] == FunctionItem.MODE_IMPLICIT
                        ? View.VISIBLE : View.GONE);
            }
        };
        refreshMode[0].run();

        // vista 3D (solo f(x,y)): estilo, rotacion e inclinacion
        final float[] yaw = { existing != null ? existing.yaw : FunctionItem.DEF_YAW };
        final float[] elev = { existing != null ? existing.elev : FunctionItem.DEF_ELEV };
        final int[] style = { existing != null ? existing.style : FunctionItem.STYLE_SOLID };
        LinearLayout vSec = new LinearLayout(this);
        vSec.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams vsp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        vsp.topMargin = UiKit.dp(this, 10);
        body.addView(vSec, vsp);
        vSec.setVisibility(mode[0] == FunctionItem.MODE_IMPLICIT
                ? View.VISIBLE : View.GONE);
        viewSec[0] = vSec;
        vSec.addView(UiKit.text(this, getString(R.string.view_3d), 12f,
                UiKit.soft(dark), false));

        // estilo: superficie solida / malla wireframe / ambas
        final String[] styleNames = {
                getString(R.string.style_solid),
                getString(R.string.style_mesh),
                getString(R.string.style_both),
        };
        final LinearLayout[] styleCells = new LinearLayout[3];
        final TextView[] styleTitles = new TextView[3];
        Runnable refreshStyle = () -> {
            for (int i = 0; i < 3; i++) {
                styleCells[i].setBackground(modeBg(i == style[0]));
                styleTitles[i].setTextColor(
                        i == style[0] ? UiKit.accent(dark) : UiKit.onSurface(dark));
            }
        };
        LinearLayout styleRow = new LinearLayout(this);
        styleRow.setOrientation(LinearLayout.HORIZONTAL);
        for (int i = 0; i < 3; i++) {
            final int si = i;
            LinearLayout cell = new LinearLayout(this);
            cell.setGravity(Gravity.CENTER);
            cell.setPadding(UiKit.dp(this, 8), UiKit.dp(this, 6),
                    UiKit.dp(this, 8), UiKit.dp(this, 6));
            cell.setBackground(modeBg(si == style[0]));
            cell.setClickable(true);
            TextView t = UiKit.text(this, styleNames[i], 13f,
                    si == style[0] ? UiKit.accent(dark) : UiKit.onSurface(dark),
                    false);
            cell.addView(t);
            LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(0,
                    LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
            slp.setMargins(UiKit.dp(this, 3), UiKit.dp(this, 3),
                    UiKit.dp(this, 3), 0);
            styleRow.addView(cell, slp);
            styleCells[i] = cell;
            styleTitles[i] = t;
            cell.setOnClickListener(v -> {
                style[0] = si;
                refreshStyle.run();
            });
        }
        vSec.addView(styleRow);

        // deslizadores: rotacion 0-360 e inclinacion -90..90
        vSec.addView(sliderRow(getString(R.string.view_yaw),
                Math.round(yaw[0]) + "°", 360, (int) ((yaw[0] % 360f + 360f) % 360f),
                p -> {
                    yaw[0] = p;
                    return p + "°";
                }));
        vSec.addView(sliderRow(getString(R.string.view_elev),
                (int) Math.round(elev[0]) + "°", 180, (int) Math.round(elev[0]) + 90,
                p -> {
                    elev[0] = p - 90;
                    return (p - 90) + "°";
                }));

        // color: 16 opciones en dos filas
        TextView colorLabel = UiKit.text(this, getString(R.string.color),
                12f, UiKit.soft(dark), false);
        LinearLayout.LayoutParams clp2 = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        clp2.topMargin = UiKit.dp(this, 12);
        body.addView(colorLabel, clp2);
        final View[] swatches = new View[PenConfig.PALETTE_FULL.length];
        Runnable refreshSwatches = () -> {
            for (int i = 0; i < swatches.length; i++) {
                swatches[i].setBackground(colorBg(PenConfig.PALETTE_FULL[i],
                        i == colorIndex(color[0])));
            }
        };
        for (int r = 0; r < 2; r++) {
            LinearLayout rowC = new LinearLayout(this);
            rowC.setOrientation(LinearLayout.HORIZONTAL);
            LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT);
            rlp.topMargin = UiKit.dp(this, 2);
            body.addView(rowC, rlp);
            for (int c = 0; c < 8; c++) {
                final int ci = r * 8 + c;
                final int col = PenConfig.PALETTE_FULL[ci];
                View sw = new View(this);
                LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                        UiKit.dp(this, 30), UiKit.dp(this, 30));
                slp.setMargins(UiKit.dp(this, 3), UiKit.dp(this, 3),
                        UiKit.dp(this, 3), UiKit.dp(this, 3));
                sw.setLayoutParams(slp);
                sw.setBackground(colorBg(col, ci == colorIndex(color[0])));
                sw.setOnClickListener(v -> {
                    color[0] = col;
                    refreshSwatches.run();
                });
                swatches[ci] = sw;
                rowC.addView(sw);
            }
        }

        // teclado matematico propio (sin el IME del sistema)
        MathKeyboard kb = new MathKeyboard(this, dark, new MathKeyboard.Field() {
            @Override public EditText target() { return input; }
            @Override public void onInput() { validateExpr.run(); }
        }, false);
        LinearLayout.LayoutParams klp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        klp.topMargin = UiKit.dp(this, 10);
        body.addView(kb, klp);

        ScrollView scBody = new ScrollView(this);
        scBody.addView(body);
        final AlertDialog ref = new AlertDialog.Builder(this)
                .setTitle(existing != null ? R.string.edit_function
                        : (initialMode == FunctionItem.MODE_INEQ
                                ? R.string.add_inequality
                                : R.string.add_function))
                .setView(scBody)
                .setPositiveButton(R.string.plot, (d, w) -> {
                    MathInput.Result nr = MathInput.normalize(
                            input.getText().toString());
                    String expr = nr.expr.trim();
                    if (mode[0] != FunctionItem.MODE_INEQ
                            && Inequality.hasRelation(expr)) {
                        mode[0] = FunctionItem.MODE_INEQ;
                    }
                    if (mode[0] != FunctionItem.MODE_INEQ
                            && (nr.declaredXY || MathInput.usesY(expr))) {
                        mode[0] = FunctionItem.MODE_IMPLICIT;
                    }
                    String err = mode[0] == FunctionItem.MODE_INEQ
                            ? Inequality.errorOf(expr)
                            : FunctionParser.errorOf(expr,
                                    mode[0] == FunctionItem.MODE_IMPLICIT);
                    if (err != null) { // no cerrar con datos inválidos
                        Toast.makeText(this, err, Toast.LENGTH_SHORT).show();
                        return;
                    }
                    Object[] before = beforeState != null ? beforeState : funcState();
                    FuncPlot pl = note.plots.get(plot);
                    if (existing != null) {
                        int idx = pl.funcs.indexOf(existing);
                        if (idx >= 0) {
                            pl.funcs.set(idx, existing.edited(expr, mode[0], color[0],
                                    yaw[0], elev[0], style[0]));
                        }
                    } else {
                        // gráfica nueva o plano inutilizable (franja/fuera de
                        // vista): se coloca en la hoja que se esta viendo; el
                        // rango solo se pisa si NUNCA se fijó a mano
                        if (pl.funcs.isEmpty() || inkView.planeNeedsReposition()) {
                            float[] vis = inkView.functionPlaneAtView();
                            System.arraycopy(vis, 0, pl.plane, 0, 4);
                            if (!pl.rangeSet) {
                                System.arraycopy(vis, 0, pl.range, 0, 4);
                            }
                        }
                        pl.funcs.add(new FunctionItem(
                                com.lyaomisu.notas.data.Ids.next(), expr, mode[0], color[0],
                                yaw[0], elev[0], style[0]));
                    }
                    applyFuncs();
                    pushFuncEdit(before);
                    d.dismiss();
                    showPlotFuncsDialog(plot);
                    if (existing == null) {
                        // entra en modo lazo y la gráfica queda seleccionada:
                        // mover/escalar de inmediato, como pidio el usuario
                        if (config != null) config.setTool(PenConfig.TOOL_LASSO);
                        inkView.selectPlot(plot);
                    }
                })
                .setNegativeButton(R.string.cancel, (d, w) -> discardNewPlot(plot, beforeState))
                .create();
        ref.setOnCancelListener(w -> discardNewPlot(plot, beforeState));
        // validación en vivo: solo texto de error; el botón se valida al pulsar
        input.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {
                validateExpr.run();
            }
            @Override public void afterTextChanged(android.text.Editable s) {}
        });
        styleDialogWide(ref, () -> {
            input.requestFocus();
            input.setSelection(input.getText().length());
            // si la expresion es larga, mostrar su final (donde esta la
            // cursor); el campo se desplaza horizontalmente
            input.post(() -> input.bringPointIntoView(input.length()));
        });
        ref.show();
    }

    /** Fila de deslizador con etiqueta a la izquierda y valor a la derecha;
     *  al moverlo, map.progress() guarda el valor y devuelve el texto. */
    private LinearLayout sliderRow(String label, String value, int max,
                                   int progress, SliderMap map) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.VERTICAL);
        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        TextView lb = UiKit.text(this, label, 12f, UiKit.soft(dark), false);
        head.addView(lb, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        final TextView val = UiKit.text(this, value, 12f,
                UiKit.accent(dark), false);
        head.addView(val);
        LinearLayout.LayoutParams hp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        hp.topMargin = UiKit.dp(this, 8);
        row.addView(head, hp);
        android.widget.SeekBar sb = new android.widget.SeekBar(this);
        sb.setMax(max);
        sb.setProgress(progress);
        sb.setOnSeekBarChangeListener(new android.widget.SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(android.widget.SeekBar s,
                                                    int p, boolean fromUser) {
                val.setText(map.progress(p));
            }
            @Override public void onStartTrackingTouch(android.widget.SeekBar s) {}
            @Override public void onStopTrackingTouch(android.widget.SeekBar s) {}
        });
        row.addView(sb);
        return row;
    }

    /** Progreso del deslizador -> efecto secundario + texto del valor. */
    private interface SliderMap {
        String progress(int p);
    }

    /** Si la gráfica se creó con "Agregar gráfica" y se canceló sin
     *  funciones, se descarta (no deja planos vacíos en la hoja). */
    private void discardNewPlot(int pi, Object[] beforeState) {
        if (beforeState == null || pi < 0 || pi >= note.plots.size()) return;
        if (!note.plots.get(pi).funcs.isEmpty()) return;
        note.plots.remove(pi);
        applyFuncs(); // resincroniza el lienzo; no toca deshacer
    }

    private android.graphics.drawable.GradientDrawable modeBg(boolean selected) {
        android.graphics.drawable.GradientDrawable d =
                new android.graphics.drawable.GradientDrawable();
        d.setShape(android.graphics.drawable.GradientDrawable.RECTANGLE);
        d.setCornerRadius(UiKit.dp(this, 12));
        d.setColor(selected ? UiKit.accentSoft(dark) : 0x00000000);
        d.setStroke(UiKit.dp(this, selected ? 1.5f : 1f),
                selected ? UiKit.accent(dark) : UiKit.outline(dark));
        return d;
    }

    private android.graphics.drawable.GradientDrawable colorBg(int col, boolean selected) {
        android.graphics.drawable.GradientDrawable d =
                new android.graphics.drawable.GradientDrawable();
        d.setShape(android.graphics.drawable.GradientDrawable.OVAL);
        d.setColor(col);
        d.setStroke(UiKit.dp(this, selected ? 2.5f : 1f),
                selected ? UiKit.accent(dark) : UiKit.outline(dark));
        return d;
    }

    private int colorIndex(int col) {
        for (int i = 0; i < PenConfig.PALETTE_FULL.length; i++) {
            if (PenConfig.PALETTE_FULL[i] == col) return i;
        }
        return -1;
    }

    /** Rango matemático de una gráfica. */
    private void showRangeDialog(final int plot) {
        if (plot < 0 || plot >= note.plots.size()) return;
        final FuncPlot pl0 = note.plots.get(plot);
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(UiKit.dp(this, 18), UiKit.dp(this, 8),
                UiKit.dp(this, 18), UiKit.dp(this, 8));

        // atajo principal arriba: copiar la vista actual
        LinearLayout useView = UiKit.menuRow(this, R.drawable.ic_format,
                getString(R.string.use_view), UiKit.accent(dark), UiKit.accent(dark));
        useView.setPadding(UiKit.dp(this, 4), 0, UiKit.dp(this, 4), 0);
        body.addView(useView);

        TextView coords = UiKit.text(this, getString(R.string.range_coords),
                12f, UiKit.soft(dark), false);
        LinearLayout.LayoutParams cllp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        cllp.topMargin = UiKit.dp(this, 14);
        body.addView(coords, cllp);

        final String[] labels = {
                getString(R.string.range_xmin), getString(R.string.range_xmax),
                getString(R.string.range_ymin), getString(R.string.range_ymax),
        };
        final float[] values = { pl0.range[0], pl0.range[1], pl0.range[2], pl0.range[3] };
        final EditText[] fields = new EditText[4];
        final EditText[] activeField = { null };
        for (int r = 0; r < 2; r++) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT);
            rlp.topMargin = r == 0 ? UiKit.dp(this, 2) : UiKit.dp(this, 8);
            body.addView(row, rlp);
            for (int cc = 0; cc < 2; cc++) {
                final int fi = r * 2 + cc;
                LinearLayout col = new LinearLayout(this);
                col.setOrientation(LinearLayout.VERTICAL);
                TextView lb = UiKit.text(this, labels[fi], 11.5f,
                        UiKit.soft(dark), false);
                lb.setPadding(UiKit.dp(this, 4), 0, 0, UiKit.dp(this, 2));
                col.addView(lb);
                EditText f = new EditText(this);
                // igual que en el editor de funciones: sin IME del sistema
                f.setRawInputType(InputType.TYPE_NULL);
                f.setShowSoftInputOnFocus(false);
                f.setSingleLine(true);
                f.setTextSize(16f);
                f.setText(trimNum(values[fi]));
                f.setPadding(UiKit.dp(this, 10), UiKit.dp(this, 8),
                        UiKit.dp(this, 10), UiKit.dp(this, 8));
                f.setBackground(UiKit.roundRect(UiKit.accentSoft(dark),
                        UiKit.dp(this, 10)));
                col.addView(f, new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT));
                row.addView(col, new LinearLayout.LayoutParams(0,
                        LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
                fields[fi] = f;
                f.setOnFocusChangeListener((v, has) -> {
                    if (has) activeField[0] = f;
                });
            }
        }

        final TextView err = UiKit.text(this,
                getString(R.string.function_range_invalid),
                12f, UiKit.danger(dark), false);
        err.setVisibility(View.GONE);
        LinearLayout.LayoutParams elp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        elp.topMargin = UiKit.dp(this, 8);
        body.addView(err, elp);

        // teclado numerico con valores especiales (pi, e, 10, 2pi, ...)
        MathKeyboard kb = new MathKeyboard(this, dark, new MathKeyboard.Field() {
            @Override public EditText target() {
                return activeField[0] != null ? activeField[0] : fields[0];
            }
            @Override public void onInput() { err.setVisibility(View.GONE); }
        }, true);
        LinearLayout.LayoutParams klp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        klp.topMargin = UiKit.dp(this, 10);
        body.addView(kb, klp);

        android.text.TextWatcher hideErr = new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {
                err.setVisibility(View.GONE);
            }
            @Override public void afterTextChanged(android.text.Editable s) {}
        };
        for (int i = 0; i < 4; i++) fields[i].addTextChangedListener(hideErr);

        useView.setOnClickListener(v -> {
            // el rango pasa a ser el rectangulo visible del lienzo actual
            float[] vis = inkView.visibleWorldRect();
            fields[0].setText(trimNum(vis[0]));
            fields[1].setText(trimNum(vis[1]));
            fields[2].setText(trimNum(vis[2]));
            fields[3].setText(trimNum(vis[3]));
            err.setVisibility(View.GONE);
        });

        ScrollView scBody = new ScrollView(this);
        scBody.addView(body);
        AlertDialog d = new AlertDialog.Builder(this)
                .setTitle(R.string.function_range)
                .setView(scBody)
                .setPositiveButton(R.string.done, null)
                .setNegativeButton(R.string.cancel, null)
                .create();
        styleDialogWide(d, () -> {
            // validar sin cerrar: si hay error, el diálogo se queda abierto
            d.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(vv -> {
                try {
                    float a = parseNum(fields[0].getText().toString());
                    float b = parseNum(fields[1].getText().toString());
                    float c = parseNum(fields[2].getText().toString());
                    float e = parseNum(fields[3].getText().toString());
                    if (!(b > a) || !(e > c)
                            || b - a > 100000f || e - c > 100000f) {
                        err.setText(R.string.function_range_invalid);
                        err.setVisibility(View.VISIBLE);
                        return;
                    }
                    Object[] before = funcState();
                    FuncPlot pl = note.plots.get(plot);
                    pl.range[0] = a; pl.range[1] = b;
                    pl.range[2] = c; pl.range[3] = e;
                    pl.rangeSet = true;
                    applyFuncs();
                    pushFuncEdit(before);
                    d.dismiss();
                } catch (IllegalArgumentException iae) {
                    err.setText(iae.getMessage() != null
                            ? iae.getMessage()
                            : getString(R.string.function_range_invalid));
                    err.setVisibility(View.VISIBLE);
                }
            });
            fields[0].requestFocus();
            fields[0].setSelection(fields[0].getText().length());
            activeField[0] = fields[0];
        });
        d.show();
    }

    private static String trimNum(float v) {
        float r = Math.round(v * 100f) / 100f;
        if (r == Math.rint(r)) return String.valueOf((long) r);
        return String.valueOf(r);
    }

    /** Acepta numeros simples y expresiones con pi/e: "10", "-3.5", "2pi". */
    private static float parseNum(String s) {
        String t = s.trim().replace(',', '.');
        if (t.isEmpty()) throw new NumberFormatException(L10n.str(R.string.err_missing_value));
        try {
            FunctionParser.Compiled c = FunctionParser.compile(t, false);
            return (float) c.eval(0, 0);
        } catch (IllegalArgumentException e) {
            throw new NumberFormatException(e.getMessage());
        }
    }

    // ---------------------------------------------------------------- cambiar de nota

    private void switchTo(Note target) {
        if (target == null) return;
        note = target;
        target.lastOpened = System.currentTimeMillis(); // para orden "recientes"
        inkView.setCanvasMode(note.canvas);
        inkView.setStrokes(note.strokes);
        inkView.setItems(note.images, note.texts);
        inkView.setPlotsFromDisk(note.plots);
        inkView.setPaperStyle(note.background);
        // La vista NO debe heredar el scroll de la nota anterior: si venia de
        // una nota mas larga (o un lienzo libre recorrido), la nota nueva
        // abria en una hoja fantasma en blanco y lo que se dibujaba ahi
        // quedaba marcado con una pagina inexistente -> undo parecia roto.
        inkView.resetViewportForNote();
        toolbar.setStrokes(note.strokes);
        updateTitle();
        updateCanvasChip();
        scheduleSave();
    }

    // ---------------------------------------------------------------- PDF

    private void onExportPdf() {
        if (inkView.isFreeCanvas()) {
            float[] bounds = inkView.contentBounds();
            if (bounds == null) {
                Toast.makeText(this, R.string.export_error, Toast.LENGTH_SHORT).show();
                return;
            }
            PdfExporter.exportFree(this, inkView.getStrokes(),
                    new java.util.ArrayList<>(note.images),
                    new java.util.ArrayList<>(note.texts),
                    FuncPlot.copyAll(note.plots),
                    bounds,
                    getResources().getDisplayMetrics().density,
                    UiKit.paper(dark), note.background,
                    this::onPdfResult);
            return;
        }
        int[] range = inkView.contentPageRange();
        PdfExporter.export(this, inkView.getStrokes(),
                new java.util.ArrayList<>(note.images),
                new java.util.ArrayList<>(note.texts),
                FuncPlot.copyAll(note.plots),
                Math.round(inkView.getCanvasPageWidth()), inkView.getHeight(),
                range[0], range[1],
                getResources().getDisplayMetrics().density,
                UiKit.paper(dark), note.background,
                this::onPdfResult);
    }

    private void onPdfResult(java.io.File pdf, String error) {
        if (pdf == null) {
            Toast.makeText(this, R.string.export_error, Toast.LENGTH_SHORT).show();
            return;
        }
        Toast.makeText(this, R.string.export_done, Toast.LENGTH_SHORT).show();
        sharePdf(pdf);
    }

    private void sharePdf(java.io.File pdf) {
        Uri uri = Uri.parse("content://" + getPackageName() + ".share/pdf/" + pdf.getName());
        Intent send = new Intent(Intent.ACTION_SEND);
        send.setType("application/pdf");
        send.putExtra(Intent.EXTRA_STREAM, uri);
        send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        startActivity(Intent.createChooser(send, getString(R.string.action_pdf)));
    }

    // ---------------------------------------------------------------- XOJ

    private void onExportXoj() {
        if (inkView.isFreeCanvas()) {
            float[] bounds = inkView.contentBounds();
            if (bounds == null) {
                Toast.makeText(this, R.string.xoj_error, Toast.LENGTH_SHORT).show();
                return;
            }
            XojExporter.exportFree(this, inkView.getStrokes(),
                    new java.util.ArrayList<>(note.images),
                    new java.util.ArrayList<>(note.texts),
                    FuncPlot.copyAll(note.plots),
                    bounds,
                    getResources().getDisplayMetrics().density,
                    UiKit.paper(dark), this::onXojResult);
            return;
        }
        int[] range = inkView.contentPageRange();
        XojExporter.export(this, inkView.getStrokes(),
                new java.util.ArrayList<>(note.images),
                new java.util.ArrayList<>(note.texts),
                FuncPlot.copyAll(note.plots),
                Math.round(inkView.getCanvasPageWidth()), inkView.getHeight(),
                range[0], range[1],
                getResources().getDisplayMetrics().density,
                UiKit.paper(dark), this::onXojResult);
    }

    private void onXojResult(java.io.File xoj, String error) {
        if (xoj == null) {
            Toast.makeText(this, R.string.xoj_error, Toast.LENGTH_SHORT).show();
            return;
        }
        Toast.makeText(this, R.string.xoj_done, Toast.LENGTH_SHORT).show();
        shareXoj(xoj);
    }

    private void shareXoj(java.io.File xoj) {
        Uri uri = Uri.parse("content://" + getPackageName() + ".share/xoj/" + xoj.getName());
        Intent send = new Intent(Intent.ACTION_SEND);
        send.setType("application/octet-stream");
        send.putExtra(Intent.EXTRA_STREAM, uri);
        send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        startActivity(Intent.createChooser(send, getString(R.string.action_xoj)));
    }

    /** Miniatura de un fondo de papel, dibujada de verdad (sin assets). */
    private static final class PaperPreview extends View {
        private final PaperRenderer renderer = new PaperRenderer();
        private final Paint bg = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint border = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path clip = new Path();
        private final RectF rect = new RectF();
        private final int style;
        private final boolean dark;

        PaperPreview(Context c, int style, boolean dark, boolean selected) {
            super(c);
            this.style = style;
            this.dark = dark;
            bg.setColor(UiKit.paper(dark));
            border.setStyle(Paint.Style.STROKE);
            border.setColor(selected ? UiKit.accent(dark) : UiKit.outline(dark));
            border.setStrokeWidth(UiKit.dp(c, selected ? 2 : 1));
        }

        @Override
        protected void onDraw(Canvas c) {
            float r = UiKit.dp(getContext(), 11);
            rect.set(1, 1, getWidth() - 1, getHeight() - 1);
            c.drawRoundRect(rect, r, r, bg);
            clip.reset();
            clip.addRoundRect(rect, r, r, Path.Direction.CW);
            int save = c.save();
            c.clipPath(clip);
            renderer.draw(c, style, 0, 0, getWidth(), getHeight(),
                    UiKit.dp(getContext(), 15),
                    getResources().getDisplayMetrics().density, dark);
            c.restoreToCount(save);
            c.drawRoundRect(rect, r, r, border);
        }
    }
}
