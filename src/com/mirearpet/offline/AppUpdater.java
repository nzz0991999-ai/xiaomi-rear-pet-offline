package com.mirearpet.offline;

import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.HashSet;
import java.util.Set;
import java.util.Locale;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;

public final class AppUpdater {
    private static final String REPO = "nzz0991999-ai/xiaomi-rear-pet-offline";
    private static final String VERSION_URL = "https://raw.githubusercontent.com/" + REPO + "/main/version.json";
    private static final String JSDELIVR = "https://cdn.jsdelivr.net/gh/" + REPO + "@main/version.json";
    private static final String[] MIRRORS = {
            "https://ghfast.top/", "https://gh-proxy.com/", "https://ghproxy.net/",
            "https://mirror.ghproxy.com/", ""
    };
    private static final String SHIZUKU_URL =
            "https://github.com/RikkaApps/Shizuku/releases/download/v13.6.0/shizuku-v13.6.0.r1086.2650830c-release.apk";
    private static final String SHIZUKU_PACKAGE = "moe.shizuku.privileged.api";
    private static final String SHIZUKU_CERT =
            "268b5590e868fb08bae7e0ac413564cd1ff88f5ccff74af9dbd0dc918e30db30";
    private static final int MIN_APK = 16 * 1024;
    private static final int MAX_APK = 32 * 1024 * 1024;
    private static final int MAX_META = 64 * 1024;
    private static final long HEAD_START_MS = 1200;
    private static final long SOURCE_DEADLINE_MS = 12000;
    private static final long MAX_SESSION_MS = TimeUnit.MINUTES.toMillis(10);
    private static final long STALL_MS = 15000;
    private static final long INSTALL_TIMEOUT_MS = 60000;
    private static final long CONFIRM_TIMEOUT_MS = 120000;
    private static final long SESSION_GRACE_MS = 1800;
    private static final int DOWNLOAD_TIMEOUT_MS = 90000;
    static final int REQ_INSTALL_PERMISSION = 1041;
    static final int REQ_INSTALL_CONFIRM = 1042;

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final ExecutorService AUTO = Executors.newSingleThreadExecutor();
    private static final ExecutorService MANUAL = Executors.newSingleThreadExecutor();
    private static final ExecutorService NETWORK = Executors.newCachedThreadPool();
    private static final ScheduledExecutorService DEADLINES = Executors.newSingleThreadScheduledExecutor();
    private static boolean checkingManually;
    private static boolean checkingAutomatically;
    private static long lastAutoCheck;
    private static InstallJob active;
    private static MainActivity foreground;

    private AppUpdater() {}

    public static final class UpdateInfo {
        public final boolean hasUpdate;
        public final String localVersionName;
        public final long remoteVersionCode;
        public final String remoteVersionName;
        public final String apkUrl;
        public final String sha256;
        public final String notes;
        public final String error;

        UpdateInfo(boolean hasUpdate, String localVersionName, long remoteVersionCode,
                   String remoteVersionName, String apkUrl, String sha256, String notes, String error) {
            this.hasUpdate = hasUpdate;
            this.localVersionName = localVersionName;
            this.remoteVersionCode = remoteVersionCode;
            this.remoteVersionName = remoteVersionName;
            this.apkUrl = apkUrl;
            this.sha256 = sha256;
            this.notes = notes;
            this.error = error;
        }
    }

    public interface CheckCallback {
        void onResult(UpdateInfo info);
    }

    private static final class Source {
        final String id;
        final String prefix;
        final String url;

        Source(String id, String prefix, String url) {
            this.id = id;
            this.prefix = prefix;
            this.url = url;
        }

        String upstreamUrl() {
            return url.substring(prefix.length());
        }
    }

    private interface Transfer<T> {
        T run(Attempt<T> attempt) throws Exception;
    }

    private static final class Attempt<T> {
        final Source source;
        final long deadline;
        volatile boolean cancelled;
        volatile HttpURLConnection connection;
        Future<?> future;
        T value;
        Exception error;
        long completedAt;

        Attempt(Source source, long overallDeadline) {
            this.source = source;
            deadline = Math.min(overallDeadline, SystemClock.elapsedRealtime() + SOURCE_DEADLINE_MS);
        }

        int timeout(int ceiling) throws IOException {
            long remaining = deadline - SystemClock.elapsedRealtime();
            if (cancelled || remaining <= 0) throw new SocketTimeoutException();
            return (int) Math.min(ceiling, remaining);
        }

        synchronized void complete(T result, Exception failure, BlockingQueue<Attempt<T>> completed) {
            if (cancelled) {
                return;
            }
            completedAt = SystemClock.elapsedRealtime();
            value = result;
            error = failure;
            completed.add(this);
        }

        synchronized void cancel() {
            cancelled = true;
            future.cancel(true);
            HttpURLConnection current = connection;
            if (current != null) NETWORK.execute(current::disconnect);
        }
    }

