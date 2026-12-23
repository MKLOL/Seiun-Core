#include <jni.h>
#include "sui_study.h"
#include <limits>
#include <memory>
#include <vector>

using Goals = std::unique_ptr<SuiGoals, decltype(&sui_goals_free)>;
static Goals readGoals(JNIEnv *env, jstring encoded) {
    auto release = [=](const char *text) { env->ReleaseStringUTFChars(encoded, text); };
    std::unique_ptr<const char, decltype(release)> text(
        encoded ? env->GetStringUTFChars(encoded, nullptr) : nullptr, release);
    return Goals(text ? sui_goals_read(text.get()) : nullptr, sui_goals_free);
}

static void reportFailure(JNIEnv *env) {
    if (env->ExceptionCheck()) return;
    if (jclass error = env->FindClass("java/lang/IllegalStateException"))
        env->ThrowNew(error, "Could not process streak goals.");
}

extern "C" JNIEXPORT jstring JNICALL Java_moe_sui_study_StudyStreak_editGoal(
        JNIEnv *env, jclass, jstring encoded, jint day, jint old, jint minutes, jlong stamp) try {
    auto goals = readGoals(env, encoded);
    if (!goals) return nullptr;
    sui_goals_edit(goals.get(), day, old, minutes, stamp);
    return env->NewStringUTF(sui_goals_encoded(goals.get()));
} catch (const std::exception &) {
    reportFailure(env);
    return nullptr;
}

extern "C" JNIEXPORT jintArray JNICALL Java_moe_sui_study_StudyStreak_summarize(
        JNIEnv *env, jclass, jintArray dates, jlongArray durations, jint today, jlong goalMs, jstring encoded) try {
    if (!dates || !durations) return nullptr;
    const jsize count = env->GetArrayLength(dates);
    if (count > std::numeric_limits<jsize>::max() - 3 || env->GetArrayLength(durations) != count)
        return nullptr;
    auto goals = readGoals(env, encoded);
    if (!goals) return nullptr;
    std::vector<jint> days(count), result(count + 3);
    std::vector<jlong> millis(count);
    if (count) {
        env->GetIntArrayRegion(dates, 0, count, days.data());
        if (env->ExceptionCheck()) return nullptr;
        env->GetLongArrayRegion(durations, 0, count, millis.data());
        if (env->ExceptionCheck()) return nullptr;
    }
    SuiRun run{};
    for (jsize i = 0; i < count; ++i)
        if (days[i] <= today)
            result[i + 3] = sui_run_day(&run, goals.get(), days[i], millis[i] / 1000.0, goalMs / 1000.0);
    result[0] = sui_run_current(&run, today);
    result[1] = run.longest;
    result[2] = run.count;
    auto output = env->NewIntArray(count + 3);
    if (output) env->SetIntArrayRegion(output, 0, count + 3, result.data());
    return output;
} catch (const std::exception &) {
    reportFailure(env);
    return nullptr;
}
