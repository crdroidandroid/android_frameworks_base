package android.security.trickystore;

import android.os.Build;
import android.util.Log;

import com.android.internal.org.bouncycastle.asn1.ASN1Boolean;
import com.android.internal.org.bouncycastle.asn1.ASN1Encodable;
import com.android.internal.org.bouncycastle.asn1.ASN1EncodableVector;
import com.android.internal.org.bouncycastle.asn1.ASN1Enumerated;
import com.android.internal.org.bouncycastle.asn1.ASN1Integer;
import com.android.internal.org.bouncycastle.asn1.ASN1ObjectIdentifier;
import com.android.internal.org.bouncycastle.asn1.ASN1OctetString;
import com.android.internal.org.bouncycastle.asn1.ASN1Sequence;
import com.android.internal.org.bouncycastle.asn1.ASN1TaggedObject;
import com.android.internal.org.bouncycastle.asn1.DEROctetString;
import com.android.internal.org.bouncycastle.asn1.DERSequence;
import com.android.internal.org.bouncycastle.asn1.DERTaggedObject;
import com.android.internal.org.bouncycastle.asn1.x509.AlgorithmIdentifier;
import com.android.internal.org.bouncycastle.asn1.x509.AuthorityKeyIdentifier;
import com.android.internal.org.bouncycastle.asn1.x509.Extension;
import com.android.internal.org.bouncycastle.asn1.x509.SubjectKeyIdentifier;
import com.android.internal.org.bouncycastle.cert.X509CertificateHolder;
import com.android.internal.org.bouncycastle.cert.X509v3CertificateBuilder;
import com.android.internal.org.bouncycastle.crypto.digests.SHA256Digest;
import com.android.internal.org.bouncycastle.crypto.params.ECDomainParameters;
import com.android.internal.org.bouncycastle.crypto.params.ECPrivateKeyParameters;
import com.android.internal.org.bouncycastle.crypto.params.RSAKeyParameters;
import com.android.internal.org.bouncycastle.crypto.params.RSAPrivateCrtKeyParameters;
import com.android.internal.org.bouncycastle.crypto.signers.ECDSASigner;
import com.android.internal.org.bouncycastle.crypto.signers.RSADigestSigner;
import com.android.internal.org.bouncycastle.jcajce.provider.asymmetric.ec.BCECPrivateKey;
import com.android.internal.org.bouncycastle.jcajce.provider.asymmetric.util.ECUtil;
import com.android.internal.org.bouncycastle.jce.ECNamedCurveTable;
import com.android.internal.org.bouncycastle.jce.spec.ECNamedCurveParameterSpec;
import com.android.internal.org.bouncycastle.jce.spec.ECParameterSpec;
import com.android.internal.org.bouncycastle.operator.ContentSigner;
import com.android.internal.org.bouncycastle.operator.DefaultSignatureAlgorithmIdentifierFinder;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.interfaces.ECPrivateKey;
import java.security.interfaces.RSAPrivateCrtKey;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * @hide
 */
public final class CertificateHacker {
    private static final String TAG = "CertificateHacker";

    private static final Map<String, String> sLeafAlgorithms = new ConcurrentHashMap<>();

    private CertificateHacker() {}

    public static void clearLeafAlgorithms() {
        sLeafAlgorithms.clear();
    }

    public static Certificate[] hackCertificateChain(Certificate[] chain) {
        return hackCertificateChain(chain, null);
    }

