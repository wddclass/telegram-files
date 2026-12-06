package telegram.files;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;

public final class RcloneRunner {

    public record Result(boolean success, String output) {
    }

    public record DetailedResult(boolean success, int exitCode, String stdout, String stderr) {
        public String combinedOutput() {
            String out = stdout == null ? "" : stdout.trim();
            String err = stderr == null ? "" : stderr.trim();
            if (out.isEmpty()) {
                return err;
            }
            if (err.isEmpty()) {
                return out;
            }
            return out + "\n" + err;
        }
    }

    private RcloneRunner() {
    }

    public static Result run(List<String> command, Duration timeout) {
        Process process = null;
        try {
            ProcessBuilder builder = new ProcessBuilder(command);
            builder.redirectErrorStream(true);
            process = builder.start();
            StringBuilder output = new StringBuilder();
            Process running = process;
            Thread reader = Thread.startVirtualThread(() -> read(running.getInputStream(), output, 4000));
            boolean finished = process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS);
            if (!finished) {
                process.destroyForcibly();
                reader.join(1000);
                return new Result(false, trim("rclone timed out\n" + output));
            }
            reader.join(2000);
            if (process.exitValue() != 0) {
                return new Result(false, trim("rclone exited with " + process.exitValue() + "\n" + output));
            }
            return new Result(true, trim(output.toString()));
        } catch (IOException e) {
            return new Result(false, "Failed to start rclone. Install rclone and make sure it is on PATH. " + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            if (process != null) {
                process.destroyForcibly();
            }
            return new Result(false, "rclone was interrupted");
        }
    }

    public static DetailedResult runSeparate(List<String> command, Duration timeout) {
        return runSeparate(command, timeout, 256 * 1024);
    }

    public static DetailedResult runSeparate(List<String> command, Duration timeout, int maxStdoutChars) {
        Process process = null;
        try {
            ProcessBuilder builder = new ProcessBuilder(command);
            process = builder.start();
            StringBuilder stdout = new StringBuilder();
            StringBuilder stderr = new StringBuilder();
            Process running = process;
            Thread outReader = Thread.startVirtualThread(() -> read(running.getInputStream(), stdout, maxStdoutChars));
            Thread errReader = Thread.startVirtualThread(() -> read(running.getErrorStream(), stderr, 8192));
            boolean finished = process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS);
            if (!finished) {
                process.destroyForcibly();
                outReader.join(1000);
                errReader.join(1000);
                return new DetailedResult(false, -1, stdout.toString().trim(), trim("rclone timed out\n" + stderr));
            }
            outReader.join(2000);
            errReader.join(2000);
            int code = process.exitValue();
            return new DetailedResult(code == 0, code, stdout.toString().trim(), stderr.toString().trim());
        } catch (IOException e) {
            return new DetailedResult(false, -1, "",
                    "Failed to start rclone. Install rclone and make sure it is on PATH. " + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            if (process != null) {
                process.destroyForcibly();
            }
            return new DetailedResult(false, -1, "", "rclone was interrupted");
        }
    }

    private static void read(InputStream input, StringBuilder output, int maxChars) {
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(input, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (output.length() < maxChars) {
                    output.append(line).append('\n');
                }
            }
        } catch (IOException ignored) {
            // The process is reported via its exit code.
        }
    }

    private static String trim(String value) {
        if (value == null) {
            return "";
        }
        String trimmed = value.trim();
        return trimmed.length() <= 1000 ? trimmed : trimmed.substring(0, 1000);
    }
}
