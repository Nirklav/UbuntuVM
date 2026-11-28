package dev.ubuntuvm.umlprobe;

import android.app.Activity;
import android.graphics.Insets;
import android.graphics.Typeface;
import android.os.Bundle;
import android.util.Log;
import android.view.View;
import android.view.WindowInsets;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

public final class ProbeActivity extends Activity {
    private static final String TAG = "UbuntuVMUmlProbe";
    private static final String PASS = "UBUNTUVM_UML_PROBE_PASS";
    private static final long TIMEOUT_SECONDS = 60;
    private static final int LOG_BYTES = 16 * 1024;

    private Button runButton;
    private TextView status;
    private TextView console;
    private Thread worker;

    private record Result(String status, String console) {}

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setOnApplyWindowInsetsListener((view, insets) -> {
            Insets safe = insets.getInsets(WindowInsets.Type.systemBars()
                    | WindowInsets.Type.displayCutout());
            view.setPadding(safe.left, safe.top, safe.right, safe.bottom);
            return insets;
        });

        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        int padding = Math.round(24 * getResources().getDisplayMetrics().density);
        content.setPadding(padding, padding, padding, padding);

        status = new TextView(this);
        status.setTextSize(18);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        status.setText(R.string.probe_idle);
        content.addView(status);

        runButton = new Button(this);
        runButton.setText(R.string.probe_run);
        runButton.setOnClickListener(view -> runProbe());
        content.addView(runButton, new LinearLayout.LayoutParams(-2, -2));

        console = new TextView(this);
        console.setTypeface(Typeface.MONOSPACE);
        console.setTextIsSelectable(true);
        content.addView(console);
        scroll.addView(content);
        setContentView(scroll);
    }

    @Override
    protected void onDestroy() {
        if (worker != null) worker.interrupt();
        super.onDestroy();
    }

    private void runProbe() {
        runButton.setEnabled(false);
        status.setText(R.string.probe_running);
        console.setText("");
        worker = new Thread(() -> {
            Result result;
            try {
                result = boot();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return;
            } catch (IOException error) {
                Log.w(TAG, "UML probe failed to start.", error);
                result = new Result(getString(R.string.probe_launch_error), error.toString());
            }
            Result completed = result;
            runOnUiThread(() -> {
                if (isDestroyed() || isFinishing()) return;
                worker = null;
                status.setText(completed.status());
                console.setText(completed.console());
                runButton.setEnabled(true);
            });
        }, "UML probe");
        worker.start();
    }

    private Result boot() throws IOException, InterruptedException {
        Path directory = Files.createTempDirectory(getCacheDir().toPath(), "uml-");
        Process process = null;
        try {
            Path initramfs = directory.resolve("probe.cpio");
            try (InputStream asset = getAssets().open("probe.cpio")) {
                Files.copy(asset, initramfs);
            }
            File libs = new File(getApplicationInfo().nativeLibraryDir);
            File log = directory.resolve("console.log").toFile();
            ProcessBuilder builder = new ProcessBuilder(List.of(
                    new File(libs, "libuml-launcher.so").getAbsolutePath(),
                    new File(libs, "libuml-kernel.so").getAbsolutePath(),
                    "stub_exe=" + new File(libs, "libuml-stub.so").getAbsolutePath(),
                    "mem=128M", "initrd=probe.cpio", "rdinit=/init",
                    "con=null", "con0=null,fd:1", "uml_dir=" + directory, "umid=probe"
            ));
            builder.directory(directory.toFile());
            builder.environment().put("TMPDIR", directory.toString());
            builder.redirectInput(new File("/dev/null"));
            builder.redirectErrorStream(true);
            builder.redirectOutput(log);
            process = builder.start();

            if (!process.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                return new Result(getString(R.string.probe_timed_out), readLog(log));
            }
            String output = readLog(log);
            int exit = process.exitValue();
            boolean passed = exit == 0 && Arrays.asList(output.split("\\R")).contains(PASS);
            String title = passed ? getString(R.string.probe_passed)
                    : getString(R.string.probe_failed, Integer.toString(exit));
            return new Result(title, output);
        } finally {
            try {
                if (process != null && process.isAlive()) {
                    process.destroy();
                    if (!process.waitFor(2, TimeUnit.SECONDS)) {
                        process.destroyForcibly();
                        process.waitFor();
                    }
                }
            } finally {
                deleteRunDirectory(directory);
            }
        }
    }

    private static String readLog(File log) throws IOException {
        try (RandomAccessFile input = new RandomAccessFile(log, "r")) {
            long size = input.length();
            int length = (int) Math.min(size, LOG_BYTES);
            byte[] bytes = new byte[length];
            input.seek(size - length);
            input.readFully(bytes);
            return new String(bytes, StandardCharsets.UTF_8);
        }
    }

    private static void deleteRunDirectory(Path directory) {
        try (Stream<Path> files = Files.walk(directory)) {
            Iterator<Path> paths = files.sorted(Comparator.reverseOrder()).iterator();
            while (paths.hasNext()) {
                Files.deleteIfExists(paths.next());
            }
        } catch (IOException error) {
            Log.w(TAG, "Could not remove the UML probe directory.", error);
        }
    }
}