    public static Certificate[] hackCertificateChain(Certificate[] chain, String[] packages) {
        if (chain == null || chain.length == 0) {
            return chain;
        }

        try {
            if (!(chain[0] instanceof X509Certificate)) return chain;
            X509Certificate leaf = (X509Certificate) chain[0];

            byte[] extensionBytes = leaf.getExtensionValue(
                CertificateGenerator.ATTESTATION_OID.getId());
            if (extensionBytes == null) {
                return chain;
            }

            X509CertificateHolder leafHolder = new X509CertificateHolder(leaf.getEncoded());
            Extension extension = leafHolder.getExtension(CertificateGenerator.ATTESTATION_OID);
            ASN1Sequence sequence = ASN1Sequence.getInstance(extension.getExtnValue().getOctets());
            ASN1Encodable[] encodables = sequence.toArray();
            if (encodables.length < 8 || !(encodables[7] instanceof ASN1Sequence)) {
                Log.w(TAG, "Invalid attestation KeyDescription structure");
                return chain;
            }
            ASN1Sequence teeEnforced = (ASN1Sequence) encodables[7];

            // Attestation-ID (hardware identity) overrides, keyed by KeyMint tag
            // number. The leaf's real BRAND/DEVICE/PRODUCT/MANUFACTURER/MODEL tags are
            // replaced with the process's (possibly spoofed) Build values so the
            // certified identity and the GMS-visible Build fields stay in agreement.
            Map<Integer, byte[]> attestationIdOverrides = getAttestationIdOverrides();

            ASN1EncodableVector vector = new ASN1EncodableVector();
            ASN1Encodable originalRootOfTrust = null;

            for (ASN1Encodable element : teeEnforced) {
                ASN1TaggedObject taggedObject = (ASN1TaggedObject) element;
                int tagNo = taggedObject.getTagNo();
                if (tagNo == 704) {
                    originalRootOfTrust = taggedObject.getBaseObject().toASN1Primitive();
                } else if (tagNo == 705 || tagNo == 706 || tagNo == 718 || tagNo == 719) {
                    // Real KeyMint already reports these; hackAttestExtension() re-adds
                    // them with the configured values, so keeping the originals would
                    // emit each tag twice.
                } else if (attestationIdOverrides.containsKey(tagNo)) {
                    // Dropped here; the spoofed replacement is added back in
                    // hackAttestExtension() so the certified identity and the
                    // GMS-visible Build fields can't disagree.
                } else {
                    vector.add(taggedObject);
                }
            }

            String algorithm = leaf.getPublicKey().getAlgorithm();
            KeyBoxManager keyboxManager = TrickyStoreService.getInstance().getKeyBoxManager();
            KeyBoxManager.KeyBox keybox = keyboxManager.getKeybox(algorithm);
            if (keybox == null) {
                String alternate = "EC".equalsIgnoreCase(algorithm) ? "RSA" : "EC";
                keybox = keyboxManager.getKeybox(alternate);
            }
            if (keybox == null) {
                Log.e(TAG, "No issuer keybox for subject algorithm: " + algorithm);
                return chain;
            }

            // A certificate already signed by the active keybox should not be
            // signed again on each retrieval. Re-signing ECDSA produces new
            // bytes and makes getCertificate()/getCertificateChain() diverge.
            if (chain.length > 1 && chain[1] instanceof X509Certificate
                    && keybox.certificates.get(0) instanceof X509Certificate) {
                X509Certificate storedIssuer = (X509Certificate) keybox.certificates.get(0);
                if (java.util.Arrays.equals(chain[1].getEncoded(), storedIssuer.getEncoded())) {
                    try {
                        leaf.verify(storedIssuer.getPublicKey());
                        return chain;
                    } catch (Exception ignored) {
                        // Issuer appears to match but signature does not.
                    }
                }
            }
            List<Certificate> certificates = new ArrayList<>(keybox.certificates);
            X509v3CertificateBuilder builder = new X509v3CertificateBuilder(
                keybox.getIssuerSubject(),
                leafHolder.getSerialNumber(),
                leafHolder.getNotBefore(),
                leafHolder.getNotAfter(),
                leafHolder.getSubject(),
                leafHolder.getSubjectPublicKeyInfo()
            );

            String issuerAlgorithm = keybox.keyPair.getPrivate().getAlgorithm();
            String signatureAlgorithm;
            if ("EC".equalsIgnoreCase(issuerAlgorithm)) {
                signatureAlgorithm = "SHA256withECDSA";
            } else if ("RSA".equalsIgnoreCase(issuerAlgorithm)) {
                signatureAlgorithm = "SHA256withRSA";
            } else {
                Log.e(TAG, "Unsupported issuer signing algorithm: " + issuerAlgorithm);
                return chain;
            }
            ContentSigner signer = createBCSigner(
                    signatureAlgorithm, keybox.keyPair.getPrivate());

            Extension hackedExtension = hackAttestExtension(
                originalRootOfTrust, vector, encodables, attestationIdOverrides, packages);

            // Keep the leaf's original extension order (KeyUsage, then attestation)
            // instead of moving the attestation extension to the front.
            for (Object oid : leafHolder.getExtensions().getExtensionOIDs()) {
                String oidString = oid.toString();
                if (oidString.equals(CertificateGenerator.ATTESTATION_OID.getId())) {
                    builder.addExtension(hackedExtension);
                } else if (oidString.equals(Extension.authorityKeyIdentifier.getId())) {
                    X509CertificateHolder issuerHolder = new X509CertificateHolder(
                            keybox.certificates.get(0).getEncoded());
                    Extension subjectKeyId =
                            issuerHolder.getExtension(Extension.subjectKeyIdentifier);
                    byte[] issuerKeyId = subjectKeyId != null
                            ? SubjectKeyIdentifier.getInstance(
                                    subjectKeyId.getParsedValue()).getKeyIdentifier()
                            : MessageDigest.getInstance("SHA-1").digest(
                                    issuerHolder.getSubjectPublicKeyInfo()
                                            .getPublicKeyData().getBytes());
                    builder.addExtension(Extension.authorityKeyIdentifier,
                            leafHolder.getExtension(
                                    Extension.authorityKeyIdentifier).isCritical(),
                            new AuthorityKeyIdentifier(issuerKeyId));
                } else {
                    builder.addExtension(leafHolder.getExtension(
                        new ASN1ObjectIdentifier(oidString)));
                }
            }

            X509CertificateHolder builtHolder = builder.build(signer);
            CertificateFactory certFactory = CertificateFactory.getInstance("X.509");
            X509Certificate hackedLeaf = (X509Certificate) certFactory.generateCertificate(
                new ByteArrayInputStream(builtHolder.getEncoded()));

            // Confirm that the issuer material actually verifies the new certificate.
            hackedLeaf.verify(((X509Certificate) keybox.certificates.get(0)).getPublicKey());
            List<Certificate> result = new ArrayList<>();
            result.add(hackedLeaf);
            result.addAll(certificates);
            return result.toArray(new Certificate[0]);
        } catch (Exception e) {
            Log.e(TAG, "Failed to hack certificate chain", e);
            return chain;
        }
    }