    private static <T> Attempt<T> race(Context app, String key, String url, Set<String> excluded,
                                        long deadline, Transfer<T> transfer)
            throws Exception {
        android.content.SharedPreferences prefs = app.getSharedPreferences("update_sources", Context.MODE_PRIVATE);
        String rememberedId = prefs.getString(key, "");
        List<Source> mirrors = new ArrayList<>();
        for (String prefix : MIRRORS) {
            if (!prefix.isEmpty()) mirrors.add(new Source(prefix, prefix, prefix + url));
        }
        mirrors.add(new Source("direct", "", url));
        mirrors.removeIf(source -> excluded.contains(source.id));
        Source remembered = null;
        for (Source source : mirrors) {
            if (source.id.equals(rememberedId)) remembered = source;
        }

        BlockingQueue<Attempt<T>> completed = new LinkedBlockingQueue<>();
        List<Attempt<T>> running = new ArrayList<>();
        Exception failure = new SocketTimeoutException();
        Attempt<T> winner = null;
        try {
            if (remembered != null) {
                Attempt<T> first = submit(remembered, deadline, transfer, completed, running);
                Attempt<T> done = completed.poll(Math.max(0, Math.min(HEAD_START_MS, deadline - SystemClock.elapsedRealtime())),
                        TimeUnit.MILLISECONDS);
                if (done != null) {
                    if (done.value != null && done.completedAt < done.deadline) {
                        winner = done;
                        return done;
                    }
                    failure = preferFailure(failure, done.error);
                    running.remove(first);
                    if (done.value != null) done.cancel();
                }
            }
            Source reserve = null;
            for (Source source : mirrors) {
                if (source == remembered) continue;
                if (source.id.equals(MIRRORS[3])) reserve = source;
                else submit(source, deadline, transfer, completed, running);
            }
            long reserveAt = SystemClock.elapsedRealtime() + HEAD_START_MS;
            while (!running.isEmpty() || reserve != null) {
                long now = SystemClock.elapsedRealtime();
                if (reserve != null && (now >= reserveAt || running.isEmpty())) {
                    submit(reserve, deadline, transfer, completed, running);
                    reserve = null;
                }
                long next = reserve != null ? reserveAt : Long.MAX_VALUE;
                for (int i = running.size() - 1; i >= 0; i--) {
                    Attempt<T> attempt = running.get(i);
                    if (attempt.deadline <= now) {
                        running.remove(i);
                        attempt.cancel();
                    } else {
                        next = Math.min(next, attempt.deadline);
                    }
                }
                if (next == Long.MAX_VALUE) break;
                Attempt<T> done = completed.poll(Math.max(1, next - now), TimeUnit.MILLISECONDS);
                if (done == null || !running.contains(done)) continue;
                if (done.value != null && done.completedAt < done.deadline) {
                    winner = done;
                    return done;
                }
                running.remove(done);
                if (done.value != null) done.cancel();
                failure = preferFailure(failure, done.error);
            }
            throw new NoSourceException(failure);
        } finally {
            for (Attempt<T> attempt : running) {
                if (attempt != winner) attempt.cancel();
            }
        }
    }

    private static <T> Attempt<T> submit(Source source, long deadline, Transfer<T> transfer,
                                         BlockingQueue<Attempt<T>> completed, List<Attempt<T>> running) {
        Attempt<T> attempt = new Attempt<>(source, deadline);
        running.add(attempt);
        attempt.future = NETWORK.submit(() -> {
            T result = null;
            Exception failure = null;
            try {
                result = transfer.run(attempt);
                attempt.timeout(1);
            } catch (Exception e) {
                if (attempt.connection != null) attempt.connection.disconnect();
                result = null;
                failure = e;
            } finally {
                attempt.complete(result, failure, completed);
            }
        });
        return attempt;
    }

    private static Exception preferFailure(Exception previous, Exception next) {
        if (next == null) return previous;
        if (previous instanceof VerificationException) return previous;
        if (next instanceof VerificationException || previous instanceof SocketTimeoutException) return next;
        return previous;
    }

    private static final class NoSourceException extends IOException {
        NoSourceException(Exception cause) { super(cause); }
    }

    private static final class VerificationException extends IOException {
        VerificationException(String message) { super(message); }
    }

