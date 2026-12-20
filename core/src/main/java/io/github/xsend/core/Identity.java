package io.github.xsend.core;

import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x509.BasicConstraints;
import org.bouncycastle.asn1.x509.ExtendedKeyUsage;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.KeyPurposeId;
import org.bouncycastle.asn1.x509.KeyUsage;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.jce.provider.BouncyCastleProvider;
import org.bouncycastle.operator.ContentSigner;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.Security;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.Base64;
import java.util.Date;
import java.util.concurrent.TimeUnit;

public final class Identity {
    private static final BouncyCastleProvider BC = new BouncyCastleProvider();

    private final X509Certificate certificate;
    private final PrivateKey privateKey;
    private final String fingerprint;
    private final String certificateBase64;

    private Identity(X509Certificate certificate, PrivateKey privateKey) throws XsendException {
        this.certificate = certificate;
        this.privateKey = privateKey;
        byte[] encoded;
        try {
            encoded = certificate.getEncoded();
        } catch (Exception e) {
            throw new XsendException("identity_error", "Could not encode certificate", e);
        }
        this.fingerprint = CryptoUtil.sha256Hex(encoded);
        this.certificateBase64 = Base64.getEncoder().encodeToString(encoded);
    }

    public static Identity loadOrCreate(Path appDataDir) throws XsendException {
        try {
            Files.createDirectories(appDataDir);
            Path certFile = appDataDir.resolve("identity.crt.pem");
            Path keyFile = appDataDir.resolve("identity.key.pem");
            if (Files.isRegularFile(certFile) && Files.isRegularFile(keyFile)) {
                X509Certificate cert = parseCertificate(Files.readAllBytes(certFile));
                PrivateKey key = parsePrivateKey(Files.readAllBytes(keyFile));
                byte[] probe = "xsend-identity-check".getBytes(StandardCharsets.UTF_8);
                byte[] signature = CryptoUtil.sign(key, probe);
                if (!CryptoUtil.verify(cert.getPublicKey(), probe, signature)) {
                    throw new XsendException("identity_error", "Identity certificate and private key do not match");
                }
                return new Identity(cert, key);
            }
            Identity generated = generate();
            writeAtomically(certFile, pem("CERTIFICATE", generated.certificate.getEncoded()).getBytes(StandardCharsets.US_ASCII));
            writeAtomically(keyFile, pem("PRIVATE KEY", generated.privateKey.getEncoded()).getBytes(StandardCharsets.US_ASCII));
            restrict(certFile);
            restrict(keyFile);
            return generated;
        } catch (XsendException e) {
            throw e;
        } catch (Exception e) {
            throw new XsendException("identity_error", "Could not load or create device identity", e);
        }
    }

    private static Identity generate() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(new ECGenParameterSpec("secp256r1"), new SecureRandom());
        KeyPair keyPair = generator.generateKeyPair();

        X500Name subject = new X500Name("CN=Xsend Device");
        BigInteger serial = new BigInteger(127, new SecureRandom()).add(BigInteger.ONE);
        long now = System.currentTimeMillis();
        Date notBefore = new Date(now - TimeUnit.DAYS.toMillis(1));
        Date notAfter = new Date(now + TimeUnit.DAYS.toMillis(3650));

        JcaX509v3CertificateBuilder builder = new JcaX509v3CertificateBuilder(
                subject, serial, notBefore, notAfter, subject, keyPair.getPublic());
        builder.addExtension(Extension.basicConstraints, true, new BasicConstraints(false));
        builder.addExtension(Extension.keyUsage, true, new KeyUsage(KeyUsage.digitalSignature));
        builder.addExtension(Extension.extendedKeyUsage, false,
                new ExtendedKeyUsage(new KeyPurposeId[]{KeyPurposeId.id_kp_serverAuth, KeyPurposeId.id_kp_clientAuth}));

        ContentSigner signer = new JcaContentSignerBuilder("SHA256withECDSA")
                .setProvider(BC)
                .build(keyPair.getPrivate());
        X509Certificate cert = new JcaX509CertificateConverter()
                .setProvider(BC)
                .getCertificate(builder.build(signer));
        cert.checkValidity(new Date());
        return new Identity(cert, keyPair.getPrivate());
    }

    private static X509Certificate parseCertificate(byte[] pemBytes) throws Exception {
        String pem = new String(pemBytes, StandardCharsets.US_ASCII);
        byte[] der = decodePem(pem);
        CertificateFactory factory = CertificateFactory.getInstance("X.509");
        return (X509Certificate) factory.generateCertificate(new ByteArrayInputStream(der));
    }

    private static PrivateKey parsePrivateKey(byte[] pemBytes) throws Exception {
        String pem = new String(pemBytes, StandardCharsets.US_ASCII);
        byte[] der = decodePem(pem);
        KeyFactory factory = KeyFactory.getInstance("EC");
        return factory.generatePrivate(new PKCS8EncodedKeySpec(der));
    }

    private static byte[] decodePem(String pem) {
        String body = pem.replace("-----BEGIN CERTIFICATE-----", "")
                .replace("-----END CERTIFICATE-----", "")
                .replace("-----BEGIN PRIVATE KEY-----", "")
                .replace("-----END PRIVATE KEY-----", "")
                .replaceAll("\\s", "");
        return Base64.getDecoder().decode(body);
    }

    private static String pem(String type, byte[] der) {
        String body = Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII)).encodeToString(der);
        return "-----BEGIN " + type + "-----\n" + body + "\n-----END " + type + "-----\n";
    }

    private static void writeAtomically(Path target, byte[] bytes) throws IOException {
        Path tmp = target.resolveSibling(target.getFileName().toString() + ".tmp");
        Files.write(tmp, bytes);
        try {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static void restrict(Path path) {
        File file = path.toFile();
        file.setReadable(false, false);
        file.setReadable(true, true);
        file.setWritable(false, false);
        file.setWritable(true, true);
    }

    public X509Certificate getCertificate() { return certificate; }
    public PrivateKey getPrivateKey() { return privateKey; }
    public PublicKey getPublicKey() { return certificate.getPublicKey(); }
    public String getFingerprint() { return fingerprint; }
    public String getCertificateBase64() { return certificateBase64; }
    public String shortId() { return fingerprint.substring(0, 12); }
}