    private static ContentSigner createBCSigner(String algorithm, PrivateKey privateKey) throws Exception {
        AlgorithmIdentifier sigAlgId = new DefaultSignatureAlgorithmIdentifierFinder().find(algorithm);

        if (privateKey instanceof BCECPrivateKey) {
            BCECPrivateKey bcKey = (BCECPrivateKey) privateKey;
            ECParameterSpec ecSpec = bcKey.getParameters();
            if (ecSpec != null) {
                ECDomainParameters domainParams = new ECDomainParameters(
                    ecSpec.getCurve(), ecSpec.getG(), ecSpec.getN(), ecSpec.getH());
                ECPrivateKeyParameters keyParam = new ECPrivateKeyParameters(bcKey.getD(), domainParams);
                return new ECContentSigner(sigAlgId, keyParam);
            } else {
                ECNamedCurveParameterSpec namedSpec = ECNamedCurveTable.getParameterSpec("secp256r1");
                ECDomainParameters domainParams = new ECDomainParameters(
                    namedSpec.getCurve(), namedSpec.getG(), namedSpec.getN(), namedSpec.getH());
                ECPrivateKeyParameters keyParam = new ECPrivateKeyParameters(bcKey.getD(), domainParams);
                return new ECContentSigner(sigAlgId, keyParam);
            }
        } else if (privateKey instanceof ECPrivateKey) {
            ECPrivateKeyParameters keyParam = (ECPrivateKeyParameters) ECUtil.generatePrivateKeyParameter(privateKey);
            return new ECContentSigner(sigAlgId, keyParam);
        } else if (privateKey instanceof RSAPrivateCrtKey) {
            RSAPrivateCrtKey rsaKey = (RSAPrivateCrtKey) privateKey;
            RSAKeyParameters keyParam = new RSAPrivateCrtKeyParameters(
                    rsaKey.getModulus(), rsaKey.getPublicExponent(),
                    rsaKey.getPrivateExponent(), rsaKey.getPrimeP(),
                    rsaKey.getPrimeQ(), rsaKey.getPrimeExponentP(),
                    rsaKey.getPrimeExponentQ(), rsaKey.getCrtCoefficient());
            return new RSAContentSigner(sigAlgId, keyParam);
        }

        throw new IllegalArgumentException("Unsupported key type: " + privateKey.getClass());
    }

    private static class ECContentSigner implements ContentSigner {
        private final AlgorithmIdentifier algId;
        private final ECPrivateKeyParameters keyParam;
        private final ByteArrayOutputStream stream;

        ECContentSigner(AlgorithmIdentifier algId, ECPrivateKeyParameters keyParam) {
            this.algId = algId;
            this.keyParam = keyParam;
            this.stream = new ByteArrayOutputStream();
        }

        @Override
        public AlgorithmIdentifier getAlgorithmIdentifier() {
            return algId;
        }