    private static HttpURLConnection open(Attempt<?> attempt, boolean metadata) throws Exception {
        URL url = new URL(attempt.source.url);
        for (int redirects = 0; redirects <= 5; redirects++) {
            attempt.timeout(1);
            if (!"https".equalsIgnoreCase(url.getProtocol())) {
                throw new VerificationException("下载地址未使用 HTTPS，请重新检查更新");
            }
            HttpURLConnection connection = (HttpURLConnection) url.openConnection();
            attempt.connection = connection;
            connection.setInstanceFollowRedirects(false);
            if (metadata) {
                connection.setUseCaches(false);
                connection.setRequestProperty("Cache-Control", "no-cache");
            }
            connection.setConnectTimeout(attempt.timeout(2500));
            // Android applies the socket read timeout when the request starts.
            // The race independently cancels a candidate whose headers miss the deadline.
            connection.setReadTimeout(metadata ? attempt.timeout(6000) : 15000);
            connection.setRequestProperty("Accept", metadata ? "application/json, */*" : "*/*");
            connection.setRequestProperty("Accept-Encoding", "identity");
            connection.setRequestProperty("User-Agent", "MiRearPetOffline");
            int status = connection.getResponseCode();
            if (status == 200) return connection;
            if (status != 301 && status != 302 && status != 303 && status != 307 && status != 308) {
                if (status == 404) throw new IOException("安装包或版本信息还未发布，请稍后重试");
                throw new IOException("HTTP " + status);
            }
            String location = connection.getHeaderField("Location");
            connection.disconnect();
            if (location == null || location.isEmpty()) break;
            URL upstream = new URL(attempt.source.upstreamUrl());
            String root = upstream.getPath().substring(0, upstream.getPath().indexOf('/', 1) > 0
                    ? upstream.getPath().indexOf('/', 1) : upstream.getPath().length());
            if (!attempt.source.prefix.isEmpty() && location.startsWith(root + "/")) {
                url = new URL(upstream, location);
            } else {
                url = new URL(url, location);
            }
            if (!attempt.source.prefix.isEmpty() && isGitHubHost(url.getHost())
                    && "https".equalsIgnoreCase(url.getProtocol())) {
                url = new URL(attempt.source.prefix + url.toExternalForm());
            }
        }
        throw new IOException("下载地址跳转异常，请稍后重试");
    }

    private static boolean isGitHubHost(String host) {
        return "github.com".equalsIgnoreCase(host) || "objects.githubusercontent.com".equalsIgnoreCase(host)
                || "release-assets.githubusercontent.com".equalsIgnoreCase(host)
                || "raw.githubusercontent.com".equalsIgnoreCase(host);
    }

    private static void copy(HttpURLConnection connection, OutputStream out, long deadline,
                             int limit, InstallJob job) throws Exception {
        long total = connection.getContentLengthLong();
        if (total > limit || (job != null && total >= 0 && total < MIN_APK)) {
            throw new VerificationException("安装包大小异常，请重新下载");
        }
        checkBodyDeadline(deadline);
        try (InputStream in = connection.getInputStream()) {
            byte[] bytes = new byte[8192];
            int size = 0;
            int checkpoint = 0;
            while (true) {
                checkBodyDeadline(deadline);
                int count = in.read(bytes);
                if (count == -1) break;
                size += count;
                if (size > limit) throw new VerificationException("文件超出大小限制，请重新下载");
                out.write(bytes, 0, count);
                if (job != null) {
                    long now = SystemClock.elapsedRealtime();
                    if (now - job.lastProgress >= STALL_MS) throw new SocketTimeoutException();
                    // A few bytes per socket timeout must not monopolize the full download budget.
                    if (size - checkpoint >= 1024) {
                        checkpoint = size;
                        job.lastProgress = now;
                    }
                    job.progress(size, total);
                }
            }
            if (total >= 0 && total != size) throw new IOException("下载中断，请重试");
            checkBodyDeadline(deadline);
        }
    }

    private static void checkBodyDeadline(long deadline) throws SocketTimeoutException {
        if (SystemClock.elapsedRealtime() >= deadline) throw new SocketTimeoutException();
    }

    private static void remember(Context app, String key, Source source) {
        app.getSharedPreferences("update_sources", Context.MODE_PRIVATE).edit().putString(key, source.id).apply();
    }

    private static PackageInfo installedPackage(Context app, String pkg, int flags) throws PackageManager.NameNotFoundException {
        return app.getPackageManager().getPackageInfo(pkg, flags);
    }

    public static String getLocalVersionName(Context app) {
        try {
            return installedPackage(app, app.getPackageName(), 0).versionName;
        } catch (PackageManager.NameNotFoundException e) {
            return "";
        }
    }

