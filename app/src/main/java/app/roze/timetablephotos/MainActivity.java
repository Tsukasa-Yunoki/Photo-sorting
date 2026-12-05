package app.roze.timetablephotos;

import android.app.Activity;
import android.content.ContentResolver;
import android.content.Intent;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Matrix;
import android.graphics.Typeface;
import android.graphics.pdf.PdfDocument;
import android.media.ExifInterface;
import android.net.Uri;
import android.os.Bundle;
import android.provider.DocumentsContract;
import android.view.Gravity;
import android.view.View;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;

import org.json.JSONArray;
import org.json.JSONObject;
import java.util.concurrent.Executors;

/**
 * DCIM前提・コピー専用。
 * - 元の写真は読むだけ (移動・削除は一切しない)
 * - 授業時間内 (開始5分前〜終了+科目別延長) の写真だけをコピーする
 * - コピー済みは記録して次回スキップする
 */
public class MainActivity extends Activity {

    private static final int REQ_INPUT = 1001;
    private static final int REQ_OUTPUT = 1002;
    private static final int REQ_EXPORT_JSON = 1003;
    private static final int REQ_IMPORT_JSON = 1004;
    private static final int REQ_EXPORT_EXT_JSON = 1005;
    private static final int REQ_IMPORT_EXT_JSON = 1006;
    private static final String PREFS = "config";

    private TextView inputPathText, outputPathText, statusText, resultText;
    private ProgressBar progressBar;
    private Button btnRun;
    private final Map<String, EditText> extFields = new LinkedHashMap<>();

    private Uri inputUri, outputUri;

    // ---- 時間割 (入力式) ----
    private Timetable.Config config;
    private final android.widget.EditText[][] subjectFields =
            new android.widget.EditText[Timetable.MAX_WEEKDAYS][Timetable.MAX_PERIODS];
    private final android.widget.EditText[] periodStartFields = new android.widget.EditText[Timetable.MAX_PERIODS];
    private final android.widget.EditText[] periodEndFields = new android.widget.EditText[Timetable.MAX_PERIODS];
    private boolean suppressSatListener = false;
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private volatile boolean running = false;

    private static final class DocEntry {
        String id, name, mime;
        long lastModified, size;
    }

    // ---- PDF作成まわり ----
    private CheckBox autoPdfCheck;
    private Spinner pdfSubjectSpinner, pdfFolderSpinner, pdfLevelSpinner;
    private Button btnMakePdf, btnSharePdf;
    private TextView pdfStatusText;
    private final List<String> pdfSubjectNames = new ArrayList<>();
    private final List<String> pdfSubjectIds = new ArrayList<>();
    private static final class FolderItem {
        String name;   // 例: 2026-11-25_水曜2限 / 全部（全日付）
        String id;     // null のときは「全部」
        int count;
        @Override public String toString() {
            return id == null ? name : name + "（" + count + "枚）";
        }
    }
    private final List<FolderItem> pdfFolderItems = new ArrayList<>();
    private Uri lastPdfUri;
    private String lastPdfName;

    private interface ProgressListener { void onProgress(int done, int total); }

    private static final class PdfOutcome {
        Uri uri; long bytes; int pages; int skipped;
    }

