#ifndef SUI_STUDY_H
#define SUI_STUDY_H
#include <stdint.h>
#ifdef __cplusplus
extern "C" {
#endif
/* Dates are Gregorian YYYYMMDD integers in the host's configured study calendar. */
typedef struct SuiGoals SuiGoals;
SuiGoals *sui_goals_read(const char *encoded);
void sui_goals_free(SuiGoals *goals);
const char *sui_goals_encoded(SuiGoals *goals);
void sui_goals_edit(SuiGoals *goals, int day, int old_minutes, int new_minutes, int64_t stamp);
void sui_goals_merge(SuiGoals *goals, const SuiGoals *other);
double sui_goal_seconds(const SuiGoals *goals, int day, double fallback);
typedef struct { int last_day; uint32_t trailing, longest, count; } SuiRun;
/* Feed days in ascending order. A cached prefix can be supplied in run. */
int sui_run_day(SuiRun *run, const SuiGoals *goals, int day, double seconds, double fallback);
uint32_t sui_run_current(const SuiRun *run, int today);
#ifdef __cplusplus
}
#endif
#endif