    public static void checkUpdateAsync(Context context, boolean manual, CheckCallback callback) {
        Context app = context.getApplicationContext();
        if (manual && checkingManually) return;
        if (!manual && (checkingAutomatically || SystemClock.elapsedRealtime() < lastAutoCheck)) return;
        if (manual) checkingManually = true;
        else checkingAutomatically = true;
        (manual ? MANUAL : AUTO).execute(() -> {
            UpdateInfo result;
            try {
                PackageInfo current = installedPackage(app, app.getPackageName(), 0);
                try {
                    Attempt<UpdateInfo> winner = race(app, "metadata", VERSION_URL, java.util.Collections.emptySet(),
                            Long.MAX_VALUE, attempt -> readVersion(attempt, current));
                    if (manual && !"direct".equals(winner.source.id)) {
                        // A fast proxy may have cached yesterday's manifest.
                        try {
                            Source direct = new Source("direct", "", VERSION_URL + "?check=" + System.currentTimeMillis());
                            UpdateInfo fresh = readVersion(new Attempt<>(direct, SystemClock.elapsedRealtime() + 5500), current);
                            if (fresh.remoteVersionCode >= winner.value.remoteVersionCode) winner.value = fresh;
                        } catch (Exception e) {
                            DiagLog.log("Update", "源站复核失败，沿用已校验镜像");
                        }
                    }
                    remember(app, "metadata", winner.source);
                    result = winner.value;
                } catch (NoSourceException primaryFailure) {
                    try {
                        result = readVersion(new Attempt<>(new Source("jsdelivr", "", JSDELIVR), Long.MAX_VALUE), current);
                    } catch (Exception fallbackFailure) {
                        throw preferFailure((Exception) primaryFailure.getCause(), fallbackFailure);
                    }
                }
            } catch (Exception e) {
                result = new UpdateInfo(false, getLocalVersionName(app), 0, "", "", "", "", networkError(e));
            }
            UpdateInfo finalResult = result;
            MAIN.post(() -> {
                if (manual) {
                    checkingManually = false;
                } else {
                    checkingAutomatically = false;
                    if (finalResult.error.isEmpty()) {
                        lastAutoCheck = SystemClock.elapsedRealtime() + TimeUnit.MINUTES.toMillis(10);
                    }
                }
                callback.onResult(finalResult);
            });
        });
    }

    private static UpdateInfo readVersion(Attempt<UpdateInfo> attempt, PackageInfo current) throws Exception {
        try {
            HttpURLConnection connection = open(attempt, true);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            copy(connection, out, attempt.deadline, MAX_META, null);
            JSONObject json = new JSONObject(new String(out.toByteArray(), StandardCharsets.UTF_8));
            long code = json.getLong("version_code");
            String name = json.getString("version_name");
            String apkUrl = json.getString("apk_url");
            String sha = json.optString("apk_sha256", "").trim().toLowerCase(Locale.ROOT);
            URL target = new URL(apkUrl);
            if (code <= 0 || name.trim().isEmpty() || !"https".equals(target.getProtocol())
                    || !"github.com".equalsIgnoreCase(target.getHost())
                    || !target.getPath().startsWith("/" + REPO + "/releases/")
                    || (!sha.isEmpty() && !sha.matches("[0-9a-f]{64}"))) {
                throw new VerificationException("版本信息校验失败，请稍后再试");
            }
            return new UpdateInfo(code > current.getLongVersionCode(), current.versionName,
                    code, name, apkUrl, sha, json.optString("notes", ""), "");
        } finally {
            if (attempt.connection != null) attempt.connection.disconnect();
        }
    }

    private static final class InstallJob {
        final Context app;
        final boolean shizuku;
        final String url;
        final String sha;
        final long version;
        File apk;
        int sessionId = -1;
        long startedAt;
        long targetVersion;
        long previousInstall;
        volatile long lastProgress;
        boolean awaitingPermission;
        boolean confirmShown;
        boolean committing;
        boolean offeredRecovery;
        long sessionMissingSince = -1;
        final Runnable reconcileTask = () -> reconcile(this);
        Intent confirmation;
        String status = "正在连接下载源…";
        long progressAt;
        volatile int downloadAttempt;

        InstallJob(Context app, UpdateInfo update) {
            this.app = app;
            shizuku = update == null;
            url = shizuku ? SHIZUKU_URL : update.apkUrl;
            sha = shizuku ? "" : update.sha256;
            version = shizuku ? 0 : update.remoteVersionCode;
        }

        String packageName() { return shizuku ? SHIZUKU_PACKAGE : app.getPackageName(); }

        void progress(int bytes, long total) {
            long now = SystemClock.elapsedRealtime();
            if (now < progressAt + 150) return;
            progressAt = now;
            int transfer = downloadAttempt;
            String count = Math.max(1, bytes / 1024) + " KB";
            String label = total > 0 ? "正在下载 " + (100L * bytes / total) + "% (" + count + ")" : "正在下载 " + count;
            MAIN.post(() -> {
                if (active == this && downloadAttempt == transfer && apk == null) setStatus(this, label);
            });
        }
    }

    static void startInstall(MainActivity activity, UpdateInfo update) {
        if (active != null) {
            activity.showInstallMessage("已有下载或安装正在进行，请稍候");
            return;
        }
        InstallJob job = new InstallJob(activity.getApplicationContext(), update);
        active = job;
        render();
        MANUAL.execute(() -> {
            try {
                File apk = download(job);
                MAIN.post(() -> {
                    if (active != job) return;
                    job.apk = apk;
                    advance(job);
                });
            } catch (Exception e) {
                DiagLog.log("Update", "下载失败 " + e);
                MAIN.post(() -> finish(job, networkError(e), false));
            }
        });
    }

