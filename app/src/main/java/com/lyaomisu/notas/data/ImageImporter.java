package com.lyaomisu.notas.data;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;

/**
 * Importa una imagen de la galeria y la deja optimizada dentro de la app:
 * maximo 1600 px de lado, JPEG para fotos y PNG si conserva transparencia.
 * Asi el lienzo y el PDF no cargan fotos de 12 MP en una tableta de 2015.
 */
public final class ImageImporter {

    private static final int MAX_SIDE = 1600;

    private ImageImporter() {}

    public static PageImage importImage(Context ctx, Uri uri, int noteId) {
        try {
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            InputStream in = ctx.getContentResolver().openInputStream(uri);
            if (in == null) return null;
            BitmapFactory.decodeStream(in, null, bounds);
            in.close();
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null;

            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inSampleSize = sampleSize(bounds.outWidth, bounds.outHeight, MAX_SIDE);
            opts.inPreferredConfig = Bitmap.Config.ARGB_8888;
            in = ctx.getContentResolver().openInputStream(uri);
            if (in == null) return null;
            Bitmap bmp = BitmapFactory.decodeStream(in, null, opts);
            in.close();
            if (bmp == null) return null;

            if (bmp.getWidth() > MAX_SIDE || bmp.getHeight() > MAX_SIDE) {
                Bitmap scaled = scaleToMax(bmp, MAX_SIDE);
                if (scaled != bmp) {
                    bmp.recycle();
                    bmp = scaled;
                }
            }

            long id = Ids.next();
            boolean alpha = bmp.hasAlpha();
            String ext = alpha ? ".png" : ".jpg";
            String name = "img_" + noteId + "_" + id + ext;
            File dir = Storage.imageDir(ctx);
            if (!dir.exists()) dir.mkdirs();
            File out = new File(dir, name);
            FileOutputStream fos = new FileOutputStream(out);
            bmp.compress(alpha ? Bitmap.CompressFormat.PNG : Bitmap.CompressFormat.JPEG,
                    88, fos);
            fos.close();
            int w = bmp.getWidth();
            int h = bmp.getHeight();
            bmp.recycle();
            return new PageImage(id, name, 0, 0, w, h);
        } catch (Exception e) {
            return null;
        }
    }

    private static int sampleSize(int w, int h, int max) {
        int s = 1;
        while (w / (s * 2) >= max || h / (s * 2) >= max) s *= 2;
        return s;
    }

    private static Bitmap scaleToMax(Bitmap src, int max) {
        float k = Math.min((float) max / src.getWidth(), (float) max / src.getHeight());
        int w = Math.max(1, Math.round(src.getWidth() * k));
        int h = Math.max(1, Math.round(src.getHeight() * k));
        return Bitmap.createScaledBitmap(src, w, h, true);
    }
}
