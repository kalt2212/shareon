package app.shareon;

import app.shareon.core.ManagedState;
import app.shareon.core.ProfileTrust;
import app.shareon.core.ProfileTrustKt;
import app.shareon.core.SmbConnection;
import org.bouncycastle.asn1.x509.BasicConstraints;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.GeneralName;
import org.bouncycastle.asn1.x509.GeneralNames;
import org.bouncycastle.x509.X509V3CertificateGenerator;

import java.math.BigInteger;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.cert.X509Certificate;
import java.util.Date;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.security.auth.x500.X500Principal;

/** In-memory issuer for the loopback server. No global provider or JVM trust-store changes. */
final class ProfileDavFixture {
    final SSLContext server;
    private final KeyStore profile;

    ProfileDavFixture() throws Exception {
        KeyPairGenerator keys = KeyPairGenerator.getInstance("RSA");
        keys.initialize(2048);
        KeyPair issuer = keys.generateKeyPair();
        KeyPair leaf = keys.generateKeyPair();
        X509Certificate root = certificate(issuer, issuer, true);
        X509Certificate peer = certificate(leaf, issuer, false);
        profile = KeyStore.getInstance("PKCS12");
        profile.load(null, null);
        profile.setCertificateEntry("profile", root);

        KeyStore identity = KeyStore.getInstance("PKCS12");
        identity.load(null, null);
        char[] password = new char[0];
        identity.setKeyEntry("peer", leaf.getPrivate(), password, new X509Certificate[]{peer, root});
        KeyManagerFactory managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        managers.init(identity, password);
        // This peer models an external server. Robolectric can put Conscrypt first on Linux,
        // where that provider relies on reflective access to java.net during this handshake.
        server = SSLContext.getInstance("TLS", "SunJSSE");
        server.init(managers.getKeyManagers(), null, null);
    }

    // Use core's existing JVM overload with the synthetic profile instead of AndroidCAStore.
    ProfileTrust trust(ManagedState state, SmbConnection connection) {
        return ProfileTrustKt.profileTrustFor(state, connection, () -> profile);
    }

    // bcprov is already on the app test classpath. Keys and certificates live only for this JVM.
    @SuppressWarnings("deprecation")
    private static X509Certificate certificate(KeyPair subject, KeyPair issuer, boolean ca) throws Exception {
        X509V3CertificateGenerator cert = new X509V3CertificateGenerator();
        long now = System.currentTimeMillis();
        cert.setSerialNumber(BigInteger.valueOf(ca ? 1 : 2));
        cert.setIssuerDN(new X500Principal("CN=Fixture Root"));
        cert.setSubjectDN(new X500Principal(ca ? "CN=Fixture Root" : "CN=Fixture Peer"));
        cert.setNotBefore(new Date(now - 86400000L));
        cert.setNotAfter(new Date(now + 86400000L));
        cert.setPublicKey(subject.getPublic());
        cert.setSignatureAlgorithm("SHA256withRSA");
        cert.addExtension(Extension.basicConstraints, true, new BasicConstraints(ca));
        if (!ca) {
            cert.addExtension(Extension.subjectAlternativeName, false,
                    new GeneralNames(new GeneralName(GeneralName.iPAddress, "127.0.0.1")));
        }
        return cert.generate(issuer.getPrivate());
    }
}