    private static File download(InstallJob job) throws Exception {
        File cache = new File(job.app.getCacheDir(), "install-" + (job.shizuku ? "shizuku" : "update") + ".apk");
        if (cache.isFile()) {
            try {
                verify(job, cache);
                return cache;
            } catch (Exception e) {
                cache.delete();
            }
        }
        String key = job.shizuku ? "shizuku" : "apk";
        Set<String> failed = new HashSet<>();
        long deadline = SystemClock.elapsedRealtime() + DOWNLOAD_TIMEOUT_MS;
        Exception failure = new SocketTimeoutException();
        while (failed.size() < MIRRORS.length && deadline > SystemClock.elapsedRealtime()) {
            try {
                Attempt<HttpURLConnection> winner = race(job.app, key, job.url, failed, deadline, attempt -> {
                    HttpURLConnection connection = open(attempt, false);
                    long size = connection.getContentLengthLong();
                    String type = connection.getContentType();
                    if (size > MAX_APK || (size >= 0 && size < MIN_APK)
                            || (type != null && type.toLowerCase(Locale.ROOT).startsWith("text/"))) {
                        throw new VerificationException("下载源未返回有效安装包");
                    }
                    return connection;
                });
                failed.add(winner.source.id);
                downloadWinner(job, winner.value, cache, deadline);
                remember(job.app, key, winner.source);
                return cache;
            } catch (Exception e) {
                if (e instanceof NoSourceException) {
                    failure = preferFailure(failure, (Exception) e.getCause());
                    break;
                }
                failure = preferFailure(failure, e);
            }
        }
        throw failure;
    }

    private static void downloadWinner(InstallJob job, HttpURLConnection connection, File cache, long deadline)
            throws Exception {
        File temp = null;
        job.lastProgress = SystemClock.elapsedRealtime();
        ScheduledFuture<?> cutoff = DEADLINES.scheduleAtFixedRate(() -> {
            long now = SystemClock.elapsedRealtime();
            if (now >= deadline || now - job.lastProgress >= STALL_MS) NETWORK.execute(connection::disconnect);
        }, 500, 500, TimeUnit.MILLISECONDS);
        try {
            job.downloadAttempt++;
            job.progressAt = 0;
            temp = File.createTempFile("apk-", ".apk", job.app.getCacheDir());
            try (OutputStream out = new FileOutputStream(temp)) {
                copy(connection, out, deadline, MAX_APK, job);
            }
            verify(job, temp);
            checkBodyDeadline(deadline);
            if (!temp.renameTo(cache)) throw new IOException("无法保存安装包");
        } finally {
            cutoff.cancel(false);
            connection.disconnect();
            if (temp != null) temp.delete();
        }
    }

    private static void verify(InstallJob job, File apk) throws Exception {
        if (apk.length() < MIN_APK || apk.length() > MAX_APK) {
            throw new VerificationException("安装包大小异常，请重新下载");
        }
        try (FileInputStream in = new FileInputStream(apk)) {
            if (in.read() != 'P' || in.read() != 'K' || in.read() != 3 || in.read() != 4) {
                throw new VerificationException("下载内容不是有效安装包，请重试");
            }
        }
        if (!job.sha.isEmpty()) {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (FileInputStream in = new FileInputStream(apk)) {
                byte[] buffer = new byte[8192];
                int count;
                while ((count = in.read(buffer)) != -1) digest.update(buffer, 0, count);
            }
            if (!job.sha.equals(hex(digest.digest()))) {
                throw new VerificationException("安装包完整性校验失败，请重新检查更新");
            }
        }
        int flags = PackageManager.GET_SIGNING_CERTIFICATES;
        PackageInfo archive = job.app.getPackageManager().getPackageArchiveInfo(apk.getPath(), flags);
        if (archive == null || !job.packageName().equals(archive.packageName) || archive.signingInfo == null) {
            throw new VerificationException("安装包身份校验失败，请重新下载");
        }
        Signature[] signers = archive.signingInfo.getApkContentsSigners();
        if (signers == null || signers.length == 0) {
            throw new VerificationException("安装包缺少签名证书，请重新下载");
        }
        if (job.shizuku) {
            if (signers.length != 1 || signers[0] == null || !SHIZUKU_CERT.equals(hex(MessageDigest.getInstance("SHA-256")
                    .digest(signers[0].toByteArray())))) {
                throw new VerificationException("Shizuku 官方签名校验失败，请重新下载");
            }
            return;
        }
        PackageInfo installed = installedPackage(job.app, job.packageName(), flags);
        if (archive.getLongVersionCode() != job.version || job.version <= installed.getLongVersionCode()) {
            throw new VerificationException("安装包版本与更新信息不符，请重新检查更新");
        }
        Signature[] installedSigners = installed.signingInfo == null ? null
                : installed.signingInfo.getApkContentsSigners();
        if (installedSigners != null && installedSigners.length > 0) {
            for (Signature candidate : signers) {
                for (Signature current : installedSigners) {
                    if (candidate != null && candidate.equals(current)) return;
                }
            }
        }
        throw new VerificationException("签名与已安装版本不一致，请使用原安装渠道的安装包");
    }

