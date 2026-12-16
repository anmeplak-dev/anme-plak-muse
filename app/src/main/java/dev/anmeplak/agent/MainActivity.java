package dev.anmeplak.agent;
import android.app.Activity;
import android.os.Bundle;
import android.widget.TextView;
import java.io.File;
public class MainActivity extends Activity {
    @Override protected void onCreate(Bundle s) {
        super.onCreate(s);
        File base = new File(getFilesDir(), "agent-computer");
        StringBuilder out = new StringBuilder("Agent Computer - Stage 1\n\n");
        for (String d : new String[]{"rootfs","home","workspace","shared","snapshots"}) {
            File f = new File(base, d);
            out.append(d).append(": ").append(f.mkdirs() || f.isDirectory() ? "ready" : "FAILED").append("\n");
        }
        out.append("\nNative lib dir: ").append(getApplicationInfo().nativeLibraryDir);
        out.append("\nPRoot loader present: ")
           .append(new File(getApplicationInfo().nativeLibraryDir, "libproot-loader.so").exists());
        TextView tv = new TextView(this);
        tv.setText(out.toString());
        tv.setPadding(48, 48, 48, 48);
        setContentView(tv);
    }
}
