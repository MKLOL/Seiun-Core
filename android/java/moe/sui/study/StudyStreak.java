package moe.sui.study;

import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.SortedMap;

/** JNI methods are linked into the host's native library. */
public final class StudyStreak {
    public final int current, longest, goalDays;
    public final long todayMs;
    public final Set<String> qualified = new HashSet<>();

    public StudyStreak(SortedMap<String, Long> activity, String today, long goalMs, String history) {
        int[] days = new int[activity.size()];
        long[] millis = new long[days.length];
        int i = 0;
        for (Map.Entry<String, Long> entry : activity.entrySet()) {
            days[i] = key(entry.getKey());
            millis[i++] = entry.getValue();
        }
        int[] result = summarize(days, millis, key(today), goalMs, history);
        current = result[0];
        longest = result[1];
        goalDays = result[2];
        i = 3;
        for (String date : activity.keySet()) if (result[i++] != 0) qualified.add(date);
        Long active = activity.get(today);
        todayMs = active == null ? 0 : active;
    }

    public static String edit(String history, String day, int oldMinutes, int newMinutes, long stamp) {
        return editGoal(history, key(day), oldMinutes, newMinutes, stamp);
    }

    private static int key(String date) {
        if (date.length() != 10) return -1;
        try { return Integer.parseInt(date.replace("-", "")); }
        catch (NumberFormatException invalid) { return -1; }
    }
    private static native String editGoal(String history, int day, int oldMinutes, int newMinutes, long stamp);
    private static native int[] summarize(int[] days, long[] millis, int today, long goalMs, String history);
}
