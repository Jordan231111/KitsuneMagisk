package com.topjohnwu.magisk.update;

import android.content.Context;
import android.os.Build;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.SocketException;
import java.net.URI;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.CertPathValidatorException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;

/** A single connection to a project update origin on stock Android 6 and 7.0. */
final class LegacyUpdateTls {
    private LegacyUpdateTls() {}

    // Self-signed ISRG Root X1 from https://letsencrypt.org/certs/isrgrootx1.der
    private static final String X1 =
            "96bcec06264976f37460779acf28c5a7cfe8a3c0aae11a8ffcee05c0bddf08c6";

    static boolean eligible(URI target, String metadataBase, boolean artifact, int redirects, Exception error) {
        if ((Build.VERSION.SDK_INT != 23 && Build.VERSION.SDK_INT != 24) ||
                !"https".equals(target.getScheme()) || target.getRawUserInfo() != null ||
                target.getRawFragment() != null || target.getPort() != -1) return false;
        if (artifact) {
            // Only reached after UpdateClient has reverified the signed release URL.
            if (redirects == 0 || !"release-assets.githubusercontent.com".equals(target.getHost())) return false;
        } else {
            if (!"raw.githubusercontent.com".equals(target.getHost())) return false;
            String url = target.toASCIIString();
            if (!url.equals(metadataBase + "stable.json") && !url.equals(metadataBase + "beta.json") &&
                    !url.equals(metadataBase + "canary.json")) return false;
        }
        // OkHttp can report an unreachable IPv6 route first, with the IPv4
        // handshake attached as a suppressed exception. Require missing-anchor
        // evidence and reject mixed certificate failures in either order.
        boolean missing = missingAnchor(error);
        if (!missing && !(error instanceof SocketException)) return false;
        for (Throwable other : error.getSuppressed()) {
            if (other instanceof SocketException) continue;
            if (!missingAnchor(other)) return false;
            missing = true;
        }
        return missing;
    }

    private static boolean missingAnchor(Throwable error) {
        if (!(error instanceof SSLHandshakeException)) return false;
        // Conscrypt on API 23/24 reports this as an unspecified validator error.
        // Do not retry hostname, time, protocol, pinning or other handshake failures.
        Throwable cause = error.getCause();
        for (int depth = 0; cause != null && depth < 8; depth++, cause = cause.getCause()) {
            if (cause instanceof CertPathValidatorException)
                return "Trust anchor for certification path not found.".equals(cause.getMessage());
        }
        return false;
    }

    static HttpURLConnection open(Context context, UpdateClient.Connections connections, URI target)
            throws IOException {
        byte[] encoded = UpdateFiles.ownAsset(context, "isrg-root-x1.der", 4096);
        if (!X1.equals(UpdateMetadata.sha256(encoded))) throw new IOException("Invalid update TLS root");
        try {
            X509Certificate root = (X509Certificate) CertificateFactory.getInstance("X.509")
                    .generateCertificate(new ByteArrayInputStream(encoded));
            root.checkValidity();
            KeyStore store = KeyStore.getInstance(KeyStore.getDefaultType());
            store.load(null, null);
            store.setCertificateEntry("isrg-root-x1", root);
            TrustManagerFactory factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            factory.init(store);
            TrustManager[] managers = factory.getTrustManagers();
            if (managers.length != 1 || !(managers[0] instanceof X509TrustManager))
                throw new IOException("Update TLS validation unavailable");
            SSLContext tls = SSLContext.getInstance("TLS");
            tls.init(null, managers, null);
            return connections.openWithTls(target.toURL(), tls.getSocketFactory(), (X509TrustManager) managers[0]);
        } catch (GeneralSecurityException e) {
            throw new IOException("Cannot prepare update TLS validation", e);
        }
    }
}