    private static String hex(byte[] bytes) {
        StringBuilder result = new StringBuilder(bytes.length * 2);
        for (byte value : bytes) result.append(String.format(Locale.ROOT, "%02x", value & 0xff));
        return result.toString();
    }

    private static android.content.SharedPreferences sessions(Context app) {
        return app.getSharedPreferences("pending_install", Context.MODE_PRIVATE);
    }

    private static void restoreSession(Context context) {
        if (active != null) return;
        Context app = context.getApplicationContext();
        android.content.SharedPreferences saved = sessions(app);
        int id = saved.getInt("id", -1);
        if (id < 0) return;
        long version = saved.getLong("version", 0);
        InstallJob job = new InstallJob(app, saved.getBoolean("shizuku", false) ? null :
                new UpdateInfo(true, "", version, "", "", "", "", ""));
        job.sessionId = id;
        job.targetVersion = version;
        job.previousInstall = saved.getLong("previous", 0);
        job.startedAt = saved.getLong("started", 0);
        job.apk = new File(app.getCacheDir(), job.shizuku ? "install-shizuku.apk" : "install-update.apk");
        job.status = "正在核对系统安装状态…";
        active = job;
        scheduleReconcile(job, 250);
    }

    private static void saveSession(InstallJob job, int id) throws IOException {
        PackageInfo target = job.app.getPackageManager().getPackageArchiveInfo(job.apk.getPath(), 0);
        if (target == null) throw new IOException("无法读取目标版本");
        job.targetVersion = target.getLongVersionCode();
        job.startedAt = System.currentTimeMillis();
        try {
            job.previousInstall = installedPackage(job.app, job.packageName(), 0).lastUpdateTime;
        } catch (PackageManager.NameNotFoundException ignored) {}
        if (!sessions(job.app).edit().putInt("id", id).putBoolean("shizuku", job.shizuku)
                .putLong("version", job.targetVersion).putLong("previous", job.previousInstall)
                .putLong("started", job.startedAt).commit()) throw new IOException("无法保存安装会话");
    }

    static void onResume(MainActivity activity) {
        foreground = activity;
        restoreSession(activity);
        render();
        InstallJob job = active;
        if (job == null) return;
        if (job.sessionId >= 0) {
            if (job.confirmation != null) showConfirmation(job);
            else scheduleReconcile(job, 250);
        } else if (job.apk != null && !job.committing) {
            if (job.awaitingPermission && !job.app.getPackageManager().canRequestPackageInstalls()) {
                finish(job, "请开启「允许来自此来源的应用」后重试，安装包已保留", false);
            } else {
                advance(job);
            }
        }
    }

    static void onPause(MainActivity activity) {
        if (foreground == activity) foreground = null;
    }

    static void onActivityResult(int request) {
        InstallJob job = active;
        if (job == null) return;
        if (request == REQ_INSTALL_CONFIRM && job.confirmShown) {
            armInstallTimeout(job, INSTALL_TIMEOUT_MS);
            scheduleReconcile(job, 250);
        }
    }

    private static void advance(InstallJob job) {
        if (foreground == null) {
            setStatus(job, "安装包已校验，返回此页继续");
            return;
        }
        if (!job.app.getPackageManager().canRequestPackageInstalls()) {
            job.awaitingPermission = true;
            setStatus(job, "请允许安装此来源的应用");
            Intent settings = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:" + job.app.getPackageName()));
            try {
                foreground.startActivityForResult(settings, REQ_INSTALL_PERMISSION);
            } catch (RuntimeException e) {
                finish(job, "请在系统设置中允许本应用安装未知来源应用后重试", false);
            }
            return;
        }
        job.awaitingPermission = false;
        job.committing = true;
        setStatus(job, "正在准备系统安装…");
        MANUAL.execute(() -> prepareSession(job));
    }

    private static void prepareSession(InstallJob job) {
        PackageInstaller installer = job.app.getPackageManager().getPackageInstaller();
        int id = -1;
        try {
            PackageInstaller.SessionParams params =
                    new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
            params.setAppPackageName(job.packageName());
            params.setSize(job.apk.length());
            id = installer.createSession(params);
            int sessionId = id;
            saveSession(job, id);
            try (PackageInstaller.Session session = installer.openSession(id);
                 FileInputStream in = new FileInputStream(job.apk)) {
                try (OutputStream out = session.openWrite("package.apk", 0, job.apk.length())) {
                    byte[] bytes = new byte[8192];
                    int count;
                    while ((count = in.read(bytes)) != -1) out.write(bytes, 0, count);
                    session.fsync(out);
                }
                Intent callback = new Intent(job.app, UpdateInstallReceiver.class)
                        .setAction(UpdateInstallReceiver.ACTION_INSTALL_RESULT)
                        .putExtra("shizuku_install", job.shizuku);
                int flags = PendingIntent.FLAG_UPDATE_CURRENT;
                if (android.os.Build.VERSION.SDK_INT >= 31) flags |= PendingIntent.FLAG_MUTABLE;
                PendingIntent pending = PendingIntent.getBroadcast(job.app, id, callback, flags);
                MAIN.post(() -> {
                    job.sessionId = sessionId;
                    armInstallTimeout(job, INSTALL_TIMEOUT_MS);
                });
                session.commit(pending.getIntentSender());
            }
        } catch (Exception e) {
            DiagLog.log("Update", "创建安装会话失败 " + e);
            abandon(installer, id);
            if (id >= 0 && sessions(job.app).getInt("id", -1) == id) sessions(job.app).edit().clear().apply();
            MAIN.post(() -> finish(job, "系统未能准备安装，请检查可用空间和安装权限后重试", false));
        }
    }

