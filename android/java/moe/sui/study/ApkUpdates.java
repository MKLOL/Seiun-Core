package moe.sui.study;

import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;
import androidx.core.content.FileProvider;
import java.io.File;

/** Common Android installation policy. The host authenticates its release feed and cached file. */
public final class ApkUpdates {
    private ApkUpdates() {}

    public static boolean needsPermission(Context context) {
        return Build.VERSION.SDK_INT >= 26 && !context.getPackageManager().canRequestPackageInstalls();
    }

    public static Intent permissionIntent(Context context) {
        return new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + context.getPackageName()));
    }

    public static Intent installerIntent(Context context, String authority, File verifiedFile, String label) {
        Uri uri = FileProvider.getUriForFile(context, authority, verifiedFile);
        Intent intent = new Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive");
        intent.setClipData(ClipData.newRawUri(label, uri));
        return intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
    }
}
