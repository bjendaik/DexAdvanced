package dev.dexweb;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.net.Uri;
import android.os.Environment;
import android.provider.MediaStore;
import android.webkit.MimeTypeMap;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.function.BooleanSupplier;

final class PhoneFileStorage implements FileTransfers.Storage {
    private final Context context;

    PhoneFileStorage(Context context) { this.context = context; }

    @Override public Path stage(InputStream input, BooleanSupplier active) throws IOException {
        Path temp = Files.createTempFile(context.getCacheDir().toPath(), "dexweb-send-", ".part");
        try {
            try (OutputStream output = Files.newOutputStream(temp)) {
                FileTransfers.copy(input, output, -1, active);
            }
            return temp;
        } catch (IOException | RuntimeException error) {
            FileTransfers.delete(temp);
            throw error;
        }
    }

    @Override public void save(String name, long size, InputStream input, BooleanSupplier active) throws IOException {
        ContentResolver resolver = context.getContentResolver();
        ContentValues values = new ContentValues();
        values.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
        String mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(
                name.substring(name.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT));
        values.put(MediaStore.MediaColumns.MIME_TYPE, mime == null ? "application/octet-stream" : mime);
        values.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/DeX Web");
        values.put(MediaStore.MediaColumns.IS_PENDING, 1);
        Uri target = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
        if (target == null) throw new IOException("Không tạo được file trong Downloads.");
        boolean committed = false;
        try {
            try (OutputStream output = resolver.openOutputStream(target)) {
                if (output == null) throw new IOException("Không mở được file trong Downloads.");
                FileTransfers.copy(input, output, size, active);
            }
            if (!active.getAsBoolean()) throw new IOException("Đã hủy truyền file.");
            ContentValues publish = new ContentValues();
            publish.put(MediaStore.MediaColumns.IS_PENDING, 0);
            if (resolver.update(target, publish, null, null) != 1) throw new IOException("Không lưu được file.");
            committed = true;
        } finally {
            if (!committed) resolver.delete(target, null, null);
        }
    }
}