    private static final class CountingOutputStream extends FilterOutputStream {
        long count = 0;
        CountingOutputStream(OutputStream out) { super(out); }
        @Override public void write(int b) throws IOException { out.write(b); count++; }
        @Override public void write(byte[] b, int off, int len) throws IOException {
            out.write(b, off, len); count += len;
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        // ジェスチャーナビゲーションバー / ステータスバーに内容が被らないようインセットを反映する
        View rootScroll = findViewById(R.id.rootScroll);
        final int basePad = rootScroll.getPaddingBottom();
        rootScroll.setOnApplyWindowInsetsListener((v, insets) -> {
            v.setPadding(v.getPaddingLeft(), insets.getSystemWindowInsetTop(),
                    v.getPaddingRight(), basePad + insets.getSystemWindowInsetBottom());
            return insets;
        });

        config = loadConfig();

        inputPathText = findViewById(R.id.inputPathText);
        outputPathText = findViewById(R.id.outputPathText);
        statusText = findViewById(R.id.statusText);
        resultText = findViewById(R.id.resultText);
        progressBar = findViewById(R.id.progressBar);
        btnRun = findViewById(R.id.btnRun);

        findViewById(R.id.btnPickInput).setOnClickListener(v -> pickFolder(REQ_INPUT));
        findViewById(R.id.btnPickOutput).setOnClickListener(v -> pickFolder(REQ_OUTPUT));
        btnRun.setOnClickListener(v -> runSort());

        autoPdfCheck = findViewById(R.id.autoPdfCheck);
        pdfSubjectSpinner = findViewById(R.id.pdfSubjectSpinner);
        pdfFolderSpinner = findViewById(R.id.pdfFolderSpinner);
        pdfLevelSpinner = findViewById(R.id.pdfLevelSpinner);
        btnMakePdf = findViewById(R.id.btnMakePdf);
        btnSharePdf = findViewById(R.id.btnSharePdf);
        pdfStatusText = findViewById(R.id.pdfStatusText);

        ArrayAdapter<String> levelAdapter = new ArrayAdapter<>(this,
                R.layout.spinner_item,
                new String[]{"軽い圧縮（長辺1600px）", "強めの圧縮（長辺1280px）"});
        levelAdapter.setDropDownViewResource(R.layout.spinner_dropdown_item);
        pdfLevelSpinner.setAdapter(levelAdapter);

        pdfSubjectSpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                refreshFolderSpinner();
            }
            @Override public void onNothingSelected(AdapterView<?> parent) {}
        });
        btnMakePdf.setOnClickListener(v -> runMakePdf());
        btnSharePdf.setOnClickListener(v -> shareLastPdf());

        buildTimetableFields();
        refreshTimetableFields();
        findViewById(R.id.btnSaveTimetable).setOnClickListener(v -> saveTimetableFromFields(true));
        findViewById(R.id.btnExportJson).setOnClickListener(v -> exportJson());
        findViewById(R.id.btnImportJson).setOnClickListener(v -> importJson());
        findViewById(R.id.btnClearSubjects).setOnClickListener(v -> {
            for (int d = 0; d < config.weekdayCount; d++)
                for (int pp = 0; pp < config.periodCount; pp++)
                    if (subjectFields[d][pp] != null) subjectFields[d][pp].setText("");
            saveTimetableFromFields(false);
            Toast.makeText(this, "科目を全て消しました（時限の時刻はそのまま）", Toast.LENGTH_SHORT).show();
        });
        CheckBox satCheck = findViewById(R.id.satCheck);
        satCheck.setOnCheckedChangeListener((btn, checked) -> {
            if (suppressSatListener) return;
            applyCountChange(config.periodCount, checked
                    ? (config.weekdayCount >= 7 ? 7 : 6) : 5);
        });
        CheckBox sunCheck = findViewById(R.id.sunCheck);
        sunCheck.setOnCheckedChangeListener((btn, checked) -> {
            if (suppressSatListener) return;
            applyCountChange(config.periodCount, checked ? 7 : 6);
        });
        findViewById(R.id.btnAddPeriod).setOnClickListener(v ->
                applyCountChange(Math.min(Timetable.MAX_PERIODS, config.periodCount + 1), config.weekdayCount));
        findViewById(R.id.btnRemovePeriod).setOnClickListener(v ->
                applyCountChange(Math.max(1, config.periodCount - 1), config.weekdayCount));
        // 延長設定は普段閉じておき、見出しタップで開閉する
        View extBody = findViewById(R.id.extBody);
        TextView extToggleText = findViewById(R.id.extToggleText);
        findViewById(R.id.extHeader).setOnClickListener(v -> {
            boolean open = extBody.getVisibility() != View.VISIBLE;
            extBody.setVisibility(open ? View.VISIBLE : View.GONE);
            extToggleText.setText(open ? "閉じる △" : "開く ▽");
        });
        findViewById(R.id.btnExportExtJson).setOnClickListener(v -> {
            Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType("application/json");
            i.putExtra(Intent.EXTRA_TITLE, "extensions.json");
            startActivityForResult(i, REQ_EXPORT_EXT_JSON);
        });
        findViewById(R.id.btnImportExtJson).setOnClickListener(v -> {
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType("application/json");
            startActivityForResult(i, REQ_IMPORT_EXT_JSON);
        });
        findViewById(R.id.btnResetExt).setOnClickListener(v -> {
            for (EditText f : extFields.values()) f.setText("15");
            persistConfig();
            Toast.makeText(this, "延長を全科目15分にしました", Toast.LENGTH_SHORT).show();
        });
        buildExtensionFields();
        restoreConfig();
        setupPageTabs();
    }

    // ---------- 実行 / 設定 の切替 (APK仕分け風セグメント) ----------
    private void setupPageTabs() {
        final View pageRun = findViewById(R.id.pageRun);
        final View pageSettings = findViewById(R.id.pageSettings);
        final Button tabRun = findViewById(R.id.btnTabRun);
        final Button tabSettings = findViewById(R.id.btnTabSettings);
        final View root = findViewById(R.id.rootScroll);
        View.OnClickListener showRun = v -> showPage(false, pageRun, pageSettings, tabRun, tabSettings, root);
        View.OnClickListener showSettings = v -> showPage(true, pageRun, pageSettings, tabRun, tabSettings, root);
        tabRun.setOnClickListener(showRun);
        tabSettings.setOnClickListener(showSettings);
        showPage(false, pageRun, pageSettings, tabRun, tabSettings, root);
    }

    private void showPage(boolean settings, View pageRun, View pageSettings,
                          Button tabRun, Button tabSettings, View root) {
        pageRun.setVisibility(settings ? View.GONE : View.VISIBLE);
        pageSettings.setVisibility(settings ? View.VISIBLE : View.GONE);
        tabRun.setBackground(getDrawable(settings
                ? R.drawable.bg_segment_unselected : R.drawable.bg_segment_selected));
        tabSettings.setBackground(getDrawable(settings
                ? R.drawable.bg_segment_selected : R.drawable.bg_segment_unselected));
        tabRun.setTextColor(settings ? getColor(R.color.text_main) : 0xFFFFFFFF);
        tabSettings.setTextColor(settings ? 0xFFFFFFFF : getColor(R.color.text_main));
        tabRun.setTypeface(null, settings ? Typeface.NORMAL : Typeface.BOLD);
        tabSettings.setTypeface(null, settings ? Typeface.BOLD : Typeface.NORMAL);
        if (root != null) root.scrollTo(0, 0);
    }

    private int selectedMaxDim() {
        return pdfLevelSpinner.getSelectedItemPosition() == 1 ? 1280 : 1600;
    }

    // ---------- 設定UI (科目別の延長) ----------

    private void buildExtensionFields() {
        LinearLayout container = findViewById(R.id.extContainer);
        container.removeAllViews();
        extFields.clear();
        SharedPreferences prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        for (String subject : config.uniqueSubjects()) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            rowLp.topMargin = 4;
            row.setLayoutParams(rowLp);

            TextView label = new TextView(this);
            label.setText(subject);
            label.setTextColor(getColor(R.color.text_main));
            label.setTextSize(12);
            label.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
            row.addView(label);

            EditText field = new EditText(this);
            field.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
            field.setSingleLine(true);
            field.setTextSize(12);
            field.setTextColor(getColor(R.color.text_main));
            field.setBackground(getDrawable(R.drawable.bg_field));
            field.setPadding(14, 8, 14, 8);
            int saved = prefs.getInt("ext_" + subject, Timetable.defaultExtension(subject));
            field.setText(String.valueOf(saved));
            LinearLayout.LayoutParams fLp = new LinearLayout.LayoutParams(120, LinearLayout.LayoutParams.WRAP_CONTENT);
            field.setLayoutParams(fLp);
            row.addView(field);

            TextView unit = new TextView(this);
            unit.setText(" 分");
            unit.setTextColor(getColor(R.color.text_sub));
            unit.setTextSize(12);
            row.addView(unit);

            extFields.put(subject, field);
            container.addView(row);
        }
    }

    private Map<String, Integer> readExtensions() {
        Map<String, Integer> m = new LinkedHashMap<>();
        SharedPreferences.Editor ed = getSharedPreferences(PREFS, MODE_PRIVATE).edit();
        for (Map.Entry<String, EditText> e : extFields.entrySet()) {
            int v = Timetable.defaultExtension(e.getKey());
            try {
                v = Integer.parseInt(e.getValue().getText().toString().trim());
                if (v < 0) v = 0;
                if (v > 120) v = 120;
            } catch (Exception ignored) {}
            m.put(e.getKey(), v);
            ed.putInt("ext_" + e.getKey(), v);
        }
        ed.apply();
        return m;
    }


    // ---------- 時間割: 読み込み・保存・JSON ----------

    /** 保存済みJSONがあればそれを、無ければ移行として2026年秋学期プリセットを種にする (新規は科目欄を消せば空になる) */
    /** 保存済みJSONがあればそれを、無ければまっさらな空の時間割を返す (プリセットは持たない) */
    private Timetable.Config loadConfig() {
        SharedPreferences prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        String json = prefs.getString("timetable_json", null);
        if (json != null) {
            try {
                JSONObject root = new JSONObject(json);
                Timetable.Config cfg = configFromJson(root);
                applyExtensionsJson(root, false);
                return cfg;
            } catch (Exception ignored) {}
        }
        return new Timetable.Config();
    }
    private JSONObject configToJson(Timetable.Config cfg, Map<String, Integer> extensions) throws Exception {
        JSONObject root = new JSONObject();
        root.put("version", 2);
        root.put("preMin", cfg.preMin);
        root.put("weekdayCount", cfg.weekdayCount);
        root.put("periodCount", cfg.periodCount);
        JSONArray periods = new JSONArray();
        for (int pp = 0; pp < cfg.periodCount; pp++) {
            JSONObject o = new JSONObject();
            o.put("start", Timetable.formatTime(cfg.periodStart[pp]));
            o.put("end", Timetable.formatTime(cfg.periodEnd[pp]));
            periods.put(o);
        }
        root.put("periods", periods);
        JSONArray grid = new JSONArray();
        for (int d = 0; d < cfg.weekdayCount; d++) {
            JSONArray row = new JSONArray();
            for (int pp = 0; pp < cfg.periodCount; pp++) row.put(cfg.subjects[d][pp]);
            grid.put(row);
        }
        root.put("subjects", grid);
        JSONObject extObj = new JSONObject();
        for (Map.Entry<String, Integer> e : extensions.entrySet()) extObj.put(e.getKey(), e.getValue());
        root.put("extensions", extObj);
        return root;
    }
    private Timetable.Config configFromJson(JSONObject root) throws Exception {
        Timetable.Config cfg = new Timetable.Config();
        cfg.preMin = root.optInt("preMin", 5);
        JSONArray periods = root.getJSONArray("periods");
        cfg.periodCount = Math.max(1, Math.min(Timetable.MAX_PERIODS, periods.length()));
        for (int pp = 0; pp < cfg.periodCount; pp++) {
            JSONObject o = periods.getJSONObject(pp);
            int st = Timetable.parseTime(o.getString("start"));
            int en = Timetable.parseTime(o.getString("end"));
            if (st < 0 || en < 0 || st >= en) throw new IllegalArgumentException("時限の時刻が不正です");
            cfg.periodStart[pp] = st;
            cfg.periodEnd[pp] = en;
        }
        JSONArray grid = root.getJSONArray("subjects");
        cfg.weekdayCount = Math.max(1, Math.min(Timetable.MAX_WEEKDAYS, grid.length()));
        for (int d = 0; d < cfg.weekdayCount; d++) {
            JSONArray row = grid.getJSONArray(d);
            for (int pp = 0; pp < cfg.periodCount && pp < row.length(); pp++) {
                cfg.subjects[d][pp] = row.optString(pp, "").trim();
            }
        }
        return cfg;
    }
    private void persistConfig() {
        try {
            Map<String, Integer> extMap = readExtensionsQuiet();
            JSONObject json = configToJson(config, extMap);
            SharedPreferences.Editor ed = getSharedPreferences(PREFS, MODE_PRIVATE).edit();
            ed.putString("timetable_json", json.toString());
            for (Map.Entry<String, Integer> e : extMap.entrySet()) {
                ed.putInt("ext_" + e.getKey(), e.getValue());
            }
            ed.apply();
        } catch (Exception ignored) {}
    }

    /** JSON内の extensions を保存値へ反映する。toastは任意 */
    private void applyExtensionsJson(JSONObject root, boolean toast) {
        JSONObject extObj = root.optJSONObject("extensions");
        if (extObj == null) {
            if (toast) Toast.makeText(this, "JSONに延長設定が含まれていません", Toast.LENGTH_LONG).show();
            return;
        }
        SharedPreferences.Editor ed = getSharedPreferences(PREFS, MODE_PRIVATE).edit();
        java.util.Iterator<String> it = extObj.keys();
        int n = 0;
        while (it.hasNext()) {
            String k = it.next();
            ed.putInt("ext_" + k, extObj.optInt(k, 15));
            n++;
        }
        ed.apply();
        if (toast) Toast.makeText(this, "延長の設定を読み込みました（" + n + "科目）", Toast.LENGTH_SHORT).show();
    }

    private void writeExtJsonTo(Uri uri) {
        try (OutputStream out = getContentResolver().openOutputStream(uri, "w")) {
            if (out == null) throw new IOException("open failed");
            JSONObject root = new JSONObject();
            root.put("version", 1);
            root.put("type", "photo-sorter-extensions");
            JSONObject extObj = new JSONObject();
            for (Map.Entry<String, Integer> e : readExtensions().entrySet()) extObj.put(e.getKey(), e.getValue());
            root.put("extensions", extObj);
            out.write(root.toString(2).getBytes(java.nio.charset.StandardCharsets.UTF_8));
            out.flush();
            Toast.makeText(this, "延長のJSONを書き出しました", Toast.LENGTH_SHORT).show();
        } catch (Exception e) {
            Toast.makeText(this, "書き出しに失敗: " + e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    private void readExtJsonFrom(Uri uri) {
        try (InputStream in = getContentResolver().openInputStream(uri)) {
            if (in == null) throw new IOException("open failed");
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int len;
            while ((len = in.read(buf)) > 0) bos.write(buf, 0, len);
            JSONObject root = new JSONObject(new String(bos.toByteArray(), java.nio.charset.StandardCharsets.UTF_8));
            if (root.optJSONObject("extensions") == null) {
                Toast.makeText(this, "JSONに延長設定が含まれていません", Toast.LENGTH_LONG).show();
                return;
            }
            applyExtensionsJson(root, true);
            buildExtensionFields();
            persistConfig();
        } catch (Exception e) {
            Toast.makeText(this, "読み込みに失敗: " + e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    /** 延長欄の現在値を読む (保存副作用なし版。未生成なら既定) */
    private Map<String, Integer> readExtensionsQuiet() {
        Map<String, Integer> m = new LinkedHashMap<>();
        SharedPreferences prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        for (String subj : config.uniqueSubjects()) {
            m.put(subj, prefs.getInt("ext_" + subj, Timetable.defaultExtension(subj)));
        }
        for (Map.Entry<String, EditText> e : extFields.entrySet()) {
            try { m.put(e.getKey(), Integer.parseInt(e.getValue().getText().toString().trim())); }
            catch (Exception ignored) {}
        }
        return m;
    }

    /** 時間割グリッド (横=曜日、縦=時限) と時限時刻欄を作る。数変更時は作り直す */
    private void buildTimetableFields() {
        LinearLayout grid = findViewById(R.id.ttGridContainer);
        grid.removeAllViews();
        // 見出し行: 曜日
        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        TextView corner = new TextView(this);
        corner.setLayoutParams(new LinearLayout.LayoutParams(96, LinearLayout.LayoutParams.WRAP_CONTENT));
        head.addView(corner);
        for (int d = 0; d < config.weekdayCount; d++) {
            TextView h = new TextView(this);
            h.setText(Timetable.WEEKDAY_SHORT[d]);
            h.setGravity(Gravity.CENTER);
            h.setTextColor(getColor(R.color.text_sub));
            h.setTextSize(11);
            LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
            hlp.setMarginStart(4);
            h.setLayoutParams(hlp);
            head.addView(h);
        }
        grid.addView(head);
        // 行: 時限
        for (int pp = 0; pp < config.periodCount; pp++) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            rlp.topMargin = 4;
            row.setLayoutParams(rlp);
            TextView label = new TextView(this);
            label.setText((pp + 1) + "限");
            label.setTextColor(getColor(R.color.text_main));
            label.setTextSize(12);
            label.setLayoutParams(new LinearLayout.LayoutParams(96, LinearLayout.LayoutParams.WRAP_CONTENT));
            row.addView(label);
            for (int d = 0; d < config.weekdayCount; d++) {
                EditText f = new EditText(this);
                f.setSingleLine(true);
                f.setTextSize(11);
                f.setTextColor(getColor(R.color.text_main));
                f.setBackground(getDrawable(R.drawable.bg_field));
                f.setPadding(8, 6, 8, 6);
                LinearLayout.LayoutParams flp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
                flp.setMarginStart(4);
                f.setLayoutParams(flp);
                subjectFields[d][pp] = f;
                row.addView(f);
            }
            grid.addView(row);
        }
        // 時限の時刻
        LinearLayout periodsBox = findViewById(R.id.periodContainer);
        periodsBox.removeAllViews();
        for (int pp = 0; pp < config.periodCount; pp++) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            rlp.topMargin = 4;
            row.setLayoutParams(rlp);
            TextView label = new TextView(this);
            label.setText((pp + 1) + "限");
            label.setTextColor(getColor(R.color.text_main));
            label.setTextSize(12);
            label.setLayoutParams(new LinearLayout.LayoutParams(96, LinearLayout.LayoutParams.WRAP_CONTENT));
            row.addView(label);
            periodStartFields[pp] = timeField();
            periodEndFields[pp] = timeField();
            row.addView(periodStartFields[pp]);
            TextView tilde = new TextView(this);
            tilde.setText(" 〜 ");
            tilde.setTextColor(getColor(R.color.text_sub));
            row.addView(tilde);
            row.addView(periodEndFields[pp]);
            periodsBox.addView(row);
        }
    }
    private EditText timeField() {
        EditText f = new EditText(this);
        f.setSingleLine(true);
        f.setTextSize(12);
        f.setGravity(Gravity.CENTER);
        f.setTextColor(getColor(R.color.text_main));
        f.setBackground(getDrawable(R.drawable.bg_field));
        f.setPadding(8, 6, 8, 6);
        f.setLayoutParams(new LinearLayout.LayoutParams(220, LinearLayout.LayoutParams.WRAP_CONTENT));
        return f;
    }

    private void refreshTimetableFields() {
        for (int d = 0; d < config.weekdayCount; d++)
            for (int pp = 0; pp < config.periodCount; pp++)
                if (subjectFields[d][pp] != null) subjectFields[d][pp].setText(config.subjects[d][pp]);
        for (int pp = 0; pp < config.periodCount; pp++) {
            periodStartFields[pp].setText(Timetable.formatTime(config.periodStart[pp]));
            periodEndFields[pp].setText(Timetable.formatTime(config.periodEnd[pp]));
        }
        CheckBox satCheck = findViewById(R.id.satCheck);
        if (satCheck != null) {
            suppressSatListener = true;
            satCheck.setChecked(config.weekdayCount >= 6);
            suppressSatListener = false;
        }
        CheckBox sunCheck = findViewById(R.id.sunCheck);
        if (sunCheck != null) {
            suppressSatListener = true;
            sunCheck.setChecked(config.weekdayCount >= 7);
            suppressSatListener = false;
        }
    }
    /** 欄の内容を config に取り込んで保存する。時刻が不正なら取り込まない */
    private boolean saveTimetableFromFields(boolean toast) {
        Timetable.Config next = new Timetable.Config();
        next.preMin = config.preMin;
        next.periodCount = config.periodCount;
        next.weekdayCount = config.weekdayCount;
        for (int pp = 0; pp < config.periodCount; pp++) {
            int st = Timetable.parseTime(periodStartFields[pp].getText().toString());
            int en = Timetable.parseTime(periodEndFields[pp].getText().toString());
            if (st < 0 || en < 0 || st >= en) {
                Toast.makeText(this, (pp + 1) + "限の時刻を確認してください（HH:mm、開始＜終了）", Toast.LENGTH_LONG).show();
                return false;
            }
            next.periodStart[pp] = st;
            next.periodEnd[pp] = en;
        }
        for (int d = 0; d < config.weekdayCount; d++)
            for (int pp = 0; pp < config.periodCount; pp++)
                if (subjectFields[d][pp] != null)
                    next.subjects[d][pp] = subjectFields[d][pp].getText().toString().trim();
        config = next;
        persistConfig();
        buildExtensionFields();
        if (toast) Toast.makeText(this, "時間割を保存しました", Toast.LENGTH_SHORT).show();
        return true;
    }

    /** 数の変更前に、欄の内容を検証なしで config へ拾う (不正な時刻は元の値を維持) */
    private void captureFieldsLenient() {
        for (int d = 0; d < config.weekdayCount; d++)
            for (int pp = 0; pp < config.periodCount; pp++)
                if (subjectFields[d][pp] != null)
                    config.subjects[d][pp] = subjectFields[d][pp].getText().toString().trim();
        for (int pp = 0; pp < config.periodCount; pp++) {
            if (periodStartFields[pp] == null) continue;
            int st = Timetable.parseTime(periodStartFields[pp].getText().toString());
            int en = Timetable.parseTime(periodEndFields[pp].getText().toString());
            if (st >= 0 && en >= 0 && st < en) {
                config.periodStart[pp] = st;
                config.periodEnd[pp] = en;
            }
        }
    }

    /** 時限数 / 曜日数を変えてグリッドを作り直す */
    private void applyCountChange(int newPeriods, int newWeekdays) {
        if (newPeriods == config.periodCount && newWeekdays == config.weekdayCount) return;
        captureFieldsLenient();
        config.periodCount = newPeriods;
        config.weekdayCount = newWeekdays;
        buildTimetableFields();
        refreshTimetableFields();
        persistConfig();
        buildExtensionFields();
    }
    private void exportJson() {
        if (!saveTimetableFromFields(false)) return;
        Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("application/json");
        i.putExtra(Intent.EXTRA_TITLE, "timetable.json");
        startActivityForResult(i, REQ_EXPORT_JSON);
    }

    private void importJson() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("application/json");
        startActivityForResult(i, REQ_IMPORT_JSON);
    }

    private void writeJsonTo(Uri uri) {
        try (OutputStream out = getContentResolver().openOutputStream(uri, "w")) {
            if (out == null) throw new IOException("open failed");
            JSONObject json = configToJson(config, readExtensions());
            out.write(json.toString(2).getBytes(java.nio.charset.StandardCharsets.UTF_8));
            out.flush();
            Toast.makeText(this, "JSONを書き出しました", Toast.LENGTH_SHORT).show();
        } catch (Exception e) {
            Toast.makeText(this, "書き出しに失敗: " + e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    private void readJsonFrom(Uri uri) {
        try (InputStream in = getContentResolver().openInputStream(uri)) {
            if (in == null) throw new IOException("open failed");
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int len;
            while ((len = in.read(buf)) > 0) bos.write(buf, 0, len);
            JSONObject root = new JSONObject(new String(bos.toByteArray(), java.nio.charset.StandardCharsets.UTF_8));
            Timetable.Config next = configFromJson(root);
            config = next;
            // 延長もJSONから取り込む
            applyExtensionsJson(root, false);
            persistConfig();
            buildTimetableFields();
            refreshTimetableFields();
            buildExtensionFields();
            Toast.makeText(this, "JSONを読み込みました", Toast.LENGTH_SHORT).show();
        } catch (Exception e) {
            Toast.makeText(this, "読み込みに失敗: " + e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    // ---------- フォルダ選択 (SAF) ----------

    private void pickFolder(int req) {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        startActivityForResult(i, req);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (resultCode != RESULT_OK || data == null || data.getData() == null) return;
        Uri uri = data.getData();
        if (requestCode == REQ_EXPORT_JSON) { writeJsonTo(uri); return; }
        if (requestCode == REQ_IMPORT_JSON) { readJsonFrom(uri); return; }
        if (requestCode == REQ_EXPORT_EXT_JSON) { writeExtJsonTo(uri); return; }
        if (requestCode == REQ_IMPORT_EXT_JSON) { readExtJsonFrom(uri); return; }
        try {
            if (requestCode == REQ_INPUT) {
                // 入力は読み取りだけを保持する (元写真を触らない設計)
                getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
                inputUri = uri;
                inputPathText.setText(displayNameOf(uri));
                getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString("input_uri", uri.toString()).apply();
            } else if (requestCode == REQ_OUTPUT) {
                getContentResolver().takePersistableUriPermission(uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
                outputUri = uri;
                outputPathText.setText(displayNameOf(uri));
                getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString("output_uri", uri.toString()).apply();
            }
        } catch (Exception e) {
            Toast.makeText(this, "フォルダの許可を保持できませんでした: " + e.getMessage(), Toast.LENGTH_LONG).show();
        }
        updateStatusReady();
        if (requestCode == REQ_OUTPUT) refreshPdfLists();
    }

    private void restoreConfig() {
        SharedPreferences prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        String in = prefs.getString("input_uri", null);
        String out = prefs.getString("output_uri", null);
        if (in != null) { inputUri = Uri.parse(in); inputPathText.setText(displayNameOf(inputUri)); }
        if (out != null) { outputUri = Uri.parse(out); outputPathText.setText(displayNameOf(outputUri)); }
        updateStatusReady();
        refreshPdfLists();
    }

    private void updateStatusReady() {
        if (inputUri != null && outputUri != null) {
            statusText.setText("準備OK。「振り分けを実行」を押してください");
        } else {
            statusText.setText("フォルダを2つ選んでください");
        }
    }

    private String displayNameOf(Uri treeUri) {
        try {
            String docId = DocumentsContract.getTreeDocumentId(treeUri);
            Uri docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId);
            try (Cursor c = getContentResolver().query(docUri,
                    new String[]{DocumentsContract.Document.COLUMN_DISPLAY_NAME}, null, null, null)) {
                if (c != null && c.moveToFirst()) {
                    String n = c.getString(0);
                    if (n != null && !n.isEmpty()) return n + "  (" + docId + ")";
                }
            }
            return docId;
        } catch (Exception e) {
            return treeUri.toString();
        }
    }

    // ---------- SAF フォルダ走査 ----------

    private List<DocEntry> listChildren(Uri treeUri, String parentDocId) {
        List<DocEntry> out = new ArrayList<>();
        Uri childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId);
        String[] proj = {
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
                DocumentsContract.Document.COLUMN_LAST_MODIFIED,
                DocumentsContract.Document.COLUMN_SIZE,
        };
        try (Cursor c = getContentResolver().query(childrenUri, proj, null, null, null)) {
            if (c == null) return out;
            while (c.moveToNext()) {
                DocEntry e = new DocEntry();
                e.id = c.getString(0);
                e.name = c.getString(1);
                e.mime = c.getString(2);
                e.lastModified = c.isNull(3) ? -1 : c.getLong(3);
                e.size = c.isNull(4) ? -1 : c.getLong(4);
                if (e.id != null && e.name != null && e.mime != null) out.add(e);
            }
        } catch (Exception ignored) {}
        return out;
    }

    /** 出力側でフォルダを探す/作る。戻り値は docId、失敗時 null */
    private String ensureFolder(Uri treeUri, String parentDocId, String name) {
        for (DocEntry e : listChildren(treeUri, parentDocId)) {
            if (DocumentsContract.Document.MIME_TYPE_DIR.equals(e.mime) && name.equals(e.name)) return e.id;
        }
        try {
            Uri parentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, parentDocId);
            Uri created = DocumentsContract.createDocument(getContentResolver(), parentUri,
                    DocumentsContract.Document.MIME_TYPE_DIR, name);
            if (created != null) return DocumentsContract.getDocumentId(created);
        } catch (Exception ignored) {}
        return null;
    }

    private Set<String> fileNamesIn(Uri treeUri, String folderDocId) {
        Set<String> names = new HashSet<>();
        for (DocEntry e : listChildren(treeUri, folderDocId)) names.add(e.name);
        return names;
    }

    // ---------- PDF: 一覧の読み込み ----------

    private void refreshPdfLists() {
        if (pdfSubjectSpinner == null) return;
        String prevSubject = null;
        int sel = pdfSubjectSpinner.getSelectedItemPosition();
        if (sel >= 0 && sel < pdfSubjectNames.size()) prevSubject = pdfSubjectNames.get(sel);

        pdfSubjectNames.clear();
        pdfSubjectIds.clear();
        if (outputUri != null) {
            try {
                String rootId = DocumentsContract.getTreeDocumentId(outputUri);
                List<DocEntry> dirs = new ArrayList<>();
                for (DocEntry e : listChildren(outputUri, rootId)) {
                    if (DocumentsContract.Document.MIME_TYPE_DIR.equals(e.mime)
                            && !"PDF".equals(e.name) && !e.name.startsWith("_")) dirs.add(e);
                }
                Collections.sort(dirs, (a, b) -> a.name.compareTo(b.name));
                for (DocEntry e : dirs) { pdfSubjectNames.add(e.name); pdfSubjectIds.add(e.id); }
            } catch (Exception ignored) {}
        }
        ArrayAdapter<String> adapter = new ArrayAdapter<>(this,
                R.layout.spinner_item, pdfSubjectNames);
        adapter.setDropDownViewResource(R.layout.spinner_dropdown_item);
        pdfSubjectSpinner.setAdapter(adapter);
        if (prevSubject != null) {
            int idx = pdfSubjectNames.indexOf(prevSubject);
            if (idx >= 0) pdfSubjectSpinner.setSelection(idx);
        }
        refreshFolderSpinner();
        pdfStatusText.setText(pdfSubjectNames.isEmpty()
                ? "振り分け済みの科目フォルダがまだありません"
                : "科目と日付を選んで「PDFを作成」を押してください");
    }

    private void refreshFolderSpinner() {
        pdfFolderItems.clear();
        int sel = pdfSubjectSpinner.getSelectedItemPosition();
        if (outputUri != null && sel >= 0 && sel < pdfSubjectIds.size()) {
            List<FolderItem> folders = new ArrayList<>();
            int total = 0;
            for (DocEntry e : listChildren(outputUri, pdfSubjectIds.get(sel))) {
                if (!DocumentsContract.Document.MIME_TYPE_DIR.equals(e.mime)) continue;
                FolderItem fi = new FolderItem();
                fi.name = e.name;
                fi.id = e.id;
                int cnt = 0;
                for (DocEntry f : listChildren(outputUri, e.id)) {
                    if (f.mime != null && f.mime.startsWith("image/")) cnt++;
                }
                fi.count = cnt;
                total += cnt;
                if (cnt > 0) folders.add(fi);
            }
            Collections.sort(folders, (a, b) -> a.name.compareTo(b.name));
            FolderItem all = new FolderItem();
            all.name = "全部（全日付）";
            all.id = null;
            all.count = total;
            pdfFolderItems.add(all);
            pdfFolderItems.addAll(folders);
        }
        ArrayAdapter<FolderItem> adapter = new ArrayAdapter<>(this,
                R.layout.spinner_item, pdfFolderItems);
        adapter.setDropDownViewResource(R.layout.spinner_dropdown_item);
        pdfFolderSpinner.setAdapter(adapter);
    }

    /** フォルダ内の画像を名前順 (≒撮影順) に集める */
    private List<String> imageDocIdsIn(Uri treeUri, String folderDocId) {
        List<DocEntry> imgs = new ArrayList<>();
        for (DocEntry e : listChildren(treeUri, folderDocId)) {
            if (e.mime != null && e.mime.startsWith("image/")) imgs.add(e);
        }
        Collections.sort(imgs, (a, b) -> a.name.compareTo(b.name));
        List<String> ids = new ArrayList<>();
        for (DocEntry e : imgs) ids.add(e.id);
        return ids;
    }

    // ---------- PDF: 生成 ----------

    private Bitmap loadScaledBitmap(Uri treeUri, String docId, int maxDim) {
        Uri docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId);
        ContentResolver resolver = getContentResolver();

        int orientation = ExifInterface.ORIENTATION_NORMAL;
        try (InputStream in = resolver.openInputStream(docUri)) {
            if (in != null) {
                ExifInterface exif = new ExifInterface(in);
                orientation = exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL);
            }
        } catch (Exception ignored) {}

        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        try (InputStream in = resolver.openInputStream(docUri)) {
            if (in != null) BitmapFactory.decodeStream(in, null, bounds);
        } catch (Exception ignored) {}
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null;

        int longest = Math.max(bounds.outWidth, bounds.outHeight);
        int sample = 1;
        while (longest / (sample * 2) >= maxDim) sample *= 2;

        BitmapFactory.Options opts = new BitmapFactory.Options();
        opts.inSampleSize = sample;
        Bitmap bmp = null;
        try (InputStream in = resolver.openInputStream(docUri)) {
            if (in != null) bmp = BitmapFactory.decodeStream(in, null, opts);
        } catch (Exception ignored) {}
        if (bmp == null) return null;

        int m = Math.max(bmp.getWidth(), bmp.getHeight());
        if (m > maxDim) {
            float ratio = (float) maxDim / m;
            Bitmap scaled = Bitmap.createScaledBitmap(bmp,
                    Math.round(bmp.getWidth() * ratio), Math.round(bmp.getHeight() * ratio), true);
            if (scaled != bmp) { bmp.recycle(); bmp = scaled; }
        }

        Matrix matrix = new Matrix();
        switch (orientation) {
            case ExifInterface.ORIENTATION_ROTATE_90: matrix.postRotate(90); break;
            case ExifInterface.ORIENTATION_ROTATE_180: matrix.postRotate(180); break;
            case ExifInterface.ORIENTATION_ROTATE_270: matrix.postRotate(270); break;
            case ExifInterface.ORIENTATION_FLIP_HORIZONTAL: matrix.postScale(-1, 1); break;
            case ExifInterface.ORIENTATION_FLIP_VERTICAL: matrix.postScale(1, -1); break;
            case ExifInterface.ORIENTATION_TRANSPOSE: matrix.postRotate(90); matrix.postScale(-1, 1); break;
            case ExifInterface.ORIENTATION_TRANSVERSE: matrix.postRotate(270); matrix.postScale(-1, 1); break;
            default: break;
        }
        if (!matrix.isIdentity()) {
            Bitmap rotated = Bitmap.createBitmap(bmp, 0, 0, bmp.getWidth(), bmp.getHeight(), matrix, true);
            if (rotated != bmp) { bmp.recycle(); bmp = rotated; }
        }
        return bmp;
    }

    /** 出力ツリーの PDF フォルダに outName でPDFを作る。同名があれば作り直す。 */
    private PdfOutcome makePdf(Uri treeUri, String rootId, String outName,
                               List<String> sourceDocIds, int maxDim, ProgressListener progress) {
        ContentResolver resolver = getContentResolver();
        String pdfFolderId = ensureFolder(treeUri, rootId, "PDF");
        if (pdfFolderId == null) return null;

        // 同名PDFがあれば消してから作り直す (内容を最新に保つ)
        for (DocEntry e : listChildren(treeUri, pdfFolderId)) {
            if (outName.equals(e.name) && !DocumentsContract.Document.MIME_TYPE_DIR.equals(e.mime)) {
                try {
                    DocumentsContract.deleteDocument(resolver,
                            DocumentsContract.buildDocumentUriUsingTree(treeUri, e.id));
                } catch (Exception ignored) {}
            }
        }

        Uri destUri;
        try {
            destUri = DocumentsContract.createDocument(resolver,
                    DocumentsContract.buildDocumentUriUsingTree(treeUri, pdfFolderId),
                    "application/pdf", outName);
        } catch (Exception e) {
            return null;
        }
        if (destUri == null) return null;

        PdfOutcome outcome = new PdfOutcome();
        outcome.uri = destUri;
        PdfDocument doc = new PdfDocument();
        try (CountingOutputStream out = new CountingOutputStream(resolver.openOutputStream(destUri, "w"))) {
            if (out == null) throw new IOException("openOutputStream failed");
            int page = 0;
            int done = 0;
            for (String docId : sourceDocIds) {
                done++;
                Bitmap bmp = loadScaledBitmap(treeUri, docId, maxDim);
                if (bmp == null) { outcome.skipped++; }
                else {
                    PdfDocument.PageInfo info = new PdfDocument.PageInfo.Builder(
                            bmp.getWidth(), bmp.getHeight(), page).create();
                    PdfDocument.Page p = doc.startPage(info);
                    p.getCanvas().drawBitmap(bmp, 0, 0, null);
                    doc.finishPage(p);
                    bmp.recycle();
                    page++;
                }
                if (progress != null) progress.onProgress(done, sourceDocIds.size());
            }
            if (page == 0) throw new IOException("no pages");
            doc.writeTo(out);
            out.flush();
            outcome.bytes = out.count;
            outcome.pages = page;
        } catch (Exception e) {
            try { DocumentsContract.deleteDocument(resolver, destUri); } catch (Exception ignored) {}
            return null;
        } finally {
            doc.close();
        }
        return outcome;
    }

    private String formatBytes(long bytes) {
        if (bytes >= 1024 * 1024) return String.format(Locale.US, "%.1f MB", bytes / 1048576.0);
        return String.format(Locale.US, "%.0f KB", bytes / 1024.0);
    }

    // ---------- PDF: 手動作成と共有 ----------

    private void runMakePdf() {
        if (running) return;
        if (outputUri == null) {
            Toast.makeText(this, "先に振り分け先フォルダを選んでください", Toast.LENGTH_SHORT).show();
            return;
        }
        int sSel = pdfSubjectSpinner.getSelectedItemPosition();
        int fSel = pdfFolderSpinner.getSelectedItemPosition();
        if (sSel < 0 || sSel >= pdfSubjectNames.size() || fSel < 0 || fSel >= pdfFolderItems.size()) {
            Toast.makeText(this, "科目と日付を選んでください", Toast.LENGTH_SHORT).show();
            return;
        }
        final String subject = pdfSubjectNames.get(sSel);
        final FolderItem folder = pdfFolderItems.get(fSel);
        final List<FolderItem> allFolders = new ArrayList<>(pdfFolderItems);
        final int maxDim = selectedMaxDim();
        final Uri outUri = outputUri;

        running = true;
        btnMakePdf.setEnabled(false);
        btnRun.setEnabled(false);
        pdfStatusText.setText("PDFを作成中…");

        executor.execute(() -> {
            PdfOutcome outcome = null;
            String outName;
            String fatal = null;
            try {
                String rootId = DocumentsContract.getTreeDocumentId(outUri);
                List<String> sources = new ArrayList<>();
                if (folder.id == null) {
                    outName = subject + "_全部.pdf";
                    for (FolderItem fi : allFolders) {
                        if (fi.id != null) sources.addAll(imageDocIdsIn(outUri, fi.id));
                    }
                } else {
                    outName = subject + "_" + folder.name + ".pdf";
                    sources.addAll(imageDocIdsIn(outUri, folder.id));
                }
                final String fOutName = outName;
                outcome = makePdf(outUri, rootId, outName, sources, maxDim,
                        (done, total) -> runOnUiThread(() ->
                                pdfStatusText.setText("PDFを作成中… " + done + " / " + total + " 枚")));
                if (outcome == null) fatal = "PDFを作れませんでした";
                final PdfOutcome fOutcome = outcome;
                final String fFatal = fatal;
                runOnUiThread(() -> {
                    running = false;
                    btnMakePdf.setEnabled(true);
                    btnRun.setEnabled(true);
                    if (fOutcome != null) {
                        lastPdfUri = fOutcome.uri;
                        lastPdfName = fOutName;
                        btnSharePdf.setEnabled(true);
                        pdfStatusText.setText("作りました: " + fOutName + "（" + fOutcome.pages + "ページ, "
                                + formatBytes(fOutcome.bytes) + "）\n振り分け先の PDF フォルダに入っています");
                    } else {
                        pdfStatusText.setText("失敗: " + (fFatal != null ? fFatal : "不明なエラー"));
                    }
                });
            } catch (Exception e) {
                final String msg = e.getMessage();
                runOnUiThread(() -> {
                    running = false;
                    btnMakePdf.setEnabled(true);
                    btnRun.setEnabled(true);
                    pdfStatusText.setText("失敗: " + msg);
                });
            }
        });
    }

    private void shareLastPdf() {
        if (lastPdfUri == null) return;
        Intent i = new Intent(Intent.ACTION_SEND);
        i.setType("application/pdf");
        i.putExtra(Intent.EXTRA_STREAM, lastPdfUri);
        i.putExtra(Intent.EXTRA_SUBJECT, lastPdfName != null ? lastPdfName : "写真PDF");
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        startActivity(Intent.createChooser(i, "PDFを共有"));
    }

    // ---------- 撮影時刻 ----------

    private Calendar photoCalendar(Uri treeUri, DocEntry e) {
        // まず Exif
        Uri docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, e.id);
        try (InputStream in = getContentResolver().openInputStream(docUri)) {
            if (in != null) {
                ExifInterface exif = new ExifInterface(in);
                String s = exif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL);
                if (s == null) s = exif.getAttribute(ExifInterface.TAG_DATETIME);
                if (s != null) {
                    SimpleDateFormat fmt = new SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US);
                    fmt.setLenient(false);
                    Calendar cal = Calendar.getInstance();
                    cal.setTime(fmt.parse(s));
                    return cal;
                }
            }
        } catch (Exception ignored) {}
        // Exifが無ければ更新時刻で代用 (スクショ等)
        if (e.lastModified > 0) {
            Calendar cal = Calendar.getInstance();
            cal.setTimeInMillis(e.lastModified);
            return cal;
        }
        return null;
    }

    // ---------- 実行 ----------

    private void runSort() {
        if (running) return;
        if (inputUri == null || outputUri == null) {
            Toast.makeText(this, "先に入力と出力のフォルダを選んでください", Toast.LENGTH_SHORT).show();
            return;
        }
        final Map<String, Integer> ext = readExtensions();
        final Timetable.Config cfgSnapshot = config;
        final boolean autoPdf = autoPdfCheck.isChecked();
        final int maxDim = selectedMaxDim();
        final Uri inUri = inputUri, outUri = outputUri;
        running = true;
        btnRun.setEnabled(false);
        progressBar.setProgress(0);
        statusText.setText("走査中…");
        resultText.setText("処理中…");

        executor.execute(() -> {
            ContentResolver resolver = getContentResolver();
            SharedPreferences prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
            Set<String> processed = new HashSet<>(prefs.getStringSet("processed", new HashSet<>()));

            int copied = 0, skipTime = 0, skipDone = 0, skipNoTime = 0, errors = 0;
            Map<String, Integer> perSubject = new LinkedHashMap<>();
            Map<String, String[]> touched = new LinkedHashMap<>(); // cacheKey -> {科目, 日付フォルダ名, docId}
            List<String> pdfSummaries = new ArrayList<>();
            Uri autoLastUri = null;
            String autoLastName = null;
            String fatal = null;

            try {
                String rootId = DocumentsContract.getTreeDocumentId(inUri);
                // DCIMが選ばれたら Camera 直下を対象にする
                String targetParent = rootId;
                for (DocEntry e : listChildren(inUri, rootId)) {
                    if (DocumentsContract.Document.MIME_TYPE_DIR.equals(e.mime) && "Camera".equalsIgnoreCase(e.name)) {
                        targetParent = e.id;
                        break;
                    }
                }
                List<DocEntry> photos = new ArrayList<>();
                for (DocEntry e : listChildren(inUri, targetParent)) {
                    if (e.mime != null && e.mime.startsWith("image/")) photos.add(e);
                }
                final int total = photos.size();
                runOnUiThread(() -> progressBar.setMax(Math.max(total, 1)));

                String outRootId = DocumentsContract.getTreeDocumentId(outUri);
                Map<String, String> folderCache = new HashMap<>();   // "科目" or "科目/日付" -> docId
                Map<String, Set<String>> namesCache = new HashMap<>();

                int done = 0;
                for (DocEntry e : photos) {
                    done++;
                    final int d = done;
                    runOnUiThread(() -> {
                        progressBar.setProgress(d);
                        statusText.setText("処理中 " + d + " / " + total);
                    });

                    String key = e.id + "|" + e.size + "|" + e.lastModified;
                    if (processed.contains(key)) { skipDone++; continue; }

                    Calendar cal = photoCalendar(inUri, e);
                    if (cal == null) { skipNoTime++; continue; }
                    Timetable.Result r = Timetable.classify(cal, cfgSnapshot, ext);
                    if (r == null) { skipTime++; continue; }

                    // 出力フォルダ: 科目 / 日付_曜日・時限
                    String subjectId = folderCache.get(r.subject);
                    if (subjectId == null) {
                        subjectId = ensureFolder(outUri, outRootId, r.subject);
                        if (subjectId == null) { errors++; continue; }
                        folderCache.put(r.subject, subjectId);
                    }
                    String dateStr = new SimpleDateFormat("yyyy-MM-dd", Locale.US).format(cal.getTime());
                    String subName = dateStr + "_" + Timetable.WEEKDAY_JA[r.weekdayIndex] + r.period + "限";
                    String cacheKey = r.subject + "/" + subName;
                    String subId = folderCache.get(cacheKey);
                    if (subId == null) {
                        subId = ensureFolder(outUri, subjectId, subName);
                        if (subId == null) { errors++; continue; }
                        folderCache.put(cacheKey, subId);
                    }
                    Set<String> names = namesCache.get(cacheKey);
                    if (names == null) {
                        names = fileNamesIn(outUri, subId);
                        namesCache.put(cacheKey, names);
                    }
                    if (names.contains(e.name)) {
                        processed.add(key); // 既にコピーがある
                        skipDone++;
                        continue;
                    }

                    // コピー (元は読むだけ)
                    Uri srcUri = DocumentsContract.buildDocumentUriUsingTree(inUri, e.id);
                    Uri parentUri = DocumentsContract.buildDocumentUriUsingTree(outUri, subId);
                    Uri destUri = null;
                    try {
                        destUri = DocumentsContract.createDocument(resolver, parentUri, e.mime, e.name);
                        if (destUri == null) throw new IllegalStateException("createDocument returned null");
                        try (InputStream in = resolver.openInputStream(srcUri);
                             OutputStream out = resolver.openOutputStream(destUri, "w")) {
                            if (in == null || out == null) throw new IllegalStateException("stream open failed");
                            byte[] buf = new byte[64 * 1024];
                            int len;
                            while ((len = in.read(buf)) > 0) out.write(buf, 0, len);
                            out.flush();
                        }
                        copied++;
                        perSubject.merge(r.subject, 1, Integer::sum);
                        names.add(e.name);
                        processed.add(key);
                        touched.put(cacheKey, new String[]{r.subject, subName, subId});
                    } catch (Exception ex) {
                        errors++;
                        if (destUri != null) {
                            try { DocumentsContract.deleteDocument(resolver, destUri); } catch (Exception ignored) {}
                        }
                    }
                }
                prefs.edit().putStringSet("processed", processed).apply();

                // 振り分けと同時にPDFも作る (今回コピーが増えたフォルダだけ、そのフォルダ全体で作り直す)
                if (autoPdf && !touched.isEmpty()) {
                    runOnUiThread(() -> statusText.setText("PDFを作成中…"));
                    for (String[] t : touched.values()) {
                        String pdfName = t[0] + "_" + t[1] + ".pdf";
                        List<String> sources = imageDocIdsIn(outUri, t[2]);
                        PdfOutcome oc = makePdf(outUri, outRootId, pdfName, sources, maxDim, null);
                        if (oc != null) {
                            pdfSummaries.add(pdfName + "（" + oc.pages + "ページ, " + formatBytes(oc.bytes) + "）");
                            autoLastUri = oc.uri;
                            autoLastName = pdfName;
                        } else {
                            pdfSummaries.add(pdfName + "（作成に失敗）");
                        }
                    }
                }
            } catch (Exception ex) {
                fatal = ex.getMessage();
            }

            final int fCopied = copied, fSkipTime = skipTime, fSkipDone = skipDone,
                    fSkipNoTime = skipNoTime, fErrors = errors;
            final Map<String, Integer> fPer = perSubject;
            final List<String> fPdfSummaries = pdfSummaries;
            final Uri fAutoUri = autoLastUri;
            final String fAutoName = autoLastName;
            final String fFatal = fatal;
            runOnUiThread(() -> {
                running = false;
                btnRun.setEnabled(true);
                if (fFatal != null) {
                    statusText.setText("エラーで止まりました");
                    resultText.setText("エラー: " + fFatal + "\nフォルダの許可が切れている場合は、選び直してください。");
                    return;
                }
                statusText.setText("完了");
                StringBuilder sb = new StringBuilder();
                sb.append("コピー: ").append(fCopied).append(" 件\n");
                for (Map.Entry<String, Integer> en : fPer.entrySet()) {
                    sb.append("・").append(en.getKey()).append(": ").append(en.getValue()).append(" 件\n");
                }
                sb.append("対象外 (授業時間外): ").append(fSkipTime).append(" 件\n");
                sb.append("コピー済みでスキップ: ").append(fSkipDone).append(" 件\n");
                if (fSkipNoTime > 0) sb.append("時刻が取れずスキップ: ").append(fSkipNoTime).append(" 件\n");
                if (fErrors > 0) sb.append("エラー: ").append(fErrors).append(" 件\n");
                if (!fPdfSummaries.isEmpty()) {
                    sb.append("\n作ったPDF (振り分け先の PDF フォルダ):\n");
                    for (String s : fPdfSummaries) sb.append("・").append(s).append("\n");
                    if (fAutoUri != null) {
                        lastPdfUri = fAutoUri;
                        lastPdfName = fAutoName;
                        btnSharePdf.setEnabled(true);
                    }
                }
                sb.append("\n元の写真は変更していません。");
                resultText.setText(sb.toString());
                refreshPdfLists();
            });
        });
    }
}
