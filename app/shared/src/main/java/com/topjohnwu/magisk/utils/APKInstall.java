package com.topjohnwu.magisk.utils;

import static android.content.pm.PackageInstaller.EXTRA_SESSION_ID;
import static android.content.pm.PackageInstaller.EXTRA_STATUS;
import static android.content.pm.PackageInstaller.STATUS_FAILURE_INVALID;
import static android.content.pm.PackageInstaller.STATUS_PENDING_USER_ACTION;
import static android.content.pm.PackageInstaller.STATUS_SUCCESS;

import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageInstaller.SessionParams;
import android.os.Build;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

public final class APKInstall {

    private static void checkInterrupted() throws InterruptedIOException {
        if (Thread.currentThread().isInterrupted())
            throw new InterruptedIOException("APK installation cancelled");
    }

    public static void transfer(InputStream in, OutputStream out) throws IOException {
        var buffer = new byte[8192];
        int read;
        while ((read = in.read(buffer)) >= 0) {
            checkInterrupted();
            if (read == 0) throw new IOException("Empty APK read");
            out.write(buffer, 0, read);
        }
    }

    public static void registerReceiver(
            Context context, BroadcastReceiver receiver, IntentFilter filter) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            // noinspection InlinedApi
            context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            context.registerReceiver(receiver, filter);
        }
    }

    public interface Writer {
        // The caller owns the source. The installation owns the destination.
        void write(OutputStream out) throws IOException;
    }

    public static final class Result {
        private static final Result INSTALLED = new Result(null);

        public final Intent userAction;

        private Result(Intent action) {
            userAction = action;
        }

        public boolean isInstalled() {
            return this == INSTALLED;
        }

        public static Result fromStatus(Intent intent) throws IOException {
            int status = intent.getIntExtra(EXTRA_STATUS, STATUS_FAILURE_INVALID);
            if (status == STATUS_SUCCESS) return INSTALLED;
            if (status == STATUS_PENDING_USER_ACTION) {
                Object action = intent.getParcelableExtra(Intent.EXTRA_INTENT);
                if (action instanceof Intent confirmation) return new Result(confirmation);
                throw new IOException("Missing package installation confirmation");
            }
            throw new IOException("Package installation failed with status " + status);
        }
    }

    public static Result install(Context context, File apk) throws IOException {
        long length = apk.length();
        if (length <= 0) throw new IOException("Missing or empty APK");
        return install(context, out -> {
            try (var in = new FileInputStream(apk)) {
                transfer(in, out);
                if (in.getChannel().position() != length) throw new IOException("APK size changed");
            }
        });
    }

    public static Result install(Context context, Writer writer) throws IOException {
        return install(context, null, null, null, writer);
    }

    // Worker thread. A writer must finish and close its input before the session is sealed.
    public static Result install(Context context, String pkg, Runnable onFailure,
                                 Runnable onSuccess, Writer writer) throws IOException {
        checkInterrupted();
        var app = context.getApplicationContext();
        var installer = app.getPackageManager().getPackageInstaller();
        var params = new SessionParams(SessionParams.MODE_FULL_INSTALL);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            params.setRequireUserAction(SessionParams.USER_ACTION_NOT_REQUIRED);
        }
        var receiver = new InstallReceiver(app, pkg, onSuccess, onFailure);
        int id = installer.createSession(params);
        try {
            try (var session = installer.openSession(id)) {
                try (var out = session.openWrite(receiver.action, 0, -1)) {
                    writer.write(out);
                    checkInterrupted();
                    session.fsync(out);
                }
                checkInterrupted();
                receiver.commit(session, id);
            }
            return receiver.awaitResult();
        } catch (IOException | RuntimeException | Error e) {
            receiver.abort(installer, id, e);
            throw e;
        }
    }

    private static final class InstallReceiver extends BroadcastReceiver {
        private final Context app;
        private final String packageName;
        private final Runnable onSuccess;
        private final Runnable onFailure;
        private final CountDownLatch ready = new CountDownLatch(1);
        private final String action = UUID.randomUUID().toString();
        private int sessionId;
        private boolean registered;
        private boolean finished;
        private Result result;
        private IOException failure;

        InstallReceiver(Context app, String packageName, Runnable onSuccess, Runnable onFailure) {
            this.app = app;
            this.packageName = packageName;
            this.onSuccess = onSuccess;
            this.onFailure = onFailure;
        }

        synchronized void commit(PackageInstaller.Session session, int id) throws IOException {
            sessionId = id;
            registerReceiver(app, this, new IntentFilter(action));
            registered = true;
            if (packageName != null) {
                var filter = new IntentFilter(Intent.ACTION_PACKAGE_ADDED);
                filter.addDataScheme("package");
                registerReceiver(app, this, filter);
            }
            // PackageInstaller supplies status and user action extras at delivery.
            int flags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) flags |= PendingIntent.FLAG_MUTABLE;
            var intent = new Intent(action).setPackage(app.getPackageName());
            var pending = PendingIntent.getBroadcast(app, 0, intent, flags);
            checkInterrupted();
            session.commit(pending.getIntentSender());
        }

        @Override
        public synchronized void onReceive(Context context, Intent intent) {
            if (finished) return;
            if (Intent.ACTION_PACKAGE_ADDED.equals(intent.getAction())) {
                var data = intent.getData();
                if (packageName == null || data == null ||
                        !packageName.equals(data.getSchemeSpecificPart())) return;
                result = Result.INSTALLED;
            } else if (action.equals(intent.getAction())) {
                if (intent.getIntExtra(EXTRA_SESSION_ID, -1) != sessionId) return;
                try {
                    result = Result.fromStatus(intent);
                } catch (IOException e) {
                    failure = e;
                    // A malformed pending confirmation can leave an open session.
                    // Never use a caller-supplied extra as the abandonment target.
                    abandon(app.getPackageManager().getPackageInstaller(), sessionId, e);
                }
            } else {
                return;
            }

            // Keep listening after a prompt when the caller needs the final outcome.
            boolean pending = failure == null && !result.isInstalled();
            if (!pending || (onSuccess == null && onFailure == null)) {
                finished = true;
                unregister();
            }
            try {
                if (!pending) {
                    var callback = failure == null ? onSuccess : onFailure;
                    if (callback != null) callback.run();
                }
            } finally {
                ready.countDown();
            }
        }

        Result awaitResult() throws IOException {
            try {
                if (!ready.await(30, TimeUnit.SECONDS))
                    throw new IOException("Timed out waiting for the package installer");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                var interrupted = new InterruptedIOException("APK installation cancelled");
                interrupted.initCause(e);
                throw interrupted;
            }
            synchronized (this) {
                if (failure != null) throw failure;
                return result;
            }
        }

        private void unregister() {
            if (registered) {
                registered = false;
                app.unregisterReceiver(this);
            }
        }

        synchronized void abort(PackageInstaller installer, int id, Throwable error) {
            if (finished) return;
            finished = true;
            try {
                unregister();
            } catch (RuntimeException e) {
                error.addSuppressed(e);
            }
            abandon(installer, id, error);
        }

        private static void abandon(PackageInstaller installer, int id, Throwable error) {
            try {
                installer.abandonSession(id);
            } catch (RuntimeException e) {
                error.addSuppressed(e);
            }
        }
    }
}