        @Override
        public OutputStream getOutputStream() {
            return stream;
        }

        @Override
        public byte[] getSignature() {
            try {
                byte[] data = stream.toByteArray();
                MessageDigest digest = MessageDigest.getInstance("SHA-256");
                byte[] hash = digest.digest(data);

                ECDSASigner signer = new ECDSASigner();
                signer.init(true, keyParam);
                BigInteger[] sig = signer.generateSignature(hash);

                ASN1EncodableVector v = new ASN1EncodableVector();
                v.add(new ASN1Integer(sig[0]));
                v.add(new ASN1Integer(sig[1]));
                return new DERSequence(v).getEncoded();
            } catch (Exception e) {
                throw new RuntimeException("Failed to generate ECDSA signature", e);
            }
        }
    }

    private static class RSAContentSigner implements ContentSigner {
        private final AlgorithmIdentifier algId;
        private final RSAKeyParameters keyParam;
        private final ByteArrayOutputStream stream;

        RSAContentSigner(AlgorithmIdentifier algId, RSAKeyParameters keyParam) {
            this.algId = algId;
            this.keyParam = keyParam;
            this.stream = new ByteArrayOutputStream();
        }

        @Override
        public AlgorithmIdentifier getAlgorithmIdentifier() {
            return algId;
        }

        @Override
        public OutputStream getOutputStream() {
            return stream;
        }

        @Override
        public byte[] getSignature() {
            try {
                byte[] data = stream.toByteArray();
                RSADigestSigner signer = new RSADigestSigner(new SHA256Digest());
                signer.init(true, keyParam);
                signer.update(data, 0, data.length);
                return signer.generateSignature();
            } catch (Exception e) {
                throw new RuntimeException("Failed to generate RSA signature", e);
            }
        }
    }

    /**
     * Hardware-identity (attestation-ID) overrides, keyed by KeyMint tag number
     * (710 BRAND, 711 DEVICE, 712 PRODUCT, 716 MANUFACTURER, 717 MODEL).
     *
     * These tags are cross-checked against the hardware-rooted RKP provisioning
     * data, which cannot be spoofed, so they carry the real *_FOR_ATTESTATION
     * device identity rather than the PIF-spoofed Build fields.
     */
    private static Map<Integer, byte[]> getAttestationIdOverrides() {
        Map<Integer, byte[]> overrides = new HashMap<>();
        putIdentityOverride(overrides, 710, realAttestationId(Build.BRAND_FOR_ATTESTATION, Build.BRAND));
        putIdentityOverride(overrides, 711, realAttestationId(Build.DEVICE_FOR_ATTESTATION, Build.DEVICE));
        putIdentityOverride(overrides, 712, realAttestationId(Build.PRODUCT_FOR_ATTESTATION, Build.PRODUCT));
        putIdentityOverride(overrides, 716, realAttestationId(Build.MANUFACTURER_FOR_ATTESTATION, Build.MANUFACTURER));
        putIdentityOverride(overrides, 717, realAttestationId(Build.MODEL_FOR_ATTESTATION, Build.MODEL));
        return overrides;
    }

    private static String realAttestationId(String forAttestation, String fallback) {
        return (forAttestation == null || forAttestation.isEmpty()
                || "unknown".equalsIgnoreCase(forAttestation)) ? fallback : forAttestation;
    }

    private static void putIdentityOverride(Map<Integer, byte[]> overrides, int tag, String value) {
        if (value == null || value.isEmpty()) {
            return;
        }
        overrides.put(tag, value.getBytes(StandardCharsets.UTF_8));
    }

