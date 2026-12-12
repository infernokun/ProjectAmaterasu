package com.infernokun.amaterasu.services.alt;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509ExtendedTrustManager;
import java.net.Socket;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.cert.CertificateEncodingException;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.HexFormat;
import java.util.Locale;
import java.util.function.Supplier;

/**
 * TLS for agents with self-signed certificates: the certificate is checked by its SHA-256 fingerprint instead of a
 * CA. Each connection carries an {@link Expectation}: the pinned fingerprint, or none on first contact, when any
 * certificate is taken and what it was is recorded for pinning. A mismatch fails the handshake, so nothing (no
 * token) is sent. Blocking clients bind the expectation to the calling thread ({@link #with}); async clients get a
 * context for one expectation ({@link #context(Expectation)}).
 */
public final class PinnedTls {
    private static final ThreadLocal<Expectation> CURRENT = new ThreadLocal<>();

    private PinnedTls() {
    }

    /** What one connection should present, and what it did. */
    public static final class Expectation {
        private final String expected;
        private volatile String presented;

        /** {@code expected} null: nothing pinned yet, any certificate is taken. */
        public Expectation(String expected) {
            this.expected = expected == null || expected.isBlank() ? null : normalize(expected);
        }

        public String expected() {
            return expected;
        }

        /** The fingerprint the server presented, or null when no handshake happened (a pooled connection). */
        public String presented() {
            return presented;
        }

        public boolean firstContact() {
            return expected == null;
        }
    }

    /** The server presented another certificate than the pinned one. */
    public static final class Mismatch extends CertificateException {
        private final String expected;
        private final String presented;

        Mismatch(String expected, String presented) {
            super("The certificate's SHA-256 fingerprint " + presented + " is not the pinned " + expected);
            this.expected = expected;
            this.presented = presented;
        }

        public String expected() {
            return expected;
        }

        public String presented() {
            return presented;
        }
    }

    /** The mismatch behind a failed call, or null when it failed for another reason. */
    public static Mismatch mismatchIn(Throwable error) {
        for (Throwable t = error; t != null; t = t.getCause() == t ? null : t.getCause()) {
            if (t instanceof Mismatch found) {
                return found;
            }
        }
        return null;
    }

    /** Runs a blocking call with this expectation bound for every handshake it makes on this thread. */
    public static <T> T with(Expectation expectation, Supplier<T> call) {
        Expectation previous = CURRENT.get();
        CURRENT.set(expectation);
        try {
            return call.get();
        } finally {
            if (previous == null) {
                CURRENT.remove();
            } else {
                CURRENT.set(previous);
            }
        }
    }

    /** For blocking clients: each handshake checks the expectation bound to its thread; none bound is refused. */
    public static SSLContext threadBound() {
        return context(CURRENT::get);
    }

    /** For one connection, such as a websocket opened by an async client. */
    public static SSLContext context(Expectation expectation) {
        return context(() -> expectation);
    }

    private static SSLContext context(Supplier<Expectation> expectations) {
        try {
            SSLContext context = SSLContext.getInstance("TLS");
            context.init(null, new TrustManager[]{new PinningManager(expectations)}, null);
            return context;
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Could not create the TLS context", e);
        }
    }

    /** AA:BB:... in upper case, as the agents log and report it. */
    public static String fingerprint(X509Certificate certificate) throws CertificateEncodingException {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(certificate.getEncoded());
            return HexFormat.ofDelimiter(":").withUpperCase().formatHex(digest);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** A fingerprint as typed or stored, in the AA:BB:... form. */
    public static String normalize(String fingerprint) {
        String hex = fingerprint.replaceAll("[^0-9A-Fa-f]", "").toUpperCase(Locale.ROOT);
        return hex.length() % 2 == 0 ? HexFormat.ofDelimiter(":").withUpperCase().formatHex(HexFormat.of().parseHex(hex)) : hex;
    }

    // An extended trust manager, so the JDK adds no host name check: the pin is the check
    private static final class PinningManager extends X509ExtendedTrustManager {
        private final Supplier<Expectation> expectations;

        PinningManager(Supplier<Expectation> expectations) {
            this.expectations = expectations;
        }

        private void verify(X509Certificate[] chain) throws CertificateException {
            Expectation expectation = expectations.get();
            if (expectation == null) {
                throw new CertificateException("No certificate pin was given for this connection");
            }
            if (chain == null || chain.length == 0) {
                throw new CertificateException("The server presented no certificate");
            }
            String presented = fingerprint(chain[0]);
            expectation.presented = presented;
            if (expectation.expected != null && !expectation.expected.equals(presented)) {
                throw new Mismatch(expectation.expected, presented);
            }
        }

        @Override public void checkServerTrusted(X509Certificate[] chain, String authType, Socket socket) throws CertificateException { verify(chain); }
        @Override public void checkServerTrusted(X509Certificate[] chain, String authType, SSLEngine engine) throws CertificateException { verify(chain); }
        @Override public void checkServerTrusted(X509Certificate[] chain, String authType) throws CertificateException { verify(chain); }
        @Override public void checkClientTrusted(X509Certificate[] chain, String authType, Socket socket) throws CertificateException { refuse(); }
        @Override public void checkClientTrusted(X509Certificate[] chain, String authType, SSLEngine engine) throws CertificateException { refuse(); }
        @Override public void checkClientTrusted(X509Certificate[] chain, String authType) throws CertificateException { refuse(); }
        @Override public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }

        private static void refuse() throws CertificateException {
            throw new CertificateException("Not a server");
        }
    }
}
