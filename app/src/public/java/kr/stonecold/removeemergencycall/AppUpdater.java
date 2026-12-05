package kr.stonecold.removeemergencycall;
import android.app.Activity;
import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;
import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModuleInterface.PackageReadyParam;
public final class AppUpdater {
    public static void installXposedHook(XposedInterface xposed, PackageReadyParam param) {}
    public static void checkAndPrompt(Activity activity, boolean show, boolean finish) { if (finish) activity.finish(); }
    public static void onResume(Activity activity) {}
    public static final class UpdateProvider extends ContentProvider {
        @Override public boolean onCreate() { return false; }
        @Override public Cursor query(Uri uri, String[] p, String s, String[] sa, String so) { return null; }
        @Override public String getType(Uri uri) { return null; }
        @Override public Uri insert(Uri uri, ContentValues v) { return null; }
        @Override public int delete(Uri uri, String s, String[] sa) { return 0; }
        @Override public int update(Uri uri, ContentValues v, String s, String[] sa) { return 0; }
    }
}
