package web;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;

import java.awt.Desktop;
import java.awt.Frame;
import java.awt.GraphicsEnvironment;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import javax.swing.JFileChooser;
import javax.swing.SwingUtilities;

/**
 * Local-only web front-end for the File Encryption &amp; Decryption application.
 *
 * <p>Start it with {@code java -cp out web.WebServer} from the project root and
 * open <a href="http://localhost:8080">http://localhost:8080</a>.</p>
 *
 * <p>The server binds to the loopback interface only. Browser uploads are
 * streamed into a temporary job directory, processed, and streamed back one
 * file at a time. The "Process on this PC" endpoints open a native file picker
 * and transform the chosen files in place, removing each original only after
 * its result has been written successfully. Job directories are deleted
 * automatically after 30 minutes.</p>
 */
public class WebServer {

    private static final long JOB_TTL_MS = 30L * 60L * 1000L;
    private static final int MAX_PASSWORD_BYTES = 64 * 1024;
    private static final int MAX_INPLACE_FILES = 10000;

    private final HttpServer server;
    private final int port;
    private final Path webapp;
    private final Path jobsRoot;
    private final Map<String, Job> jobs = new ConcurrentHashMap<String, Job>();
    private final Map<String, InplaceSelection> inplaceSelections =
            new ConcurrentHashMap<String, InplaceSelection>();
    private final Map<String, InplaceRun> inplaceRuns =
            new ConcurrentHashMap<String, InplaceRun>();
    private final String serviceToken = newServiceToken();
    private final AtomicBoolean pickerBusy = new AtomicBoolean(false);
    private final ScheduledExecutorService cleaner =
            Executors.newSingleThreadScheduledExecutor();
    private final ExecutorService workers = Executors.newFixedThreadPool(8);

    public WebServer(int requestedPort, Path webapp) throws IOException {
        this.webapp = webapp.toAbsolutePath().normalize();
        this.jobsRoot = Files.createTempDirectory("fed-web-jobs-");

        HttpServer created = null;
        int boundPort = requestedPort;
        IOException lastFailure = null;
        for (int candidate = requestedPort; candidate < requestedPort + 20; candidate++) {
            try {
                created = HttpServer.create(new InetSocketAddress("127.0.0.1", candidate), 0);
                boundPort = candidate;
                break;
            } catch (java.net.BindException e) {
                lastFailure = e;
            }
        }
        if (created == null) {
            throw lastFailure != null ? lastFailure : new IOException("No free port available");
        }

        this.port = boundPort;
        this.server = created;
        this.server.setExecutor(workers);
        this.server.createContext("/api/", new ApiHandler());
        this.server.createContext("/", new StaticHandler());
    }

    public int getPort() {
        return port;
    }

    public void start() {
        server.start();
        cleaner.scheduleWithFixedDelay(new Runnable() {
            @Override
            public void run() {
                cleanup();
            }
        }, 60, 60, TimeUnit.SECONDS);
    }

    public void stop() {
        try {
            server.stop(0);
        } catch (Exception ignored) {
            // nothing useful to do while shutting down
        }
        cleaner.shutdownNow();
        workers.shutdownNow();
        deleteRecursively(jobsRoot);
    }

    // ---------------------------------------------------------------------
    // API
    // ---------------------------------------------------------------------

    private final class ApiHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            try {
                if (!isLoopback(exchange)) {
                    sendText(exchange, 403, "Forbidden: this server only accepts local connections.");
                    return;
                }

                String path = exchange.getRequestURI().getPath();
                String method = exchange.getRequestMethod();

                if (path.equals("/api/session") && method.equals("GET")) {
                    if (!isTrustedRequest(exchange)) {
                        sendJson(exchange, 403, errorJson("Forbidden"));
                        return;
                    }
                    sendJson(exchange, 200, "{\"token\":" + json(serviceToken) + "}");
                    return;
                }

                if (path.equals("/api/inplace/pick") && method.equals("POST")) {
                    if (!requireService(exchange)) {
                        return;
                    }
                    discardBody(exchange);
                    pickInplace(exchange);
                    return;
                }

                if (path.startsWith("/api/inplace/runs/") && method.equals("GET")) {
                    if (!requireService(exchange)) {
                        return;
                    }
                    String runId = path.substring("/api/inplace/runs/".length());
                    serveInplaceRun(exchange, runId);
                    return;
                }

                if (path.startsWith("/api/inplace/")) {
                    if (!requireService(exchange)) {
                        return;
                    }
                    String rest = path.substring("/api/inplace/".length());
                    if (rest.isEmpty()) {
                        sendJson(exchange, 404, errorJson("Not found"));
                        return;
                    }
                    if (rest.endsWith("/run") && method.equals("POST")) {
                        String selectionId = rest.substring(0, rest.length() - 4);
                        startInplaceRun(exchange, selectionId);
                        return;
                    }
                    if (rest.indexOf('/') < 0 && method.equals("DELETE")) {
                        discardBody(exchange);
                        inplaceSelections.remove(rest);
                        sendJson(exchange, 200, "{\"ok\":true}");
                        return;
                    }
                }

                if (path.equals("/api/jobs") && method.equals("POST")) {
                    createJob(exchange);
                    return;
                }