    static void onInstallStatus(Context context, int sessionId, int status, String diagnostic,
                                Intent confirmation, boolean shizuku) {
        restoreSession(context);
        InstallJob job = active;
        DiagLog.log("Update", "安装会话 " + sessionId + " status=" + status + " " + diagnostic);
        if (job == null) {
            if (status == PackageInstaller.STATUS_SUCCESS) {
                new File(context.getCacheDir(), shizuku ? "install-shizuku.apk" : "install-update.apk").delete();
                android.widget.Toast.makeText(context, installMessage(shizuku, status, diagnostic),
                        android.widget.Toast.LENGTH_LONG).show();
            }
            return;
        }
        if (job.sessionId != sessionId) return;
        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            if (job.confirmShown) return;
            if (confirmation == null) {
                finish(job, "系统未提供安装确认，请检查安装权限后重试", true);
                return;
            }
            job.confirmation = confirmation;
            armInstallTimeout(job, CONFIRM_TIMEOUT_MS);
            setStatus(job, "请在系统弹窗中确认安装");
            showConfirmation(job);
            return;
        }
        if (status == PackageInstaller.STATUS_SUCCESS) job.apk.delete();
        finish(job, installMessage(job.shizuku, status, diagnostic), false);
    }

    private static void showConfirmation(InstallJob job) {
        if (foreground == null || job.confirmShown || job.confirmation == null) return;
        try {
            foreground.startActivityForResult(job.confirmation, REQ_INSTALL_CONFIRM);
            job.confirmShown = true;
            armInstallTimeout(job, CONFIRM_TIMEOUT_MS);
            job.confirmation = null;
        } catch (RuntimeException e) {
            finish(job, "无法打开系统安装界面，请检查安装权限后重试", true);
        }
    }

    private static void armInstallTimeout(InstallJob job, long delay) {
        scheduleReconcile(job, delay);
    }

    private static void scheduleReconcile(InstallJob job, long delay) {
        MAIN.removeCallbacks(job.reconcileTask);
        long age = System.currentTimeMillis() - job.startedAt;
        long remaining = age < 0 ? 0 : Math.max(0, MAX_SESSION_MS - age);
        MAIN.postDelayed(job.reconcileTask, Math.min(delay, remaining));
    }

    private static boolean installedTarget(InstallJob job) {
        try {
            PackageInfo installed = installedPackage(job.app, job.packageName(), 0);
            return installed.getLongVersionCode() >= job.targetVersion
                    && (!job.shizuku || installed.lastUpdateTime != job.previousInstall);
        } catch (PackageManager.NameNotFoundException ignored) { return false; }
    }

    private static void reconcile(InstallJob job) {
        if (active != job || job.sessionId < 0) return;
        long age = System.currentTimeMillis() - job.startedAt;
        boolean expired = age < 0 || age >= MAX_SESSION_MS;
        boolean found = false;
        boolean busy = false;
        try {
            for (PackageInstaller.SessionInfo info : job.app.getPackageManager().getPackageInstaller().getMySessions()) {
                if (info.getSessionId() == job.sessionId) {
                    found = true;
                    busy = info.isActive();
                    break;
                }
            }
            if (installedTarget(job)) {
                job.apk.delete();
                finish(job, installMessage(job.shizuku, PackageInstaller.STATUS_SUCCESS, ""), false);
                return;
            }
        } catch (RuntimeException e) {
            DiagLog.log("Update", "无法读取安装会话 " + e);
            if (expired) finish(job, "无法确认安装结果，请在系统安装器中查看后重试", false);
            else scheduleReconcile(job, 4000);
            return;
        }
        if (found) {
            job.sessionMissingSince = -1;
            // Pending confirmation can look inactive. Only the user may cancel it.
            if (expired) {
                finish(job, busy ? "系统仍在安装或安全扫描，请等待系统结果后再试"
                        : "安装仍待处理，请在系统安装器中确认或取消后重试，安装包已保留", false);
                return;
            }
            if (!busy && age >= CONFIRM_TIMEOUT_MS && foreground != null && !job.offeredRecovery) {
                job.offeredRecovery = true;
                new android.app.AlertDialog.Builder(foreground)
                        .setTitle("安装尚未完成")
                        .setMessage("若正在确认安装或安全扫描，请继续等待。若系统安装页已关闭，可取消本次安装后重试。")
                        .setNegativeButton("继续等待", null)
                        .setPositiveButton("取消本次安装", (dialog, which) -> cancelInactive(job)).show();
            }
            setStatus(job, busy ? "系统正在安装或安全扫描…" : "请在系统安装器中确认或取消安装");
            scheduleReconcile(job, busy ? 2500 : 4000);
            return;
        }
        long now = SystemClock.elapsedRealtime();
        if (job.sessionMissingSince < 0) job.sessionMissingSince = now;
        long remaining = SESSION_GRACE_MS - (now - job.sessionMissingSince);
        if (!expired && remaining > 0) scheduleReconcile(job, remaining);
        else finish(job, "安装未完成，请重新点击安装并在系统弹窗中确认", false);
    }

    private static void cancelInactive(InstallJob job) {
        if (active != job) return;
        try {
            PackageInstaller installer = job.app.getPackageManager().getPackageInstaller();
            PackageInstaller.SessionInfo info = installer.getSessionInfo(job.sessionId);
            if (info != null && !info.isActive() && !installedTarget(job)) {
                installer.abandonSession(job.sessionId);
                finish(job, "已取消安装，安装包已保留，可重新点击安装", false);
                return;
            }
        } catch (RuntimeException e) {
            DiagLog.log("Update", "取消安装失败 " + e);
        }
        reconcile(job);
    }

    private static void abandon(PackageInstaller installer, int id) {
        if (id < 0) return;
        try {
            installer.abandonSession(id);
        } catch (RuntimeException ignored) {}
    }

    private static void finish(InstallJob job, String message, boolean abandonSession) {
        if (active != job) return;
        if (job.sessionId >= 0 && sessions(job.app).getInt("id", -1) == job.sessionId) {
            sessions(job.app).edit().clear().apply();
        }
        MAIN.removeCallbacks(job.reconcileTask);
        if (abandonSession) {
            int sessionId = job.sessionId;
            NETWORK.execute(() -> abandon(job.app.getPackageManager().getPackageInstaller(), sessionId));
        }
        active = null;
        render();
        if (foreground != null) foreground.showInstallMessage(message);
        else android.widget.Toast.makeText(job.app, message, android.widget.Toast.LENGTH_LONG).show();
    }

    private static void setStatus(InstallJob job, String status) {
        job.status = status;
        render();
    }

    private static void render() {
        if (foreground != null) {
            InstallJob job = active;
            foreground.renderInstallStatus(job != null, job != null && job.shizuku, job == null ? "" : job.status);
        }
    }

    private static String installMessage(boolean shizuku, int status, String diagnostic) {
        switch (status) {
            case PackageInstaller.STATUS_SUCCESS:
                return shizuku ? "Shizuku 已安装，请打开 Shizuku 完成配对和启动" : "桌宠已更新";
            case PackageInstaller.STATUS_FAILURE_CONFLICT:
                return "安装包与已安装应用的签名或版本冲突，请使用原安装渠道的安装包";
            case PackageInstaller.STATUS_FAILURE_ABORTED:
                return "安装已取消，请重新点击安装并在系统弹窗中确认";
            case PackageInstaller.STATUS_FAILURE_BLOCKED:
                return "系统拦截了安装，请检查未知来源安装权限和系统安全提示";
            case PackageInstaller.STATUS_FAILURE_STORAGE:
                return "手机空间不足，请清理存储后重试";
            case PackageInstaller.STATUS_FAILURE_INCOMPATIBLE:
                return "安装包与此设备不兼容，请检查系统版本";
            case PackageInstaller.STATUS_FAILURE_INVALID:
                if (diagnostic != null && diagnostic.toLowerCase(Locale.ROOT).contains("sign")) {
                    return "签名与已安装版本不一致，请使用原安装渠道的安装包";
                }
                return "系统判定安装包无效，请重新检查更新";
            default:
                return "系统未完成安装，请检查安装权限后重试";
        }
    }

    private static String networkError(Exception e) {
        if (e instanceof NoSourceException) e = (Exception) e.getCause();
        if (e instanceof VerificationException) return e.getMessage();
        if (e instanceof SocketTimeoutException) return "连接或下载超时，请切换网络后重试";
        if (e instanceof java.net.UnknownHostException) return "无法连接下载源，请检查网络后重试";
        if (e instanceof javax.net.ssl.SSLException) return "无法建立安全连接，请检查手机时间或切换网络后重试";
        if (e instanceof org.json.JSONException) return "版本信息格式有误，请稍后再试";
        if (e instanceof IOException && e.getMessage() != null
                && (e.getMessage().startsWith("下载") || e.getMessage().startsWith("安装包")
                || e.getMessage().startsWith("无法保存"))) return e.getMessage();
        return "暂时无法获取文件，请检查网络和可用空间后重试";
    }
}
