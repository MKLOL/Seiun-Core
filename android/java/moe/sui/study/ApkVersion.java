package moe.sui.study;

import java.util.Set;

public final class ApkVersion {
    private ApkVersion() {}

    public static <T> boolean isUpgrade(String installedPackage, long installedCode, Set<T> installedSigners,
            String apkPackage, long apkCode, String apkVersion, String expectedVersion,
            Set<T> apkSigners, Set<T> allowedSigningHistory) {
        return installedPackage.equals(apkPackage) && apkCode > installedCode && expectedVersion.equals(apkVersion)
                && !installedSigners.isEmpty() && !apkSigners.isEmpty()
                && (installedSigners.equals(apkSigners) || (installedSigners.size() == 1 && apkSigners.size() == 1
                    && allowedSigningHistory.containsAll(installedSigners)));
    }
}