                if (path.startsWith("/api/jobs/")) {
                    String rest = path.substring("/api/jobs/".length());
                    if (rest.isEmpty()) {
                        sendJson(exchange, 404, errorJson("Not found"));
                        return;
                    }

                    String[] parts = rest.split("/");
                    Job job = jobs.get(parts[0]);
                    if (job == null) {
                        sendJson(exchange, 404, errorJson("Job not found or expired"));
                        return;
                    }
                    job.lastAccess = System.currentTimeMillis();

                    if (parts.length == 2 && parts[1].equals("file") && method.equals("PUT")) {
                        uploadFile(exchange, job);
                        return;
                    }
                    if (parts.length == 2 && parts[1].equals("file") && method.equals("GET")) {
                        serveOutput(exchange, job);
                        return;
                    }
                    if (parts.length == 2 && parts[1].equals("finish") && method.equals("POST")) {
                        discardBody(exchange);
                        job.finished = true;
                        sendJson(exchange, 200, statusJson(job));
                        return;
                    }
                    if (parts.length == 1 && method.equals("GET")) {
                        sendJson(exchange, 200, statusJson(job));
                        return;
                    }
                    if (parts.length == 1 && method.equals("DELETE")) {
                        discardBody(exchange);
                        jobs.remove(job.id);
                        deleteRecursively(job.dir);
                        sendJson(exchange, 200, "{\"ok\":true}");
                        return;
                    }
                }

