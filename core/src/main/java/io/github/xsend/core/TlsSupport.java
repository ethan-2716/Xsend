package io.github.xsend.core;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

public final class TlsSupport {
    private TlsSupport() {}

    public static SSLContext createContext(Identity identity) throws XsendException {
        try {
            char[] pass = "xsend-local".toCharArray();
            KeyStore keyStore = KeyStore.getInstance("PKCS12");
            keyStore.load(null, null);
            keyStore.setKeyEntry("identity", identity.getPrivateKey(), pass,
                    new java.security.cert.Certificate[]{identity.getCertificate()});
            KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            kmf.init(keyStore, pass);
            SSLContext context = SSLContext.getInstance("TLS");
            // TLS-layer trust is intentionally deferred: the protocol checks the
            // certificate fingerprint against a pin or the pairing code before any
            // file data is accepted.
            context.init(kmf.getKeyManagers(), new TrustManager[]{new AcceptAllTrustManager()}, new SecureRandom());
            return context;
        } catch (Exception e) {
            throw new XsendException("tls_error", "Could not initialize TLS identity", e);
        }
    }

    public static SSLServerSocket createServerSocket(SSLContext context, int port) throws XsendException {
        try {
            SSLServerSocket server = (SSLServerSocket) context.getServerSocketFactory().createServerSocket();
            server.setReuseAddress(true);
            server.bind(new InetSocketAddress(port), 32);
            configureServer(server);
            return server;
        } catch (IOException e) {
            throw new XsendException("network_error", "Could not listen on TCP port " + port, e);
        }
    }

    static SSLSocket connect(SSLContext context, String host, int port, int connectTimeoutMs, int readTimeoutMs)
            throws XsendException {
        SSLSocket socket = null;
        try {
            socket = (SSLSocket) context.getSocketFactory().createSocket();
            socket.setTcpNoDelay(true);
            socket.connect(new InetSocketAddress(host, port), connectTimeoutMs);
            configure(socket);
            socket.setSoTimeout(readTimeoutMs);
            socket.startHandshake();
            return socket;
        } catch (IOException e) {
            if (socket != null) {
                try { socket.close(); } catch (IOException ignored) {}
            }
            throw new XsendException("network_error", "Could not connect to " + host + ":" + port, e);
        }
    }


    private static void configureServer(SSLServerSocket socket) {
        List<String> supported = Arrays.asList(socket.getSupportedProtocols());
        List<String> protocols = new ArrayList<>();
        for (String wanted : new String[]{"TLSv1.3", "TLSv1.2"}) {
            if (supported.contains(wanted)) protocols.add(wanted);
        }
        if (!protocols.isEmpty()) socket.setEnabledProtocols(protocols.toArray(new String[0]));

        List<String> suites = new ArrayList<>();
        for (String suite : socket.getSupportedCipherSuites()) {
            String upper = suite.toUpperCase(java.util.Locale.ROOT);
            if (upper.contains("ANON") || upper.contains("NULL") || upper.contains("3DES")) continue;
            if (upper.contains("_GCM_") || upper.contains("CHACHA20")) suites.add(suite);
        }
        if (!suites.isEmpty()) socket.setEnabledCipherSuites(suites.toArray(new String[0]));
    }

    static void configure(SSLSocket socket) {
        List<String> supported = Arrays.asList(socket.getSupportedProtocols());
        List<String> protocols = new ArrayList<>();
        for (String wanted : new String[]{"TLSv1.3", "TLSv1.2"}) {
            if (supported.contains(wanted)) protocols.add(wanted);
        }
        if (!protocols.isEmpty()) socket.setEnabledProtocols(protocols.toArray(new String[0]));

        List<String> suites = new ArrayList<>();
        for (String suite : socket.getSupportedCipherSuites()) {
            String upper = suite.toUpperCase(java.util.Locale.ROOT);
            if (upper.contains("ANON") || upper.contains("NULL") || upper.contains("3DES")) continue;
            if (upper.contains("_GCM_") || upper.contains("CHACHA20")) {
                suites.add(suite);
            }
        }
        if (!suites.isEmpty()) socket.setEnabledCipherSuites(suites.toArray(new String[0]));
    }

    static String peerCertificateFingerprint(SSLSocket socket) throws XsendException {
        try {
            java.security.cert.Certificate[] chain = socket.getSession().getPeerCertificates();
            if (chain == null || chain.length == 0 || !(chain[0] instanceof X509Certificate)) {
                throw new XsendException("tls_error", "Peer did not present an X.509 certificate");
            }
            return CryptoUtil.sha256Hex(chain[0].getEncoded());
        } catch (XsendException e) {
            throw e;
        } catch (Exception e) {
            throw new XsendException("tls_error", "Could not read peer certificate", e);
        }
    }

    static X509Certificate peerCertificate(SSLSocket socket) throws XsendException {
        try {
            return (X509Certificate) socket.getSession().getPeerCertificates()[0];
        } catch (Exception e) {
            throw new XsendException("tls_error", "Could not read peer certificate", e);
        }
    }

    private static final class AcceptAllTrustManager implements X509TrustManager {
        @Override public void checkClientTrusted(X509Certificate[] chain, String authType) {}
        @Override public void checkServerTrusted(X509Certificate[] chain, String authType) {}
        @Override public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
    }
}
