package app.roze.timetablephotos;

import java.util.ArrayList;
import java.util.Calendar;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 時刻 -> 科目 の判定。時間割は固定ではなく Config (利用者が入力し、JSONで出し入れできる) で持つ。
 * 枠は最大で月〜日の7曜日 × 12時限まで広げられる (実際に使う数は Config の periodCount / weekdayCount)。
 * アプリ内に特定の時間割プリセットは持たない。
 */
public final class Timetable {

    public static final int MAX_PERIODS = 12;
    public static final int MAX_WEEKDAYS = 7; // 月〜日
    public static final int DEFAULT_PERIODS = 5;
    public static final int DEFAULT_WEEKDAYS = 5; // 月〜金

    static final String[] WEEKDAY_JA = {"月曜", "火曜", "水曜", "木曜", "金曜", "土曜", "日曜"};
    static final String[] WEEKDAY_SHORT = {"月", "火", "水", "木", "金", "土", "日"};

    public static final class Config {
        public int periodCount = DEFAULT_PERIODS;
        public int weekdayCount = DEFAULT_WEEKDAYS;
        public final int[] periodStart = new int[MAX_PERIODS];
        public final int[] periodEnd = new int[MAX_PERIODS];
        /** [曜日(月=0..日=6)][時限(1限=0..)]、空文字は授業なし */
        public final String[][] subjects = new String[MAX_WEEKDAYS][MAX_PERIODS];
        public int preMin = 5;

        public Config() {
            // 枠だけの既定時刻 (多くの大学で近い形)。科目は空。
            int[][] def = {
                    {9 * 60 + 30, 11 * 60}, {11 * 60 + 15, 12 * 60 + 45},
                    {13 * 60 + 35, 15 * 60 + 5}, {15 * 60 + 20, 16 * 60 + 50},
                    {17 * 60 + 5, 18 * 60 + 35}, {18 * 60 + 50, 20 * 60 + 20},
                    {20 * 60 + 35, 22 * 60 + 5}, {22 * 60 + 20, 23 * 60 + 50},
            };
            for (int p = 0; p < MAX_PERIODS; p++) {
                if (p < def.length) {
                    periodStart[p] = def[p][0];
                    periodEnd[p] = def[p][1];
                } else {
                    // 9限以降の仮時刻 (利用者が時刻欄で直す前提)
                    periodStart[p] = 9 * 60;
                    periodEnd[p] = 10 * 60;
                }
                for (int d = 0; d < MAX_WEEKDAYS; d++) subjects[d][p] = "";
            }
        }

        /** 記入された科目を出現順 (曜日→時限) に重複なく返す */
        public List<String> uniqueSubjects() {
            List<String> out = new ArrayList<>();
            for (int d = 0; d < weekdayCount; d++) {
                for (int p = 0; p < periodCount; p++) {
                    String s = subjects[d][p] == null ? "" : subjects[d][p].trim();
                    if (!s.isEmpty() && !out.contains(s)) out.add(s);
                }
            }
            return out;
        }
    }

    /** 新規科目の延長の既定値 (分) */
    static int defaultExtension(String subject) {
        return 15;
    }

    public static String formatTime(int minuteOfDay) {
        return String.format(Locale.US, "%02d:%02d", minuteOfDay / 60, minuteOfDay % 60);
    }

    /** "H:mm" / "HH:mm" を分に変換。読めなければ -1 */
    public static int parseTime(String text) {
        if (text == null) return -1;
        String[] parts = text.trim().split(":");
        if (parts.length != 2) return -1;
        try {
            int h = Integer.parseInt(parts[0].trim());
            int m = Integer.parseInt(parts[1].trim());
            if (h < 0 || h > 23 || m < 0 || m > 59) return -1;
            return h * 60 + m;
        } catch (Exception e) {
            return -1;
        }
    }

    public static final class Result {
        public final String subject;
        public final int period;       // 1始まり
        public final int weekdayIndex; // 月=0
        Result(String subject, int period, int weekdayIndex) {
            this.subject = subject;
            this.period = period;
            this.weekdayIndex = weekdayIndex;
        }
    }

    /** Calendar.DAY_OF_WEEK -> 月=0..日=6 */
    static int weekdayIndex(Calendar cal) {
        switch (cal.get(Calendar.DAY_OF_WEEK)) {
            case Calendar.MONDAY: return 0;
            case Calendar.TUESDAY: return 1;
            case Calendar.WEDNESDAY: return 2;
            case Calendar.THURSDAY: return 3;
            case Calendar.FRIDAY: return 4;
            case Calendar.SATURDAY: return 5;
            default: return 6; // SUNDAY
        }
    }

    /**
     * 判定順: ①時限内 ②終了後の延長 (次の時限開始までで打ち切り) ③開始前 preMin 分。
     * どれにも入らなければ null (= 大きく時間外なのでコピーしない)。
     */
    static Result classify(Calendar cal, Config cfg, Map<String, Integer> ext) {
        int wd = weekdayIndex(cal);
        if (wd >= cfg.weekdayCount) return null; // 設定した曜日以外 (土曜OFF時の土曜、日曜) は授業なし
        int minute = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE);

        for (int p = 0; p < cfg.periodCount; p++) {
            String s = cfg.subjects[wd][p].trim();
            if (s.isEmpty()) continue;
            if (minute >= cfg.periodStart[p] && minute <= cfg.periodEnd[p]) {
                return new Result(s, p + 1, wd);
            }
        }
        for (int p = 0; p < cfg.periodCount; p++) {
            String s = cfg.subjects[wd][p].trim();
            if (s.isEmpty()) continue;
            int extMin = ext.getOrDefault(s, defaultExtension(s));
            int end = cfg.periodEnd[p] + extMin;
            if (p + 1 < cfg.periodCount) end = Math.min(end, cfg.periodStart[p + 1] - 1);
            if (minute > cfg.periodEnd[p] && minute <= end) {
                return new Result(s, p + 1, wd);
            }
        }
        for (int p = 0; p < cfg.periodCount; p++) {
            String s = cfg.subjects[wd][p].trim();
            if (s.isEmpty()) continue;
            if (minute >= cfg.periodStart[p] - cfg.preMin && minute < cfg.periodStart[p]) {
                return new Result(s, p + 1, wd);
            }
        }
        return null;
    }

    private Timetable() {}
}