    private static Extension hackAttestExtension(
            ASN1Encodable originalRootOfTrust,
            ASN1EncodableVector vector,
            ASN1Encodable[] originalEncodables,
            Map<Integer, byte[]> attestationIdOverrides,
            String[] packages) throws Exception {

        byte[] bootKey = rootOfTrustOctet(originalRootOfTrust, 0);
        if (AttestationUtils.isNullOrZeroBootKey(bootKey)) {
            bootKey = AttestationUtils.getBootKey();
        }

        byte[] bootHash = rootOfTrustOctet(originalRootOfTrust, 3);
        if (AttestationUtils.isNullOrZeroBootHash(bootHash)) {
            bootHash = AttestationUtils.getBootHash();
        }

        // Older Keymaster versions encode RootOfTrust without verifiedBootHash.
        // Keep the original layout instead of unconditionally adding a fourth field.
        boolean hasBootHash = !(originalRootOfTrust instanceof ASN1Sequence)
                || ((ASN1Sequence) originalRootOfTrust).size() >= 4;

        ASN1EncodableVector rot = new ASN1EncodableVector();
        rot.add(new DEROctetString(bootKey));
        rot.add(ASN1Boolean.TRUE);
        rot.add(new ASN1Enumerated(0));
        if (hasBootHash) rot.add(new DEROctetString(bootHash));
        DERSequence hackedRootOfTrust = new DERSequence(rot);

        final int[] patchLevels = AttestationUtils.getPatchLevels(packages);

        // Collect everything by tag so the list is emitted in ascending tag order,
        // like real KeyMint output.
        java.util.TreeMap<Integer, ASN1Encodable> ordered = new java.util.TreeMap<>();
        for (int i = 0; i < vector.size(); i++) {
            ASN1TaggedObject t = (ASN1TaggedObject) vector.get(i);
            ordered.put(t.getTagNo(), t);
        }
        ordered.put(718, new DERTaggedObject(true, 718,
            new ASN1Integer(patchLevels[1])));
        ordered.put(719, new DERTaggedObject(true, 719,
            new ASN1Integer(patchLevels[2])));
        ordered.put(706, new DERTaggedObject(true, 706,
            new ASN1Integer(patchLevels[0])));
        ordered.put(705, new DERTaggedObject(true, 705,
            new ASN1Integer(AttestationUtils.getOsVersion())));
        ordered.put(704, new DERTaggedObject(704, hackedRootOfTrust));

        // Re-add the hardware identity tags dropped in hackCertificateChain().
        for (Map.Entry<Integer, byte[]> entry : attestationIdOverrides.entrySet()) {
            ordered.put(entry.getKey(), new DERTaggedObject(true, entry.getKey(),
                new DEROctetString(entry.getValue())));
        }

        ASN1EncodableVector orderedVector = new ASN1EncodableVector();
        for (ASN1Encodable e : ordered.values()) {
            orderedVector.add(e);
        }

        DERSequence hackedEnforced = new DERSequence(orderedVector);
        originalEncodables[7] = hackedEnforced;
        addMissingSoftwareModuleHash(originalEncodables);
        DERSequence hackedSequence = new DERSequence(originalEncodables);
        DEROctetString hackedOctets = new DEROctetString(hackedSequence);

        return new Extension(CertificateGenerator.ATTESTATION_OID, false, hackedOctets);
    }

    private static void addMissingSoftwareModuleHash(ASN1Encodable[] keyDescription)
            throws Exception {
        if (keyDescription.length < 8
                || !(keyDescription[6] instanceof ASN1Sequence)
                || ASN1Integer.getInstance(keyDescription[0]).getValue().intValue() < 400
                || ASN1Integer.getInstance(keyDescription[2]).getValue().intValue() < 400) {
            return;
        }

        ASN1Sequence sw = (ASN1Sequence) keyDescription[6];
        java.util.TreeMap<Integer, ASN1Encodable> fields = new java.util.TreeMap<>();
        for (ASN1Encodable entry : sw) {
            ASN1TaggedObject tagged = ASN1TaggedObject.getInstance(entry);
            fields.put(tagged.getTagNo(), tagged);
        }
        if (fields.containsKey(724)) {
            return;
        }

        byte[] moduleHash = AttestationUtils.getModuleHash();
        if (moduleHash == null) {
            return;
        }
        fields.put(724, new DERTaggedObject(true, 724,
                new DEROctetString(moduleHash)));
        ASN1EncodableVector software = new ASN1EncodableVector();
        for (ASN1Encodable entry : fields.values()) {
            software.add(entry);
        }
        keyDescription[6] = new DERSequence(software);
    }

    private static byte[] rootOfTrustOctet(ASN1Encodable rootOfTrust, int index) {
        try {
            ASN1Sequence sequence = ASN1Sequence.getInstance(rootOfTrust);
            if (sequence == null || sequence.size() <= index) {
                return null;
            }
            byte[] value = ASN1OctetString.getInstance(sequence.getObjectAt(index)).getOctets();
            return value.length == 0 ? null : value;
        } catch (Exception e) {
            return null;
        }
    }

    public static void storeLeafAlgorithm(String alias, int uid, String algorithm) {
        sLeafAlgorithms.put(alias + "_" + uid, algorithm);
    }

    public static String getLeafAlgorithm(String alias, int uid) {
        return sLeafAlgorithms.remove(alias + "_" + uid);
    }
}