                sendJson(exchange, 404, errorJson("Not found"));
            } catch (IllegalArgumentException e) {
                sendJson(exchange, 400, errorJson(e.getMessage()));
            } catch (Exception e) {
                e.printStackTrace();
                try {
                    sendJson(exchange, 500, errorJson(String.valueOf(e.getMessage())));
                } catch (IOException ignored) {
                    // response may already be committed
                }
            }
        }
    }

    private void createJob(HttpExchange exchange) throws Exception {
        Map<String, String> query = query(exchange.getRequestURI());
        String mode = query.get("mode");
        String password = readString(exchange.getRequestBody(), MAX_PASSWORD_BYTES);

        if (!"encrypt".equals(mode) && !"decrypt".equals(mode)) {
            throw new IllegalArgumentException("Invalid mode");
        }
        if (password.isEmpty()) {
            throw new IllegalArgumentException("Password is required");
        }
        if ("encrypt".equals(mode) && password.length() < 8) {
            throw new IllegalArgumentException("Password must be at least 8 characters long");
        }

        int totalFiles = (int) Math.min(Integer.MAX_VALUE, parseLong(query.get("totalFiles"), 1));
        long totalBytes = parseLong(query.get("totalBytes"), 0);

        Job job = new Job(mode, password, totalFiles, totalBytes, jobsRoot);
        jobs.put(job.id, job);

        sendJson(exchange, 200, "{\"id\":" + json(job.id) + "}");
    }

    private void uploadFile(HttpExchange exchange, Job job) throws Exception {
        Map<String, String> query = query(exchange.getRequestURI());
        String relativePath = requireRelativePath(query.get("path"));

        Path staged = resolveSafe(job.in, relativePath);
        Files.createDirectories(staged.getParent());
        InputStream body = exchange.getRequestBody();
        try {
            Files.copy(body, staged, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            closeQuietly(body);
        }

        long size = Files.size(staged);
        boolean ok;
        String message;
        String output = null;

        if ("encrypt".equals(job.mode)) {
            if (relativePath.toLowerCase(Locale.ROOT).endsWith(".enc")) {
                ok = false;
                message = "Already encrypted; skipped";
            } else {
                Path outFile = uniqueOutput(job, relativePath + ".enc");
                Files.createDirectories(outFile.getParent());
                InputStream in = Files.newInputStream(staged);
                OutputStream out = Files.newOutputStream(outFile, StandardOpenOption.CREATE_NEW);
                try {
                    FileCipher.encrypt(in, out, job.password);
                } finally {
                    closeQuietly(in);
                    closeQuietly(out);
                }
                ok = true;
                message = "Encrypted";
                output = entryName(job.out, outFile);
            }
        } else {
            if (!relativePath.toLowerCase(Locale.ROOT).endsWith(".enc")) {
                ok = false;
                message = "Not an encrypted (.enc) file; skipped";
            } else {
                String outRelative = relativePath.substring(0, relativePath.length() - 4);
                if (outRelative.isEmpty()) {
                    throw new IllegalArgumentException("Invalid file name");
                }
                Path outFile = uniqueOutput(job, outRelative);
                Files.createDirectories(outFile.getParent());
                InputStream in = Files.newInputStream(staged);
                OutputStream out = Files.newOutputStream(outFile, StandardOpenOption.CREATE_NEW);
                boolean verified;
                try {
                    verified = FileCipher.decrypt(in, out, job.password);
                } finally {
                    closeQuietly(in);
                    closeQuietly(out);
                }
                if (!verified) {
                    Files.deleteIfExists(outFile);
                    ok = false;
                    message = "Incorrect password or damaged file; nothing was decrypted";
                } else {
                    ok = true;
                    message = "Decrypted";
                    output = entryName(job.out, outFile);
                }
            }
        }

        Files.deleteIfExists(staged);
        job.doneFiles.incrementAndGet();
        if (ok) {
            job.doneBytes.addAndGet(size);
        }
        job.results.add(new Result(relativePath, ok, message, output));

        sendJson(exchange, 200,
                "{\"ok\":" + ok + ",\"message\":" + json(message) + "}");
    }

    // ---------------------------------------------------------------------
    // In-place processing (native file picker + direct disk access)
    // ---------------------------------------------------------------------

    private void pickInplace(HttpExchange exchange) throws Exception {
        Map<String, String> query = query(exchange.getRequestURI());
        String kind = query.get("kind");
        if (!"files".equals(kind) && !"folder".equals(kind)) {
            throw new IllegalArgumentException("Invalid selection kind");
        }

        // Test-only hook: lets automated tests seed a selection without opening
        // a native dialog. It is inert unless the JVM is started with the
        // -Dfec.testPaths=<path1;path2> system property.
        String testPaths = System.getProperty("fec.testPaths");
        if (testPaths != null && !testPaths.trim().isEmpty()) {
            List<Path> files = new ArrayList<Path>();
            String[] parts = testPaths.split(
                    java.util.regex.Pattern.quote(File.pathSeparator));
            for (int i = 0; i < parts.length; i++) {
                if (parts[i].trim().isEmpty()) {
                    continue;
                }
                Path candidate = Paths.get(parts[i].trim()).toAbsolutePath().normalize();
                if (Files.isDirectory(candidate)) {
                    files.addAll(collectInplaceFiles(candidate));
                } else if (Files.isRegularFile(candidate)) {
                    files.add(candidate);
                }
            }
            InplaceSelection selection = new InplaceSelection("test selection", files);
            inplaceSelections.put(selection.id, selection);
            sendJson(exchange, 200, selectionJson(selection));
            return;
        }

        if (GraphicsEnvironment.isHeadless()) {
            sendJson(exchange, 501, errorJson(
                    "This machine has no graphical desktop, so the native file picker is unavailable."));
            return;
        }
        if (!pickerBusy.compareAndSet(false, true)) {
            sendJson(exchange, 409, errorJson("A file picker is already open on this PC."));
            return;
        }

        try {
            InplaceSelection selection;
            if ("folder".equals(kind)) {
                Path folder = chooseFolder();
                if (folder == null) {
                    sendJson(exchange, 200, "{\"cancelled\":true}");
                    return;
                }
                selection = new InplaceSelection(folder.toString(), collectInplaceFiles(folder));
            } else {
                List<Path> files = chooseFiles();
                if (files.isEmpty()) {
                    sendJson(exchange, 200, "{\"cancelled\":true}");
                    return;
                }
                selection = new InplaceSelection("selected files", files);
            }

            if (selection.files.isEmpty()) {
                sendJson(exchange, 200, "{\"cancelled\":true}");
                return;
            }

            inplaceSelections.put(selection.id, selection);
            sendJson(exchange, 200, selectionJson(selection));
        } finally {
            pickerBusy.set(false);
        }
    }

    private void startInplaceRun(HttpExchange exchange, String selectionId) throws Exception {
        Map<String, String> query = query(exchange.getRequestURI());
        String mode = query.get("mode");
        String password = readString(exchange.getRequestBody(), MAX_PASSWORD_BYTES);

        if (!"encrypt".equals(mode) && !"decrypt".equals(mode)) {
            throw new IllegalArgumentException("Invalid mode");
        }
        if (password.isEmpty()) {
            throw new IllegalArgumentException("Password is required");
        }
        if ("encrypt".equals(mode) && password.length() < 8) {
            throw new IllegalArgumentException("Password must be at least 8 characters long");
        }

        InplaceSelection selection = inplaceSelections.get(selectionId);
        if (selection == null) {
            sendJson(exchange, 404, errorJson("Selection not found or expired"));
            return;
        }
        selection.lastAccess = System.currentTimeMillis();

        final List<Path> files = new ArrayList<Path>();
        for (int i = 0; i < selection.files.size(); i++) {
            if (matchesMode(selection.files.get(i), mode)) {
                files.add(selection.files.get(i));
            }
        }
        if (files.isEmpty()) {
            sendJson(exchange, 200, "{\"runId\":null,\"total\":0,\"empty\":true}");
            return;
        }

        final InplaceRun run = new InplaceRun(mode, files.size());
        final String key = password;
        inplaceRuns.put(run.id, run);
        workers.execute(new Runnable() {
            @Override
            public void run() {
                executeInplace(run, files, key);
            }
        });

        sendJson(exchange, 200, "{\"runId\":" + json(run.id) + ",\"total\":" + run.total + "}");
    }

    private void serveInplaceRun(HttpExchange exchange, String runId) throws IOException {
        InplaceRun run = inplaceRuns.get(runId);
        if (run == null) {
            sendJson(exchange, 404, errorJson("Run not found or expired"));
            return;
        }
        run.lastAccess = System.currentTimeMillis();
        sendJson(exchange, 200, inplaceRunJson(run));
    }

    private static boolean matchesMode(Path file, String mode) {
        boolean encrypted = file.getFileName().toString()
                .toLowerCase(Locale.ROOT).endsWith(".enc");
        return "encrypt".equals(mode) ? !encrypted : encrypted;
    }

    private static void executeInplace(InplaceRun run, List<Path> files, String password) {
        try {
            for (int i = 0; i < files.size(); i++) {
                Path file = files.get(i);
                InplaceResult result = processInplace(file, run.mode, password);
                synchronized (run.results) {
                    run.results.add(result);
                }
                run.done.incrementAndGet();
                run.lastAccess = System.currentTimeMillis();
            }
        } catch (Throwable t) {
            run.error = describe(t);
        } finally {
            run.finished = true;
            run.lastAccess = System.currentTimeMillis();
        }
    }

    private static InplaceResult processInplace(Path source, String mode, String password) {
        String name = source.getFileName().toString();
        String lower = name.toLowerCase(Locale.ROOT);
        try {
            if (!Files.isRegularFile(source)) {
                return InplaceResult.failure(source, "File no longer exists");
            }
            if ("encrypt".equals(mode)) {
                if (lower.endsWith(".enc")) {
                    return InplaceResult.failure(source, "Already encrypted; skipped");
                }
                Path destination = source.resolveSibling(name + ".enc");
                return transformInPlace(source, destination, password, true, "Encrypted");
            }

            if (!lower.endsWith(".enc")) {
                return InplaceResult.failure(source,
                        "Not an encrypted (.enc) file; skipped");
            }
            String restored = name.substring(0, name.length() - 4);
            if (restored.isEmpty()) {
                return InplaceResult.failure(source, "Invalid file name");
            }
            Path destination = source.resolveSibling(restored);
            return transformInPlace(source, destination, password, false, "Decrypted");
        } catch (Exception e) {
            return InplaceResult.failure(source, "Failed: " + describe(e));
        }
    }

    private static InplaceResult transformInPlace(Path source, Path destination,
            String password, boolean encrypt, String success) throws Exception {
        Path parent = source.getParent();
        Path temp = Files.createTempFile(parent, ".fec-", ".tmp");
        boolean moved = false;
        try {
            InputStream in = Files.newInputStream(source);
            OutputStream out = Files.newOutputStream(temp, StandardOpenOption.TRUNCATE_EXISTING);
            boolean verified = true;
            try {
                if (encrypt) {
                    FileCipher.encrypt(in, out, password);
                } else {
                    verified = FileCipher.decrypt(in, out, password);
                }
            } finally {
                closeQuietly(in);
                closeQuietly(out);
            }

            if (!verified) {
                return InplaceResult.failure(source,
                        "Incorrect password or damaged file; nothing was removed");
            }

            moveReplacing(temp, destination);
            moved = true;

            String message = success;
            boolean removed;
            try {
                Files.delete(source);
                removed = true;
            } catch (Exception e) {
                removed = false;
                message = success + ", but the original could not be removed: " + describe(e);
            }

            return new InplaceResult(source, true, message, destination, removed);
        } finally {
            if (!moved) {
                try {
                    Files.deleteIfExists(temp);
                } catch (IOException ignored) {
                    // best effort
                }
            }
        }
    }

    private static void moveReplacing(Path source, Path destination) throws IOException {
        try {
            Files.move(source, destination,
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(source, destination, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static String selectionJson(InplaceSelection selection) {
        StringBuilder sb = new StringBuilder(512);
        sb.append('{');
        sb.append("\"id\":").append(json(selection.id)).append(',');
        sb.append("\"label\":").append(json(selection.label)).append(',');
        sb.append("\"count\":").append(selection.files.size()).append(',');
        sb.append("\"bytes\":").append(selection.bytes).append(',');
        sb.append("\"files\":[");
        for (int i = 0; i < selection.files.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            Path file = selection.files.get(i);
            long size = 0;
            try {
                size = Files.size(file);
            } catch (IOException ignored) {
                // keep zero
            }
            sb.append("{\"path\":").append(json(file.toString()))
                    .append(",\"size\":").append(size).append('}');
        }
        sb.append("]}");
        return sb.toString();
    }

    private static String inplaceRunJson(InplaceRun run) {
        StringBuilder sb = new StringBuilder(512);
        sb.append('{');
        sb.append("\"id\":").append(json(run.id)).append(',');
        sb.append("\"mode\":").append(json(run.mode)).append(',');
        sb.append("\"finished\":").append(run.finished).append(',');
        sb.append("\"done\":").append(run.done.get()).append(',');
        sb.append("\"total\":").append(run.total).append(',');
        if (run.error != null) {
            sb.append("\"error\":").append(json(run.error)).append(',');
        }
        sb.append("\"results\":[");
        synchronized (run.results) {
            for (int i = 0; i < run.results.size(); i++) {
                if (i > 0) {
                    sb.append(',');
                }
                InplaceResult result = run.results.get(i);
                sb.append("{\"path\":").append(json(result.path))
                        .append(",\"ok\":").append(result.ok)
                        .append(",\"message\":").append(json(result.message))
                        .append(",\"removed\":").append(result.removed);
                if (result.output != null) {
                    sb.append(",\"output\":").append(json(result.output));
                }
                sb.append('}');
            }
        }
        sb.append("]}");
        return sb.toString();
    }

    private static List<Path> chooseFiles() throws Exception {
        final AtomicReference<List<Path>> chosen = new AtomicReference<List<Path>>();
        Runnable task = new Runnable() {
            @Override
            public void run() {
                List<Path> files = new ArrayList<Path>();
                Frame owner = newDialogOwner();
                try {
                    JFileChooser chooser = new JFileChooser();
                    chooser.setDialogTitle("Select files to encrypt or decrypt");
                    chooser.setMultiSelectionEnabled(true);
                    chooser.setFileSelectionMode(JFileChooser.FILES_ONLY);
                    if (chooser.showOpenDialog(owner) == JFileChooser.APPROVE_OPTION) {
                        File[] selected = chooser.getSelectedFiles();
                        for (int i = 0; i < selected.length; i++) {
                            if (selected[i].isFile()) {
                                files.add(selected[i].toPath().toAbsolutePath().normalize());
                            }
                        }
                    }
                } finally {
                    owner.dispose();
                }
                chosen.set(files);
            }
        };
        runOnEventThread(task);
        return chosen.get() == null ? new ArrayList<Path>() : chosen.get();
    }

    private static Path chooseFolder() throws Exception {
        final AtomicReference<Path> chosen = new AtomicReference<Path>();
        Runnable task = new Runnable() {
            @Override
            public void run() {
                Frame owner = newDialogOwner();
                try {
                    JFileChooser chooser = new JFileChooser();
                    chooser.setDialogTitle("Select a folder to process in place");
                    chooser.setMultiSelectionEnabled(false);
                    chooser.setFileSelectionMode(JFileChooser.DIRECTORIES_ONLY);
                    chooser.setAcceptAllFileFilterUsed(false);
                    if (chooser.showOpenDialog(owner) == JFileChooser.APPROVE_OPTION) {
                        File folder = chooser.getSelectedFile();
                        if (folder != null && folder.isDirectory()) {
                            chosen.set(folder.toPath().toAbsolutePath().normalize());
                        }
                    }
                } finally {
                    owner.dispose();
                }
            }
        };
        runOnEventThread(task);
        return chosen.get();
    }

    private static Frame newDialogOwner() {
        Frame owner = new Frame();
        owner.setUndecorated(true);
        owner.setSize(1, 1);
        owner.setLocationRelativeTo(null);
        owner.setAlwaysOnTop(true);
        owner.setVisible(true);
        owner.toFront();
        return owner;
    }

    private static void runOnEventThread(Runnable task) throws Exception {
        if (SwingUtilities.isEventDispatchThread()) {
            task.run();
            return;
        }
        try {
            SwingUtilities.invokeAndWait(task);
        } catch (java.lang.reflect.InvocationTargetException e) {
            Throwable cause = e.getCause();
            if (cause instanceof Exception) {
                throw (Exception) cause;
            }
            throw e;
        }
    }

    private static List<Path> collectInplaceFiles(Path folder) throws IOException {
        final List<Path> files = new ArrayList<Path>();
        final boolean[] tooMany = new boolean[1];
        Files.walkFileTree(folder, new SimpleFileVisitor<Path>() {
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                if (attrs.isRegularFile()) {
                    if (files.size() >= MAX_INPLACE_FILES) {
                        tooMany[0] = true;
                        return FileVisitResult.TERMINATE;
                    }
                    files.add(file.toAbsolutePath().normalize());
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFileFailed(Path file, IOException exc) {
                return FileVisitResult.CONTINUE;
            }
        });
        if (tooMany[0]) {
            throw new IllegalArgumentException("That folder has more than "
                    + MAX_INPLACE_FILES + " files. Select a smaller folder.");
        }
        return files;
    }

    private static String describe(Throwable error) {
        if (error == null) {
            return "Unknown error";
        }
        String message = error.getMessage();
        return message == null || message.isEmpty()
                ? error.getClass().getSimpleName()
                : message;
    }

    private void serveOutput(HttpExchange exchange, Job job) throws IOException {
        Map<String, String> query = query(exchange.getRequestURI());
        String relativePath;
        try {
            relativePath = requireRelativePath(query.get("path"));
        } catch (IllegalArgumentException e) {
            sendJson(exchange, 400, errorJson(e.getMessage()));
            return;
        }

        Path file = resolveSafe(job.out, relativePath);
        if (!Files.isRegularFile(file)) {
            sendJson(exchange, 404, errorJson("File not found"));
            return;
        }

        Headers headers = exchange.getResponseHeaders();
        headers.set("Content-Type", "application/octet-stream");
        headers.set("Content-Disposition",
                "attachment; filename=\"" + safeFileName(file.getFileName().toString()) + "\"");
        headers.set("Cache-Control", "no-store");
        headers.set("X-Content-Type-Options", "nosniff");

        long size = Files.size(file);
        exchange.sendResponseHeaders(200, size);
        InputStream in = Files.newInputStream(file);
        try {
            OutputStream out = exchange.getResponseBody();
            try {
                byte[] buffer = new byte[64 * 1024];
                int read;
                while ((read = in.read(buffer)) != -1) {
                    out.write(buffer, 0, read);
                }
            } finally {
                out.close();
            }
        } finally {
            closeQuietly(in);
        }
    }

    private static String safeFileName(String name) {
        StringBuilder sb = new StringBuilder(name.length());
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c < 0x20 || c > 0x7e || c == '"' || c == '\\') {
                sb.append('_');
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private static String entryName(Path root, Path file) {
        return root.relativize(file).toString().replace('\\', '/');
    }

    private static String statusJson(Job job) throws IOException {
        StringBuilder sb = new StringBuilder(256);
        sb.append('{');
        sb.append("\"id\":").append(json(job.id)).append(',');
        sb.append("\"mode\":").append(json(job.mode)).append(',');
        sb.append("\"finished\":").append(job.finished).append(',');
        sb.append("\"doneFiles\":").append(job.doneFiles.get()).append(',');
        sb.append("\"totalFiles\":").append(job.totalFiles).append(',');
        sb.append("\"doneBytes\":").append(job.doneBytes.get()).append(',');
        sb.append("\"totalBytes\":").append(job.totalBytes).append(',');
        sb.append("\"outputs\":").append(countFiles(job.out)).append(',');
        sb.append("\"results\":[");
        synchronized (job.results) {
            boolean first = true;
            for (Result result : job.results) {
                if (!first) {
                    sb.append(',');
                }
                first = false;
                sb.append("{\"path\":").append(json(result.path))
                        .append(",\"ok\":").append(result.ok)
                        .append(",\"message\":").append(json(result.message));
                if (result.output != null) {
                    sb.append(",\"output\":").append(json(result.output));
                }
                sb.append('}');
            }
        }
        sb.append("]}");
        return sb.toString();
    }

    // ---------------------------------------------------------------------
    // Live progress
    // ---------------------------------------------------------------------

    private final class StaticHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            try {
                if (!"GET".equals(exchange.getRequestMethod())) {
                    sendText(exchange, 405, "Method Not Allowed");
                    return;
                }
                if (!isLoopback(exchange)) {
                    sendText(exchange, 403, "Forbidden");
                    return;
                }

                String path = exchange.getRequestURI().getPath();
                String name = ("/".equals(path) || path.isEmpty()) ? "index.html" : path.substring(1);
                if (name.indexOf("..") >= 0 || name.indexOf('/') >= 0 || name.indexOf('\\') >= 0) {
                    sendText(exchange, 404, "Not found");
                    return;
                }

                Path file = webapp.resolve(name).normalize();
                if (!file.startsWith(webapp) || !Files.isRegularFile(file)) {
                    sendText(exchange, 404, "Not found");
                    return;
                }

                byte[] data = Files.readAllBytes(file);
                exchange.getResponseHeaders().set("Content-Type", contentType(name));
                exchange.getResponseHeaders().set("Cache-Control", "no-store");
                exchange.sendResponseHeaders(200, data.length);
                OutputStream out = exchange.getResponseBody();
                try {
                    out.write(data);
                } finally {
                    out.close();
                }
            } finally {
                exchange.close();
            }
        }
    }

    private static String contentType(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".html")) {
            return "text/html; charset=utf-8";
        }
        if (lower.endsWith(".css")) {
            return "text/css; charset=utf-8";
        }
        if (lower.endsWith(".js")) {
            return "application/javascript; charset=utf-8";
        }
        if (lower.endsWith(".svg")) {
            return "image/svg+xml";
        }
        if (lower.endsWith(".png")) {
            return "image/png";
        }
        if (lower.endsWith(".ico")) {
            return "image/x-icon";
        }
        return "application/octet-stream";
    }

    // ---------------------------------------------------------------------
    // Jobs and filesystem helpers
    // ---------------------------------------------------------------------

    private static final class Result {
        final String path;
        final boolean ok;
        final String message;
        final String output;

        Result(String path, boolean ok, String message, String output) {
            this.path = path;
            this.ok = ok;
            this.message = message;
            this.output = output;
        }
    }

    private static final class Job {
        final String id = UUID.randomUUID().toString();
        final String mode;
        final String password;
        final Path dir;
        final Path in;
        final Path out;
        final int totalFiles;
        final long totalBytes;
        final List<Result> results = Collections.synchronizedList(new ArrayList<Result>());
        final AtomicInteger doneFiles = new AtomicInteger();
        final AtomicLong doneBytes = new AtomicLong();
        final Set<String> usedNames = Collections.synchronizedSet(new LinkedHashSet<String>());
        volatile boolean finished;
        volatile long lastAccess = System.currentTimeMillis();

        Job(String mode, String password, int totalFiles, long totalBytes, Path root)
                throws IOException {
            this.mode = mode;
            this.password = password;
            this.totalFiles = totalFiles;
            this.totalBytes = totalBytes;
            this.dir = Files.createTempDirectory(root, "job-");
            this.in = Files.createDirectory(dir.resolve("in"));
            this.out = Files.createDirectory(dir.resolve("out"));
        }
    }

    private static final class InplaceSelection {
        final String id = UUID.randomUUID().toString();
        final String label;
        final List<Path> files;
        final long bytes;
        volatile long lastAccess = System.currentTimeMillis();

        InplaceSelection(String label, List<Path> files) {
            this.label = label;
            this.files = files;
            long total = 0;
            for (int i = 0; i < files.size(); i++) {
                try {
                    total += Files.size(files.get(i));
                } catch (IOException ignored) {
                    // the file disappeared; ignore its size
                }
            }
            this.bytes = total;
        }
    }

    private static final class InplaceRun {
        final String id = UUID.randomUUID().toString();
        final String mode;
        final int total;
        final List<InplaceResult> results =
                Collections.synchronizedList(new ArrayList<InplaceResult>());
        final AtomicInteger done = new AtomicInteger();
        volatile boolean finished;
        volatile String error;
        volatile long lastAccess = System.currentTimeMillis();

        InplaceRun(String mode, int total) {
            this.mode = mode;
            this.total = total;
        }
    }

    private static final class InplaceResult {
        final String path;
        final boolean ok;
        final String message;
        final String output;
        final boolean removed;

        InplaceResult(Path path, boolean ok, String message, Path output, boolean removed) {
            this.path = path.toString();
            this.ok = ok;
            this.message = message;
            this.output = output == null ? null : output.toString();
            this.removed = removed;
        }

        static InplaceResult failure(Path path, String message) {
            return new InplaceResult(path, false, message, null, false);
        }
    }

    private static Path uniqueOutput(Job job, String relativePath) {
        String candidate = relativePath;
        int counter = 2;
        while (!job.usedNames.add(candidate.toLowerCase(Locale.ROOT))) {
            candidate = addSuffix(relativePath, " (" + counter + ")");
            counter++;
        }
        return resolveSafe(job.out, candidate);
    }

    private static String addSuffix(String relativePath, String suffix) {
        int slash = relativePath.lastIndexOf('/');
        String directory = slash < 0 ? "" : relativePath.substring(0, slash + 1);
        String name = slash < 0 ? relativePath : relativePath.substring(slash + 1);
        int dot = name.lastIndexOf('.');
        if (dot <= 0) {
            return directory + name + suffix;
        }
        return directory + name.substring(0, dot) + suffix + name.substring(dot);
    }

    private static String requireRelativePath(String raw) {
        if (raw == null) {
            throw new IllegalArgumentException("Missing file path");
        }
        String value = raw.replace('\\', '/').trim();
        while (value.startsWith("/")) {
            value = value.substring(1);
        }
        if (value.isEmpty()) {
            throw new IllegalArgumentException("Missing file path");
        }
        Path normalized = Paths.get(value).normalize();
        String result = normalized.toString().replace('\\', '/');
        if (normalized.isAbsolute() || result.startsWith("../") || result.equals("..")
                || result.isEmpty() || result.equals(".")) {
            throw new IllegalArgumentException("Invalid file path");
        }
        return result;
    }

    private static Path resolveSafe(Path base, String relativePath) {
        Path resolved = base.resolve(relativePath).normalize();
        if (!resolved.startsWith(base)) {
            throw new IllegalArgumentException("Invalid file path");
        }
        return resolved;
    }

    private static int countFiles(Path root) throws IOException {
        final int[] count = new int[1];
        if (!Files.isDirectory(root)) {
            return 0;
        }
        Files.walkFileTree(root, new SimpleFileVisitor<Path>() {
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                if (attrs.isRegularFile()) {
                    count[0]++;
                }
                return FileVisitResult.CONTINUE;
            }
        });
        return count[0];
    }

    private void cleanup() {
        long now = System.currentTimeMillis();
        Iterator<Map.Entry<String, Job>> iterator = jobs.entrySet().iterator();
        while (iterator.hasNext()) {
            Job job = iterator.next().getValue();
            if (now - job.lastAccess > JOB_TTL_MS) {
                iterator.remove();
                deleteRecursively(job.dir);
            }
        }

        Iterator<Map.Entry<String, InplaceSelection>> selections =
                inplaceSelections.entrySet().iterator();
        while (selections.hasNext()) {
            InplaceSelection selection = selections.next().getValue();
            if (now - selection.lastAccess > JOB_TTL_MS) {
                selections.remove();
            }
        }

        Iterator<Map.Entry<String, InplaceRun>> runs = inplaceRuns.entrySet().iterator();
        while (runs.hasNext()) {
            InplaceRun run = runs.next().getValue();
            if (now - run.lastAccess > JOB_TTL_MS) {
                runs.remove();
            }
        }
    }

    private static void deleteRecursively(Path root) {
        if (root == null || !Files.exists(root)) {
            return;
        }
        try {
            Files.walkFileTree(root, new SimpleFileVisitor<Path>() {
                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs)
                        throws IOException {
                    Files.deleteIfExists(file);
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult postVisitDirectory(Path dir, IOException exc)
                        throws IOException {
                    Files.deleteIfExists(dir);
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException ignored) {
            // best effort
        }
    }

    // ---------------------------------------------------------------------
    // HTTP helpers
    // ---------------------------------------------------------------------

    private boolean requireService(HttpExchange exchange) throws IOException {
        if (!isTrustedRequest(exchange)
                || !serviceToken.equals(exchange.getRequestHeaders().getFirst("X-FEC-Token"))) {
            sendJson(exchange, 403, errorJson("Forbidden"));
            return false;
        }
        return true;
    }

    private static boolean isTrustedRequest(HttpExchange exchange) {
        String host = exchange.getRequestHeaders().getFirst("Host");
        if (!isLocalHostHeader(host)) {
            return false;
        }
        String origin = exchange.getRequestHeaders().getFirst("Origin");
        if (origin != null && !origin.isEmpty()) {
            return isLocalOrigin(origin);
        }
        return true;
    }

    private static boolean isLocalHostHeader(String host) {
        if (host == null || host.isEmpty()) {
            return false;
        }
        String name = host;
        if (name.startsWith("[")) {
            int close = name.indexOf(']');
            if (close < 0) {
                return false;
            }
            name = name.substring(0, close + 1);
        } else {
            int colon = name.indexOf(':');
            if (colon >= 0) {
                name = name.substring(0, colon);
            }
        }
        name = name.toLowerCase(Locale.ROOT);
        return name.equals("localhost") || name.equals("127.0.0.1") || name.equals("[::1]");
    }

    private static boolean isLocalOrigin(String origin) {
        try {
            URI uri = new URI(origin);
            String scheme = uri.getScheme();
            String name = uri.getHost();
            return ("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme))
                    && name != null
                    && ("localhost".equalsIgnoreCase(name)
                    || "127.0.0.1".equals(name)
                    || "::1".equals(name));
        } catch (Exception e) {
            return false;
        }
    }

    private static String newServiceToken() {
        SecureRandom random = new SecureRandom();
        byte[] bytes = new byte[24];
        random.nextBytes(bytes);
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (int i = 0; i < bytes.length; i++) {
            sb.append(Integer.toString((bytes[i] & 0xff) + 0x100, 16).substring(1));
        }
        return sb.toString();
    }

    private static boolean isLoopback(HttpExchange exchange) {
        InetAddress address = exchange.getRemoteAddress().getAddress();
        return address != null && address.isLoopbackAddress();
    }

    private static Map<String, String> query(URI uri) {
        Map<String, String> values = new HashMap<String, String>();
        String raw = uri.getRawQuery();
        if (raw == null || raw.isEmpty()) {
            return values;
        }
        String[] pairs = raw.split("&");
        for (int i = 0; i < pairs.length; i++) {
            int equals = pairs[i].indexOf('=');
            String key = equals < 0 ? pairs[i] : pairs[i].substring(0, equals);
            String value = equals < 0 ? "" : pairs[i].substring(equals + 1);
            try {
                values.put(URLDecoder.decode(key, "UTF-8"), URLDecoder.decode(value, "UTF-8"));
            } catch (Exception ignored) {
                // skip malformed pairs
            }
        }
        return values;
    }

    private static long parseLong(String value, long fallback) {
        if (value == null || value.isEmpty()) {
            return fallback;
        }
        try {
            long parsed = Long.parseLong(value);
            return parsed < 0 ? fallback : parsed;
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static String readString(InputStream in, int maxBytes) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[4096];
        int total = 0;
        try {
            int read;
            while ((read = in.read(buffer)) != -1) {
                total += read;
                if (total > maxBytes) {
                    throw new IllegalArgumentException("Request body is too large");
                }
                out.write(buffer, 0, read);
            }
        } finally {
            closeQuietly(in);
        }
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }

    private static void discardBody(HttpExchange exchange) throws IOException {
        InputStream in = exchange.getRequestBody();
        try {
            byte[] buffer = new byte[4096];
            while (in.read(buffer) != -1) {
                // discard
            }
        } finally {
            closeQuietly(in);
        }
    }

    private static void sendText(HttpExchange exchange, int status, String text) throws IOException {
        sendBytes(exchange, status, "text/plain; charset=utf-8",
                text.getBytes(StandardCharsets.UTF_8));
    }

    private static void sendJson(HttpExchange exchange, int status, String body) throws IOException {
        sendBytes(exchange, status, "application/json; charset=utf-8",
                body.getBytes(StandardCharsets.UTF_8));
    }

    private static void sendBytes(HttpExchange exchange, int status, String type, byte[] data)
            throws IOException {
        exchange.getResponseHeaders().set("Content-Type", type);
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        exchange.sendResponseHeaders(status, data.length);
        OutputStream out = exchange.getResponseBody();
        try {
            out.write(data);
        } finally {
            out.close();
        }
    }

    private static String errorJson(String message) {
        return "{\"error\":" + json(message == null ? "Unknown error" : message) + "}";
    }

    private static String json(String value) {
        StringBuilder sb = new StringBuilder(value.length() + 2);
        sb.append('"');
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"':
                    sb.append("\\\"");
                    break;
                case '\\':
                    sb.append("\\\\");
                    break;
                case '\n':
                    sb.append("\\n");
                    break;
                case '\r':
                    sb.append("\\r");
                    break;
                case '\t':
                    sb.append("\\t");
                    break;
                default:
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
            }
        }
        return sb.append('"').toString();
    }

    private static void closeQuietly(java.io.Closeable closeable) {
        if (closeable != null) {
            try {
                closeable.close();
            } catch (IOException ignored) {
                // best effort
            }
        }
    }

    // ---------------------------------------------------------------------
    // Entry point
    // ---------------------------------------------------------------------

    public static void main(String[] args) throws Exception {
        int port = resolvePort(args);
        Path webapp = Paths.get(System.getProperty("webapp.dir", "webapp"))
                .toAbsolutePath().normalize();

        if (!Files.isRegularFile(webapp.resolve("index.html"))) {
            System.err.println("Warning: " + webapp.resolve("index.html") + " was not found.");
            System.err.println("Run this from the project root or pass -Dwebapp.dir=<folder>.");
        }

        final WebServer app = new WebServer(port, webapp);
        Runtime.getRuntime().addShutdownHook(new Thread(new Runnable() {
            @Override
            public void run() {
                app.stop();
            }
        }));
        app.start();

        String url = "http://localhost:" + app.getPort() + "/";
        System.out.println();
        System.out.println("  File Encryption & Decryption — web UI");
        System.out.println("  " + url);
        if (app.getPort() != port) {
            System.out.println("  (port " + port + " was busy, using " + app.getPort() + ")");
        }
        System.out.println("  Press Ctrl+C to stop.");
        System.out.println();

        if (!"false".equalsIgnoreCase(System.getProperty("open"))) {
            openBrowser(url);
        }
    }

    /**
     * Opens the app in Chrome or Edge when available, because in-place folder
     * replacement needs a Chromium browser. Falls back to the default browser.
     */
    private static void openBrowser(String url) {
        if (openWithChromium(url)) {
            return;
        }
        try {
            if (Desktop.isDesktopSupported()) {
                Desktop.getDesktop().browse(new URI(url));
            }
        } catch (Exception ignored) {
            // opening the browser is optional
        }
    }

    private static boolean openWithChromium(String url) {
        List<String> candidates = new ArrayList<String>();
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);

        if (os.contains("win")) {
            addCandidate(candidates, System.getenv("ProgramFiles"),
                    "Google\\Chrome\\Application\\chrome.exe");
            addCandidate(candidates, System.getenv("LocalAppData"),
                    "Google\\Chrome\\Application\\chrome.exe");
            addCandidate(candidates, System.getenv("ProgramFiles(x86)"),
                    "Google\\Chrome\\Application\\chrome.exe");
            addCandidate(candidates, System.getenv("ProgramFiles(x86)"),
                    "Microsoft\\Edge\\Application\\msedge.exe");
            addCandidate(candidates, System.getenv("ProgramFiles"),
                    "Microsoft\\Edge\\Application\\msedge.exe");
        } else if (os.contains("mac")) {
            candidates.add("/Applications/Google Chrome.app/Contents/MacOS/Google Chrome");
            candidates.add("/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge");
            candidates.add("/Applications/Chromium.app/Contents/MacOS/Chromium");
        } else {
            addFromPath(candidates, "google-chrome");
            addFromPath(candidates, "google-chrome-stable");
            addFromPath(candidates, "chromium");
            addFromPath(candidates, "chromium-browser");
            addFromPath(candidates, "microsoft-edge");
        }

        for (int i = 0; i < candidates.size(); i++) {
            try {
                new ProcessBuilder(candidates.get(i), url).start();
                return true;
            } catch (IOException ignored) {
                // try the next candidate
            }
        }
        return false;
    }

    private static void addCandidate(List<String> out, String base, String relative) {
        if (base != null && !base.isEmpty()) {
            String full = base + java.io.File.separator + relative;
            if (Files.isRegularFile(Paths.get(full))) {
                out.add(full);
            }
        }
    }

    private static void addFromPath(List<String> out, String command) {
        String path = System.getenv("PATH");
        if (path == null) {
            return;
        }
        String[] dirs = path.split(java.io.File.pathSeparator);
        for (int i = 0; i < dirs.length; i++) {
            if (dirs[i].isEmpty()) {
                continue;
            }
            Path candidate = Paths.get(dirs[i], command);
            if (Files.isRegularFile(candidate)) {
                out.add(candidate.toString());
                return;
            }
        }
    }

    private static int resolvePort(String[] args) {
        Integer property = Integer.getInteger("port");
        if (property != null) {
            return property.intValue();
        }
        String environment = System.getenv("PORT");
        if (environment != null && !environment.isEmpty()) {
            try {
                return Integer.parseInt(environment);
            } catch (NumberFormatException ignored) {
                // fall through
            }
        }
        for (int i = 0; i < args.length; i++) {
            if (args[i].equals("--port") && i + 1 < args.length) {
                try {
                    return Integer.parseInt(args[i + 1]);
                } catch (NumberFormatException ignored) {
                    // fall through
                }
            } else if (args[i].startsWith("--port=")) {
                try {
                    return Integer.parseInt(args[i].substring("--port=".length()));
                } catch (NumberFormatException ignored) {
                    // fall through
                }
            }
        }
        return 8080;
    }
}
