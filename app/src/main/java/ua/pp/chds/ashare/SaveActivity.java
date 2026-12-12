package ua.pp.chds.ashare;

import android.Manifest;
import android.app.Activity;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import android.webkit.MimeTypeMap;
import android.widget.Toast;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * Invisible activity that copies opened or shared files into the public Downloads folder.
 *
 * It stays alive until the copy is done: the read grant for the source URIs belongs to this
 * activity. Android 10+ writes through MediaStore and needs no permission; Android 8–9 writes
 * the files directly and asks for storage permission first.
 */
public class SaveActivity extends Activity {

    private static final int REQUEST_STORAGE = 1;

    private List<Uri> sources;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        sources = sources(getIntent());
        if (sources.isEmpty()) {
            // Sharing plain text or a link also offers this entry, but there is no file in it.
            finishWith(getString(R.string.nothing_to_save));
            return;
        }

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q
                && checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                        != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(
                    new String[] {Manifest.permission.WRITE_EXTERNAL_STORAGE}, REQUEST_STORAGE);
        } else {
            save();
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
        if (results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED) {
            save();
        } else {
            fail();
        }
    }

    /** The files to save: the opened one, or whatever the share intent carries. */
    @SuppressWarnings("deprecation") // The typed getters need Android 13.
    private static List<Uri> sources(Intent intent) {
        List<Object> found = new ArrayList<>();
        if (Intent.ACTION_SEND.equals(intent.getAction())) {
            found.add(intent.getParcelableExtra(Intent.EXTRA_STREAM));
        } else if (Intent.ACTION_SEND_MULTIPLE.equals(intent.getAction())) {
            List<?> streams = intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM);
            if (streams != null) {
                found.addAll(streams);
            }
        } else {
            found.add(intent.getData());
        }
        List<Uri> uris = new ArrayList<>();
        for (Object item : found) {
            if (item instanceof Uri
                    && ContentResolver.SCHEME_CONTENT.equals(((Uri) item).getScheme())) {
                uris.add((Uri) item);
            }
        }
        return uris;
    }

    private void save() {
        Context app = getApplicationContext();
        Toast.makeText(app, R.string.saving, Toast.LENGTH_SHORT).show();
        Handler main = new Handler(Looper.getMainLooper());
        new Thread(() -> {
            List<String> saved = new ArrayList<>();
            for (Uri source : sources) {
                try {
                    saved.add(copy(app.getContentResolver(), source));
                } catch (IOException | RuntimeException e) {
                    // Keep going: the other files may still be readable.
                }
            }
            String message = resultMessage(app, saved, sources.size());
            main.post(() -> finishWith(message));
        }).start();
    }

    private static String resultMessage(Context context, List<String> saved, int total) {
        if (saved.isEmpty()) {
            return context.getString(R.string.save_failed);
        }
        if (saved.size() < total) {
            return context.getString(R.string.saved_partly, saved.size(), total);
        }
        return total == 1
                ? context.getString(R.string.saved, saved.get(0))
                : context.getString(R.string.saved_count, total);
    }

    /** MIME type of one file, or null if unknown. */
    private String typeOf(ContentResolver resolver, Uri source) {
        String type = getIntent().getType();
        // A share of several files has one type for all of them, often a wildcard like image/*.
        if (type == null || type.contains("*") || sources.size() > 1) {
            type = resolver.getType(source);
        }
        return type == null || type.contains("*") ? null : type;
    }

    /** Copies the source into Downloads and returns the file name it was saved under. */
    private String copy(ContentResolver resolver, Uri source) throws IOException {
        String type = typeOf(resolver, source);
        String name = displayName(resolver, source, type);

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ContentValues values = new ContentValues();
            values.put(MediaStore.Downloads.DISPLAY_NAME, name);
            if (type != null) {
                values.put(MediaStore.Downloads.MIME_TYPE, type);
            }
            values.put(MediaStore.Downloads.IS_PENDING, 1);
            Uri target = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
            if (target == null) {
                throw new IOException("MediaStore insert failed");
            }
            try (InputStream in = resolver.openInputStream(source);
                 OutputStream out = resolver.openOutputStream(target)) {
                pipe(in, out);
            } catch (IOException | RuntimeException e) {
                resolver.delete(target, null, null);
                throw e;
            }
            values.clear();
            values.put(MediaStore.Downloads.IS_PENDING, 0);
            resolver.update(target, values, null, null);
            // MediaStore may have renamed it to avoid a clash, e.g. "file (1).pdf".
            String finalName = queryName(resolver, target);
            return finalName != null ? finalName : name;
        }

        File dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
        if (!dir.isDirectory() && !dir.mkdirs()) {
            throw new IOException("No Downloads folder");
        }
        File file = uniqueFile(dir, name);
        try (InputStream in = resolver.openInputStream(source);
             OutputStream out = new FileOutputStream(file)) {
            pipe(in, out);
        } catch (IOException | RuntimeException e) {
            //noinspection ResultOfMethodCallIgnored
            file.delete();
            throw e;
        }
        return file.getName();
    }

    private static String displayName(ContentResolver resolver, Uri source, String type) {
        String name = queryName(resolver, source);
        if (name == null) {
            name = source.getLastPathSegment();
        }
        if (name != null) {
            // Some providers return a path; keep only the last part and drop unsafe characters.
            name = name.substring(name.lastIndexOf('/') + 1).replaceAll("[\\\\:*?\"<>|]", "_");
        }
        if (name == null || name.isEmpty() || name.startsWith(".")) {
            name = "file" + (name != null ? name : "");
        }
        if (name.indexOf('.') < 0 && type != null) {
            String ext = MimeTypeMap.getSingleton().getExtensionFromMimeType(type);
            if (ext != null) {
                name += "." + ext;
            }
        }
        return name;
    }

    private static String queryName(ContentResolver resolver, Uri uri) {
        try (Cursor c = resolver.query(
                uri, new String[] {OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst() && !c.isNull(0)) {
                return c.getString(0);
            }
        } catch (RuntimeException ignored) {
            // Not every provider supports queries.
        }
        return null;
    }

    private static File uniqueFile(File dir, String name) {
        File file = new File(dir, name);
        int dot = name.lastIndexOf('.');
        String base = dot > 0 ? name.substring(0, dot) : name;
        String ext = dot > 0 ? name.substring(dot) : "";
        for (int i = 1; file.exists(); i++) {
            file = new File(dir, base + " (" + i + ")" + ext);
        }
        return file;
    }

    private static void pipe(InputStream in, OutputStream out) throws IOException {
        if (in == null || out == null) {
            throw new IOException("Can't open stream");
        }
        byte[] buffer = new byte[64 * 1024];
        int n;
        while ((n = in.read(buffer)) > 0) {
            out.write(buffer, 0, n);
        }
    }

    private void fail() {
        finishWith(getString(R.string.save_failed));
    }

    private void finishWith(String message) {
        Toast.makeText(getApplicationContext(), message, Toast.LENGTH_LONG).show();
        finish();
    }
}
