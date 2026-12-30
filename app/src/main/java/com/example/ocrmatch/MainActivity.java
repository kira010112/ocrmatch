package com.example.ocrmatch;

import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.os.Bundle;
import android.provider.DocumentsContract;
import android.widget.Button;
import android.widget.TextView;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AppCompatActivity;

import com.googlecode.tesseract.android.TessBaseAPI;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends AppCompatActivity {

    private static final String LANG = "tha";
    private static final int MAX_SIDE = 2500;

    private TextView resultView;
    private Button pickButton;
    private final ExecutorService executor = Executors.newSingleThreadExecutor();

    private static class Item {
        final Uri uri;
        final String path;

        Item(Uri uri, String path) {
            this.uri = uri;
            this.path = path;
        }
    }

    private final ActivityResultLauncher<Uri> folderPicker =
            registerForActivityResult(new ActivityResultContracts.OpenDocumentTree(),
                    this::onFolderPicked);

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        resultView = findViewById(R.id.resultView);
        pickButton = findViewById(R.id.pickButton);
        pickButton.setOnClickListener(v -> folderPicker.launch(null));
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        executor.shutdown();
    }

    private void onFolderPicked(Uri treeUri) {
        if (treeUri == null) {
            return;
        }
        pickButton.setEnabled(false);
        resultView.setText("กำลังค้นหารูปในโฟลเดอร์...");
        executor.execute(() -> {
            String report;
            try {
                List<Item> items = new ArrayList<>();
                collectImages(treeUri, DocumentsContract.getTreeDocumentId(treeUri), "", items);
                if (items.size() < 2) {
                    report = "พบรูปในโฟลเดอร์ " + items.size() + " รูป (ต้องมีอย่างน้อย 2 รูป)";
                } else {
                    runOnUiThread(() -> resultView.setText(
                            "กำลังอ่านข้อความจาก " + items.size() + " รูป..."));
                    report = process(items);
                }
            } catch (Exception e) {
                report = "เกิดข้อผิดพลาด: " + e.getMessage();
            }
            final String finalReport = report;
            runOnUiThread(() -> {
                resultView.setText(finalReport);
                pickButton.setEnabled(true);
            });
        });
    }

    // เดินเข้าไปทุกโฟลเดอร์ย่อย เก็บเฉพาะไฟล์ที่เป็นรูป
    private void collectImages(Uri treeUri, String parentDocId, String prefix, List<Item> out) {
        Uri childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId);
        String[] projection = {
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE
        };
        try (Cursor c = getContentResolver().query(childrenUri, projection, null, null, null)) {
            if (c == null) {
                return;
            }
            while (c.moveToNext()) {
                String id = c.getString(0);
                String name = c.getString(1);
                String mime = c.getString(2);
                if (DocumentsContract.Document.MIME_TYPE_DIR.equals(mime)) {
                    collectImages(treeUri, id, prefix + name + "/", out);
                } else if (mime != null && mime.startsWith("image/")) {
                    out.add(new Item(DocumentsContract.buildDocumentUriUsingTree(treeUri, id),
                            prefix + name));
                }
            }
        }
    }

    private String process(List<Item> items) throws IOException {
        File dataDir = getFilesDir();
        copyTrainedData(dataDir);

        TessBaseAPI tess = new TessBaseAPI();
        if (!tess.init(dataDir.getAbsolutePath(), LANG)) {
            tess.recycle();
            return "โหลดข้อมูลภาษาไทยไม่สำเร็จ";
        }

        Map<String, List<String>> groups = new LinkedHashMap<>();
        Map<String, String> preview = new LinkedHashMap<>();
        List<String> noText = new ArrayList<>();
        List<String> failed = new ArrayList<>();

        try {
            for (Item item : items) {
                String name = item.path;
                Bitmap bmp = decodeBitmap(item.uri);
                if (bmp == null) {
                    failed.add(name);
                    continue;
                }
                tess.setImage(bmp);
                String text = tess.getUTF8Text();
                bmp.recycle();

                // ตัดช่องว่าง/ขึ้นบรรทัดใหม่ทั้งหมด เพราะ OCR ภาษาไทยมักแทรกช่องว่างไม่คงที่
                String key = text == null ? "" : text.replaceAll("\\s+", "");
                if (key.isEmpty()) {
                    noText.add(name);
                    continue;
                }
                List<String> list = groups.get(key);
                if (list == null) {
                    list = new ArrayList<>();
                    groups.put(key, list);
                    preview.put(key, key.length() > 60 ? key.substring(0, 60) + "…" : key);
                }
                list.add(name);
            }
        } finally {
            tess.recycle();
        }

        StringBuilder sb = new StringBuilder();
        int n = 0;
        for (Map.Entry<String, List<String>> e : groups.entrySet()) {
            if (e.getValue().size() < 2) {
                continue;
            }
            n++;
            sb.append("กลุ่มที่ ").append(n).append(" (").append(e.getValue().size())
                    .append(" รูป)\nข้อความ: ").append(preview.get(e.getKey())).append('\n');
            for (String name : e.getValue()) {
                sb.append("  - ").append(name).append('\n');
            }
            sb.append('\n');
        }
        if (n == 0) {
            sb.append("ไม่พบรูปที่มีข้อความเหมือนกัน\n\n");
        }
        if (!noText.isEmpty()) {
            sb.append("อ่านข้อความไม่ได้ / ไม่มีข้อความ:\n");
            for (String name : noText) {
                sb.append("  - ").append(name).append('\n');
            }
            sb.append('\n');
        }
        if (!failed.isEmpty()) {
            sb.append("เปิดรูปไม่ได้:\n");
            for (String name : failed) {
                sb.append("  - ").append(name).append('\n');
            }
        }
        return sb.toString();
    }

    private void copyTrainedData(File dataDir) throws IOException {
        File tessDir = new File(dataDir, "tessdata");
        if (!tessDir.exists() && !tessDir.mkdirs()) {
            throw new IOException("สร้างโฟลเดอร์ tessdata ไม่ได้");
        }
        File out = new File(tessDir, LANG + ".traineddata");
        if (out.exists() && out.length() > 0) {
            return;
        }
        try (InputStream in = getAssets().open("tessdata/" + LANG + ".traineddata");
             OutputStream os = new FileOutputStream(out)) {
            byte[] buf = new byte[8192];
            int r;
            while ((r = in.read(buf)) != -1) {
                os.write(buf, 0, r);
            }
        }
    }

    private Bitmap decodeBitmap(Uri uri) {
        try {
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            try (InputStream in = getContentResolver().openInputStream(uri)) {
                BitmapFactory.decodeStream(in, null, bounds);
            }
            int sample = 1;
            while (Math.max(bounds.outWidth, bounds.outHeight) / sample > MAX_SIDE) {
                sample *= 2;
            }
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inSampleSize = sample;
            try (InputStream in = getContentResolver().openInputStream(uri)) {
                return BitmapFactory.decodeStream(in, null, opts);
            }
        } catch (Exception e) {
            return null;
        }
    }
}
