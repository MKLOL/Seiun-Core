#include "sui_study.h"
#include <algorithm>
#include <limits>
#include <map>
#include <memory>
#include <sstream>
#include <string>
#include <locale>

namespace {
struct Change { int minutes; int64_t stamp; };
int daysInMonth(int year, int month) {
    static const int lengths[] = {31,28,31,30,31,30,31,31,30,31,30,31};
    return lengths[month - 1] + (month == 2 && year % 4 == 0 && (year % 100 != 0 || year % 400 == 0));
}
bool validDay(int key) {
    int year = key / 10000, month = key / 100 % 100, day = key % 100;
    return year >= 1 && year <= 9999 && month >= 1 && month <= 12 &&
           day >= 1 && day <= daysInMonth(year, month);
}
int nextDay(int key) {
    int year = key / 10000, month = key / 100 % 100;
    if (key % 100 < daysInMonth(year, month)) return key + 1;
    return month == 12 ? (year + 1) * 10000 + 101 : year * 10000 + (month + 1) * 100 + 1;
}
uint32_t increment(uint32_t n) { return n == std::numeric_limits<uint32_t>::max() ? n : n + 1; }
}

struct SuiGoals {
    // Day zero records the goal in force before the first known edit.
    std::map<int, Change> changes;
    std::string encoded;
    mutable std::map<int, int> effective;
    mutable bool needsIndex = true;

    double secondsOn(int day, double fallback) const {
        if (needsIndex) {
            effective.clear();
            int64_t newest = -1;
            for (const auto &[date, change] : changes) {
                if (date == 0 || change.stamp >= newest) {
                    effective.emplace(date, change.minutes);
                    if (date != 0) newest = change.stamp;
                }
            }
            needsIndex = false;
        }
        const auto after = effective.upper_bound(day);
        return after == effective.begin() ? fallback : std::prev(after)->second * 60.0;
    }
    void insert(int day, Change change) {
        // A newer edit can have an earlier day label after crossing the date line.
        // Retain both records for merging, and rebuild the effective timeline on the next read.
        needsIndex = true;
        auto [it, added] = changes.emplace(day, change);
        if (added) return;
        const auto old = it->second;
        // Concurrent first edits keep the oldest baseline. On any real date the latest edit wins.
        if ((change.stamp != old.stamp ? (day ? change.stamp > old.stamp : change.stamp < old.stamp)
                                       : change.minutes > old.minutes)) it->second = change;
    }
};

SuiGoals *sui_goals_read(const char *encoded) {
    auto goals = std::make_unique<SuiGoals>();
    std::istringstream in(encoded ? encoded : "");
    in.imbue(std::locale::classic());
    int day, minutes;
    int64_t stamp;
    while (in >> day >> minutes >> stamp) {
        if ((day == 0 || validDay(day)) && minutes >= 1 && minutes <= 600 && stamp >= 0)
            goals->insert(day, {minutes, stamp});
    }
    return goals.release();
}
void sui_goals_free(SuiGoals *goals) { delete goals; }
const char *sui_goals_encoded(SuiGoals *goals) {
    goals->encoded.clear();
    for (const auto &[day, change] : goals->changes) {
        goals->encoded += std::to_string(day) + " " + std::to_string(change.minutes) + " " +
                          std::to_string(change.stamp) + "\n";
    }
    return goals->encoded.c_str();
}
void sui_goals_edit(SuiGoals *goals, int day, int old_minutes, int new_minutes, int64_t stamp) {
    if (!validDay(day) || old_minutes == new_minutes || old_minutes < 1 || old_minutes > 600 ||
        new_minutes < 1 || new_minutes > 600 || stamp < 0) return;
    if (!goals->changes.count(0)) goals->insert(0, {old_minutes, stamp});
    goals->insert(day, {new_minutes, stamp});
}
void sui_goals_merge(SuiGoals *goals, const SuiGoals *other) {
    for (const auto &[day, change] : other->changes) goals->insert(day, change);
}
double sui_goal_seconds(const SuiGoals *goals, int day, double fallback) {
    return goals->secondsOn(day, fallback);
}
int sui_run_day(SuiRun *run, const SuiGoals *goals, int day, double seconds, double fallback) {
    double goal = sui_goal_seconds(goals, day, fallback);
    if (!validDay(day) || !(goal > 0 && seconds >= goal)) return 0;
    if (day > run->last_day) {
        run->trailing = validDay(run->last_day) && nextDay(run->last_day) == day ? increment(run->trailing) : 1;
        run->last_day = day;
        run->longest = std::max(run->longest, run->trailing);
        run->count = increment(run->count);
    }
    return 1;
}
uint32_t sui_run_current(const SuiRun *run, int today) {
    return validDay(run->last_day) && (run->last_day == today || nextDay(run->last_day) == today)
        ? run->trailing : 0;
}
