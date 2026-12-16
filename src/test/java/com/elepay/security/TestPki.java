package com.elepay.security;

import java.io.OutputStream;
import java.math.BigInteger;
import java.net.InetAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.spec.ECGenParameterSpec;
import java.io.ByteArrayInputStream;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import org.bouncycastle.asn1.ASN1EncodableVector;
import org.bouncycastle.asn1.DERBitString;
import org.bouncycastle.asn1.DERSequence;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x509.AlgorithmIdentifier;
import org.bouncycastle.asn1.x509.BasicConstraints;
import org.bouncycastle.asn1.x509.ExtendedKeyUsage;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.ExtensionsGenerator;
import org.bouncycastle.asn1.x509.GeneralName;
import org.bouncycastle.asn1.x509.GeneralNames;
import org.bouncycastle.asn1.x509.KeyPurposeId;
import org.bouncycastle.asn1.x509.KeyUsage;
import org.bouncycastle.asn1.x509.SubjectPublicKeyInfo;
import org.bouncycastle.asn1.x509.TBSCertificate;
import org.bouncycastle.asn1.x509.Time;
import org.bouncycastle.asn1.x509.V3TBSCertificateGenerator;
import org.bouncycastle.asn1.x9.X9ObjectIdentifiers;
import org.bouncycastle.asn1.ASN1Integer;

/**
 * Throwaway test PKI (P-256, built with bcprov's ASN.1 classes only): a CA, a server certificate for 127.0.0.1 /
 * localhost and a client certificate, written to PKCS12 stores.
 */
public final class TestPki {

    public static final char[] PASSWORD = "test-store-password".toCharArray();

    public record Issued(KeyPair keyPair, X509Certificate certificate) {}

    public final Issued ca;
    public final Issued server;
    public final Issued client;
    public final Issued rogueCa;
    public final Issued rogueClient;

    public TestPki() throws Exception {
        ca = selfSigned("CN=ELEPAY Test CA");
        server = issue(ca, "CN=localhost", false, true);
        client = issue(ca, "CN=elepay-core-client", false, false);
        rogueCa = selfSigned("CN=Rogue CA");
        rogueClient = issue(rogueCa, "CN=rogue-client", false, false);
    }

    public Path keyStore(Path dir, String name, Issued leaf, Issued issuer) throws Exception {
        KeyStore ks = KeyStore.getInstance("PKCS12");
        ks.load(null, PASSWORD);
        ks.setKeyEntry("key", leaf.keyPair().getPrivate(), PASSWORD,
                new java.security.cert.Certificate[] {leaf.certificate(), issuer.certificate()});
        return write(ks, dir.resolve(name));
    }

    public Path trustStore(Path dir, String name, X509Certificate... anchors) throws Exception {
        KeyStore ks = KeyStore.getInstance("PKCS12");
        ks.load(null, PASSWORD);
        for (int i = 0; i < anchors.length; i++) {
            ks.setCertificateEntry("anchor-" + i, anchors[i]);
        }
        return write(ks, dir.resolve(name));
    }

    private static Path write(KeyStore ks, Path file) throws Exception {
        try (OutputStream out = Files.newOutputStream(file)) {
            ks.store(out, PASSWORD);
        }
        return file;
    }

    private static KeyPair ecKeyPair() throws Exception {
        KeyPairGenerator g = KeyPairGenerator.getInstance("EC");
        g.initialize(new ECGenParameterSpec("secp256r1"));
        return g.generateKeyPair();
    }

    private static Issued selfSigned(String dn) throws Exception {
        KeyPair kp = ecKeyPair();
        X500Name name = new X500Name(dn);
        ExtensionsGenerator ext = new ExtensionsGenerator();
        ext.addExtension(Extension.basicConstraints, true, new BasicConstraints(true));
        ext.addExtension(Extension.keyUsage, true, new KeyUsage(KeyUsage.keyCertSign | KeyUsage.cRLSign));
        return new Issued(kp, sign(name, name, kp, kp.getPrivate(), ext));
    }

    private static Issued issue(Issued issuer, String dn, boolean ca, boolean serverCert) throws Exception {
        KeyPair kp = ecKeyPair();
        ExtensionsGenerator ext = new ExtensionsGenerator();
        ext.addExtension(Extension.basicConstraints, true, new BasicConstraints(ca));
        ext.addExtension(Extension.keyUsage, true, new KeyUsage(KeyUsage.digitalSignature));
        ext.addExtension(Extension.extendedKeyUsage, false,
                new ExtendedKeyUsage(serverCert ? KeyPurposeId.id_kp_serverAuth : KeyPurposeId.id_kp_clientAuth));
        if (serverCert) {
            ext.addExtension(Extension.subjectAlternativeName, false, new GeneralNames(new GeneralName[] {
                    new GeneralName(GeneralName.dNSName, "localhost"),
                    new GeneralName(GeneralName.iPAddress, InetAddress.getByName("127.0.0.1").getHostAddress())}));
        }
        X500Name issuerName = X500Name.getInstance(issuer.certificate().getSubjectX500Principal().getEncoded());
        return new Issued(kp, sign(issuerName, new X500Name(dn), kp, issuer.keyPair().getPrivate(), ext));
    }

    private static X509Certificate sign(X500Name issuer, X500Name subject, KeyPair subjectKeys, PrivateKey signer,
                                        ExtensionsGenerator ext) throws Exception {
        AlgorithmIdentifier sigAlg = new AlgorithmIdentifier(X9ObjectIdentifiers.ecdsa_with_SHA256);
        V3TBSCertificateGenerator tbsGen = new V3TBSCertificateGenerator();
        tbsGen.setSerialNumber(new ASN1Integer(new BigInteger(64, new SecureRandom()).abs().add(BigInteger.ONE)));
        tbsGen.setIssuer(issuer);
        tbsGen.setSubject(subject);
        Instant now = Instant.now();
        tbsGen.setStartDate(new Time(Date.from(now.minus(Duration.ofHours(1)))));
        tbsGen.setEndDate(new Time(Date.from(now.plus(Duration.ofDays(2)))));
        tbsGen.setSignature(sigAlg);
        tbsGen.setSubjectPublicKeyInfo(SubjectPublicKeyInfo.getInstance(subjectKeys.getPublic().getEncoded()));
        tbsGen.setExtensions(ext.generate());
        TBSCertificate tbs = tbsGen.generateTBSCertificate();

        Signature s = Signature.getInstance("SHA256withECDSA");
        s.initSign(signer);
        s.update(tbs.getEncoded());
        ASN1EncodableVector v = new ASN1EncodableVector();
        v.add(tbs);
        v.add(sigAlg);
        v.add(new DERBitString(s.sign()));
        byte[] der = new DERSequence(v).getEncoded();
        return (X509Certificate) CertificateFactory.getInstance("X.509").generateCertificate(new ByteArrayInputStream(der));
    }
}
