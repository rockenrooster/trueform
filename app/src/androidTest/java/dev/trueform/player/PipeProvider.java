package dev.trueform.player;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * Content of another app that is no file, as a mail's attachment is: a song through a pipe, a name with folders in it, and
 * columns of its own choice. In Java: it runs in the test APK's own process, where Kotlin's library is not.
 */
public class PipeProvider extends ContentProvider {
    @Override public boolean onCreate() { return true; }

    @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        if (uri.getPath().startsWith("/gone")) throw new FileNotFoundException(uri.toString());
        final ParcelFileDescriptor[] pipe;
        try { pipe = ParcelFileDescriptor.createPipe(); } catch (IOException e) { throw new FileNotFoundException(e.getMessage()); }
        new Thread(() -> {
            try (InputStream in = getContext().getAssets().open("media/tone_v2.mp3");
                 OutputStream out = new ParcelFileDescriptor.AutoCloseOutputStream(pipe[1])) {
                byte[] b = new byte[8192];
                for (int n; (n = in.read(b)) > 0; ) out.write(b, 0, n);
            } catch (IOException ignored) { }   // the reader went
        }).start();
        return pipe[0];
    }

    @Override public Cursor query(Uri uri, String[] columns, String where, String[] args, String order) {
        MatrixCursor c = new MatrixCursor(new String[] {"_id", OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE});
        c.addRow(new Object[] {7, "../../databases/Sent by mail.mp3", null});
        return c;
    }

    @Override public String getType(Uri uri) { return "audio/mpeg"; }
    @Override public Uri insert(Uri uri, ContentValues v) { return null; }
    @Override public int delete(Uri uri, String w, String[] a) { return 0; }
    @Override public int update(Uri uri, ContentValues v, String w, String[] a) { return 0; }
}
