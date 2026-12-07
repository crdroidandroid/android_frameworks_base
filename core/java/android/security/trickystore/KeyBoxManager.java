package android.security.trickystore;

import android.util.Log;

import com.android.internal.org.bouncycastle.asn1.ASN1InputStream;
import com.android.internal.org.bouncycastle.asn1.ASN1ObjectIdentifier;
import com.android.internal.org.bouncycastle.asn1.ASN1Primitive;
import com.android.internal.org.bouncycastle.asn1.pkcs.PrivateKeyInfo;
import com.android.internal.org.bouncycastle.asn1.pkcs.RSAPrivateKey;
import com.android.internal.org.bouncycastle.asn1.sec.ECPrivateKey;
import com.android.internal.org.bouncycastle.asn1.x9.ECNamedCurveTable;
import com.android.internal.org.bouncycastle.asn1.x9.X9ECParameters;
import com.android.internal.org.bouncycastle.asn1.x500.X500Name;
import com.android.internal.org.bouncycastle.cert.X509CertificateHolder;
import com.android.internal.org.bouncycastle.crypto.params.ECDomainParameters;
import com.android.internal.org.bouncycastle.crypto.params.ECPrivateKeyParameters;
import com.android.internal.org.bouncycastle.jcajce.provider.asymmetric.ec.BCECPrivateKey;
import com.android.internal.org.bouncycastle.jce.provider.BouncyCastleProvider;
import com.android.internal.org.bouncycastle.jcajce.provider.asymmetric.ec.KeyFactorySpi.EC;
import com.android.internal.org.bouncycastle.jcajce.provider.asymmetric.rsa.KeyFactorySpi;

import org.xmlpull.v1.XmlPullParser;
import org.xmlpull.v1.XmlPullParserFactory;

import java.io.ByteArrayInputStream;
import java.io.StringReader;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.security.SecureRandom;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.cert.CertificateEncodingException;
import java.security.cert.X509Certificate;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.RSAPrivateCrtKeySpec;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Locale;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * @hide
 */
public class KeyBoxManager {
    private static final String TAG = "KeyBoxManager";

    private volatile Map<String, KeyBox> mKeyboxes = Collections.emptyMap();

    private static final Pattern PEM_HEADER = Pattern.compile("-----BEGIN ([^-]+)-----");
    private static final Pattern XML_COMMENT = Pattern.compile("<!--.*?-->", Pattern.DOTALL);
    // Remove invisible copy/paste markers before XML and PEM parsing.
    private static final Pattern ZERO_WIDTH = Pattern.compile("[\\u200B-\\u200D\\u2060\\uFEFF]");

    /** @hide */
    public static class KeyBox {
        public final KeyPair keyPair;
        public final List<Certificate> certificates;
        private volatile X500Name mIssuerSubject;

        public KeyBox(KeyPair keyPair, List<Certificate> certificates) {
            this.keyPair = keyPair;
            this.certificates = Collections.unmodifiableList(new ArrayList<>(certificates));
        }

        public X500Name getIssuerSubject() throws java.io.IOException,
                CertificateEncodingException {
            X500Name subject = mIssuerSubject;
            if (subject != null) return subject;
            synchronized (this) {
                subject = mIssuerSubject;
                if (subject == null) {
                    subject = new X509CertificateHolder(certificates.get(0).getEncoded())
                            .getSubject();
                    mIssuerSubject = subject;
                }
            }
            return subject;
        }
    }

    public void clear() {
        // Publish a fresh map instead of clearing the map a concurrent attestation
        // might already be reading.
        mKeyboxes = Collections.emptyMap();
        AttestationUtils.invalidateFallbackBootState();
        Log.i(TAG, "Keyboxes cleared");
    }

    public boolean hasKeyboxes() {
        return !mKeyboxes.isEmpty();
    }

    public KeyBox getKeybox(String algorithm) {
        return mKeyboxes.get(algorithm);
    }

    /**
     * Parses [xmlContent] and, if it is acceptable, replaces the loaded keyboxes.
     * A truncated or keyless document leaves the previously loaded keyboxes untouched,
     * so one bad refresh can't take attestation down.
     *
     * @return false if the document was rejected as incomplete, true otherwise
     */
    // Upper bound for a keybox document; real ones are a few KiB.
    private static final int MAX_KEYBOX_XML_CHARS = 1024 * 1024;

    // Reject before parsing: oversized, or declaring a DTD or entities (the
    // classic way to make a small document blow up during expansion). Keyboxes
    // use neither.
    private static boolean unsafeXml(String xml) {
        if (xml.length() > MAX_KEYBOX_XML_CHARS) return true;
        String upper = xml.toUpperCase(Locale.ROOT);
        return upper.contains("<!DOCTYPE") || upper.contains("<!ENTITY");
    }

    public boolean parseKeybox(String xmlContent) {
        // Parse into a private map and publish it at the end, so a concurrent
        // attestation never sees a half-filled or empty keybox mid-refresh.
        // Do not let an accidental null/empty fetch erase a valid configuration.
        if (xmlContent == null || xmlContent.trim().isEmpty()) {
            Log.w(TAG, "Rejecting empty keybox document");
            return false;
        }
        if (unsafeXml(xmlContent)) {
            Log.w(TAG, "Rejecting oversized or unsafe keybox document, keeping the loaded keyboxes");
            return false;
        }
        Map<String, KeyBox> next = new java.util.HashMap<>();
        if (!parseInto(next, xmlContent)) return false;
        mKeyboxes = Collections.unmodifiableMap(next);
        AttestationUtils.invalidateFallbackBootState();
        Log.i(TAG, "Parsed " + next.size() + " validated keyboxes");
        return true;
    }

    /**
     * Validate a prospective keybox without replacing the active configuration or
     * writing files. Returns null when it can be loaded, a reason otherwise.
     */
    public static String validate(String xmlContent) {
        if (xmlContent == null || xmlContent.trim().isEmpty()) return "Keybox is empty";
        if (unsafeXml(xmlContent)) return "Keybox is oversized or contains prohibited XML declarations";
        Map<String, KeyBox> checked = new java.util.HashMap<>();
        return new KeyBoxManager().parseInto(checked, xmlContent)
                ? null : "Keybox is incomplete or contains invalid key material";
    }

    private boolean parseInto(Map<String, KeyBox> next, String xmlContent) {
        // Truncation is detected by well-formedness, not by NumberOfKeyboxes: the root
        // element must have closed for a parse failure to still be usable.
        int depth = 0;
        boolean rootClosed = false;

        try {
            xmlContent = sanitizeXml(xmlContent);
            XmlPullParserFactory factory = XmlPullParserFactory.newInstance();
            XmlPullParser parser = factory.newPullParser();
            parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false);
            parser.setInput(new StringReader(xmlContent));

            int currentKeyIndex = -1;
            String currentAlgorithm = null;
            String privateKeyPem = null;
            List<String> certificatePems = new ArrayList<>();
            StringBuilder privateKeyBuilder = null;
            StringBuilder certBuilder = null;
            boolean inKey = false;
            boolean inPrivateKey = false;
            boolean inCertificateChain = false;
            boolean inCertificate = false;
            boolean inNumberOfKeyboxes = false;
            StringBuilder numberOfKeyboxesBuilder = null;
            Integer declaredKeyboxCount = null;
            // NumberOfKeyboxes counts <Keybox> elements, each of which normally holds
            // both an ECDSA and an RSA <Key>, so count boxes and not keys.
            int parsedKeyboxCount = 0;
            boolean sawKeyboxTag = false;
            boolean boxHasKey = false;
            int parsedKeyCount = 0;

            int eventType = parser.getEventType();
            while (eventType != XmlPullParser.END_DOCUMENT) {
                String tagName = parser.getName();
                if (eventType == XmlPullParser.START_TAG) {
                    depth++;
                } else if (eventType == XmlPullParser.END_TAG && --depth == 0) {
                    rootClosed = true;
                }

                switch (eventType) {
                    case XmlPullParser.START_TAG:
                        if ("Keybox".equals(tagName)) {
                            sawKeyboxTag = true;
                            boxHasKey = false;
                        } else if ("Key".equals(tagName)) {
                            inKey = true;
                            currentKeyIndex++;
                            currentAlgorithm = parser.getAttributeValue(null, "algorithm");
                            privateKeyPem = null;
                            certificatePems.clear();
                            privateKeyBuilder = null;
                            certBuilder = null;
                        } else if ("PrivateKey".equals(tagName) && inKey) {
                            inPrivateKey = true;
                            privateKeyBuilder = new StringBuilder();
                        } else if ("CertificateChain".equals(tagName) && inKey) {
                            inCertificateChain = true;
                        } else if ("Certificate".equals(tagName) && inCertificateChain) {
                            inCertificate = true;
                            certBuilder = new StringBuilder();
                        } else if ("NumberOfKeyboxes".equals(tagName) && !inKey) {
                            inNumberOfKeyboxes = true;
                            numberOfKeyboxesBuilder = new StringBuilder();
                        }
                        break;

                    case XmlPullParser.TEXT:
                        String text = parser.getText();
                        if (text != null) {
                            if (inPrivateKey && privateKeyBuilder != null) {
                                privateKeyBuilder.append(text);
                            } else if (inCertificate && certBuilder != null) {
                                certBuilder.append(text);
                            } else if (inNumberOfKeyboxes && numberOfKeyboxesBuilder != null) {
                                numberOfKeyboxesBuilder.append(text);
                            }
                        }
                        break;

                    case XmlPullParser.END_TAG:
                        if ("PrivateKey".equals(tagName)) {
                            if (privateKeyBuilder != null) {
                                String pem = privateKeyBuilder.toString().trim();
                                if (!pem.isEmpty()) {
                                    privateKeyPem = pem;
                                }
                                privateKeyBuilder = null;
                            }
                            inPrivateKey = false;
                        } else if ("Certificate".equals(tagName)) {
                            if (certBuilder != null) {
                                String pem = certBuilder.toString().trim();
                                if (!pem.isEmpty()) {
                                    certificatePems.add(pem);
                                }
                                certBuilder = null;
                            }
                            inCertificate = false;
                        } else if ("CertificateChain".equals(tagName)) {
                            inCertificateChain = false;
                        } else if ("NumberOfKeyboxes".equals(tagName)) {
                            if (numberOfKeyboxesBuilder != null) {
                                try {
                                    declaredKeyboxCount =
                                            Integer.parseInt(numberOfKeyboxesBuilder.toString().trim());
                                } catch (NumberFormatException ignored) {
                                }
                                numberOfKeyboxesBuilder = null;
                            }
                            inNumberOfKeyboxes = false;
                        } else if ("Key".equals(tagName)) {
                            inKey = false;
                            if (currentAlgorithm == null || privateKeyPem == null
                                    || certificatePems.isEmpty()) {
                                throw new IllegalArgumentException("Incomplete <Key> block");
                            }
                            if (!processKeybox(next, currentAlgorithm, privateKeyPem, certificatePems)) {
                                throw new IllegalArgumentException("Invalid <Key> block: " + currentAlgorithm);
                            }
                            parsedKeyCount++;
                            boxHasKey = true;
                        } else if ("Keybox".equals(tagName)) {
                            if (boxHasKey) parsedKeyboxCount++;
                            boxHasKey = false;
                        }
                        break;
                }

                eventType = parser.next();
            }

            // A document without <Keybox> wrappers holds a single implicit box.
            if (!sawKeyboxTag && parsedKeyCount > 0) parsedKeyboxCount = 1;
            // NumberOfKeyboxes is advisory. Generators disagree on what it counts (the
            // <Keybox> wrappers or the <Key> elements) and some write a value that matches
            // neither, which TEESimulator-RS and AlwaysStrong accept as well: they iterate
            // every <Key> they find. So a mismatch is only logged. A truncated download is
            // caught by the parse failure below, and a document that yields no key at all
            // is still rejected so it can't wipe the loaded keyboxes.
            if (next.isEmpty() || parsedKeyCount == 0 || !rootClosed) {
                Log.e(TAG, "Incomplete or keyless keybox XML; preserving loaded keyboxes");
                return false;
            }
            if (declaredKeyboxCount != null
                    && declaredKeyboxCount != parsedKeyboxCount
                    && declaredKeyboxCount != parsedKeyCount) {
                Log.w(TAG, "Keybox XML declares " + declaredKeyboxCount + " keybox(es), parsed "
                        + parsedKeyboxCount + " box(es) / " + parsedKeyCount
                        + " key(s); NumberOfKeyboxes is advisory, using what parsed");
            }

            return true;
        } catch (Exception e) {
            Log.e(TAG, "Keybox XML rejected; preserving previously loaded keyboxes", e);
            return false;
        }
    }

    /** Validates a complete key and publishes it only into the temporary parse map. */
    private boolean processKeybox(Map<String, KeyBox> target, String algorithm, String privateKeyPem,
            List<String> certificatePems) {
        try {
            String normalizedAlgorithm;
            switch (algorithm.toLowerCase(Locale.ROOT)) {
                case "ec":
                case "ecdsa":
                    normalizedAlgorithm = "EC";
                    break;
                case "rsa":
                    normalizedAlgorithm = "RSA";
                    break;
                default:
                    Log.w(TAG, "Unsupported keybox algorithm: " + algorithm);
                    return false;
            }
            if (target.containsKey(normalizedAlgorithm)) {
                Log.w(TAG, "Duplicate keybox algorithm: " + normalizedAlgorithm);
                return false;
            }

            PrivateKey privateKey = parsePrivateKey(privateKeyPem, normalizedAlgorithm);
            List<Certificate> certificates = new ArrayList<>();
            CertificateFactory factory = CertificateFactory.getInstance("X.509");
            for (String pem : certificatePems) {
                certificates.add(factory.generateCertificate(
                        new ByteArrayInputStream(parsePemContent(pem))));
            }
            if (certificates.isEmpty()) return false;

            if (!normalizedAlgorithm.equalsIgnoreCase(privateKey.getAlgorithm())) {
                Log.e(TAG, "Private key has unexpected algorithm: " + normalizedAlgorithm);
                return false;
            }
            // Certificates can arrive unordered. Find the one matching the private key
            // and reconstruct the complete issuer path before strict validation.
            certificates = orderChain(privateKey, normalizedAlgorithm, certificates);
            X509Certificate issuer = (X509Certificate) certificates.get(0);
            validateCertificateChain(certificates);
            target.put(normalizedAlgorithm,
                    new KeyBox(new KeyPair(issuer.getPublicKey(), privateKey), certificates));
            Log.i(TAG, "Validated keybox for algorithm: " + normalizedAlgorithm);
            return true;
        } catch (Exception e) {
            Log.e(TAG, "Invalid keybox for algorithm: " + algorithm, e);
            return false;
        }
    }

    private static void verifyPrivateKey(PrivateKey privateKey, PublicKey publicKey,
            String algorithm) throws Exception {
        String sigAlgorithm = "EC".equals(algorithm) ? "SHA256withECDSA" : "SHA256withRSA";
        byte[] challenge = new byte[32];
        new SecureRandom().nextBytes(challenge);
        Signature signer = "EC".equals(algorithm)
                ? Signature.getInstance(sigAlgorithm, new BouncyCastleProvider())
                : Signature.getInstance(sigAlgorithm);
        signer.initSign(privateKey);
        signer.update(challenge);
        byte[] signature = signer.sign();
        Signature verifier = "EC".equals(algorithm)
                ? Signature.getInstance(sigAlgorithm, new BouncyCastleProvider())
                : Signature.getInstance(sigAlgorithm);
        verifier.initVerify(publicKey);
        verifier.update(challenge);
        if (!verifier.verify(signature)) {
            throw new java.security.InvalidKeyException(
                    "Private key does not correspond to keybox certificate");
        }
    }

    /**
     * Order an unordered certificate list from the key-matching leaf to its issuer.
     * Reject ambiguous or disconnected chains; keep strict signature and date checks.
     * A keybox is allowed to end at an intermediate without a self-signed root.
     */
    private static List<Certificate> orderChain(PrivateKey privateKey, String algorithm,
            List<Certificate> certificates) throws Exception {
        List<X509Certificate> unique = new ArrayList<>();
        for (Certificate certificate : certificates) {
            X509Certificate candidate = (X509Certificate) certificate;
            boolean duplicate = false;
            for (X509Certificate existing : unique) {
                if (java.util.Arrays.equals(existing.getEncoded(), candidate.getEncoded())) {
                    duplicate = true;
                    break;
                }
            }
            if (!duplicate) unique.add(candidate);
        }

        X509Certificate leaf = null;
        for (X509Certificate candidate : unique) {
            if (!algorithm.equalsIgnoreCase(candidate.getPublicKey().getAlgorithm())) continue;
            try {
                verifyPrivateKey(privateKey, candidate.getPublicKey(), algorithm);
            } catch (Exception ignored) {
                continue;
            }
            if (leaf != null) {
                throw new java.security.cert.CertificateException(
                        "Ambiguous keybox: multiple certificates match private key");
            }
            leaf = candidate;
        }
        if (leaf == null) {
            throw new java.security.cert.CertificateException(
                    "No keybox certificate matches private key");
        }

        List<Certificate> ordered = new ArrayList<>();
        List<X509Certificate> remaining = new ArrayList<>(unique);
        X509Certificate current = leaf;
        while (true) {
            ordered.add(current);
            remaining.remove(current);
            if (current.getIssuerX500Principal().equals(current.getSubjectX500Principal())) {
                try {
                    current.verify(current.getPublicKey());
                    break;
                } catch (Exception ignored) {
                    // Self-issued certificates can be cross-signed during rotation.
                }
            }
            X509Certificate next = null;
            for (X509Certificate candidate : remaining) {
                if (!current.getIssuerX500Principal().equals(candidate.getSubjectX500Principal())) {
                    continue;
                }
                try {
                    current.verify(candidate.getPublicKey());
                } catch (Exception ignored) {
                    continue;
                }
                if (next != null) {
                    throw new java.security.cert.CertificateException(
                            "Ambiguous keybox: multiple matching issuer certificates");
                }
                next = candidate;
            }
            if (next == null) break;
            current = next;
        }
        if (!remaining.isEmpty()) {
            throw new java.security.cert.CertificateException(
                    "Keybox contains certificates disconnected from private key's chain");
        }
        return ordered;
    }

    private static void validateCertificateChain(List<Certificate> certificates)
            throws Exception {
        for (int i = 0; i < certificates.size(); i++) {
            X509Certificate certificate = (X509Certificate) certificates.get(i);
            certificate.checkValidity();
            if (i + 1 < certificates.size()) {
                X509Certificate issuer = (X509Certificate) certificates.get(i + 1);
                if (!certificate.getIssuerX500Principal().equals(issuer.getSubjectX500Principal())) {
                    throw new java.security.cert.CertificateException(
                            "Certificate issuer does not match next certificate at index " + i);
                }
                certificate.verify(issuer.getPublicKey());
            } else if (certificate.getSubjectX500Principal().equals(
                    certificate.getIssuerX500Principal())) {
                certificate.verify(certificate.getPublicKey());
            }
        }
    }

    private PrivateKey parsePrivateKey(String pem, String algorithm) throws Exception {
        String pemType = detectPemType(pem);
        byte[] keyBytes = parsePemContent(pem);

        if ("EC PRIVATE KEY".equals(pemType)
                || ("EC".equals(algorithm) && pemType == null)) {
            return parseEcPrivateKey(keyBytes, algorithm);
        }

        if ("RSA PRIVATE KEY".equals(pemType)
                || ("RSA".equals(algorithm) && pemType == null)) {
            return parseRsaPrivateKey(keyBytes);
        }

        if ("PRIVATE KEY".equals(pemType) || "ENCRYPTED PRIVATE KEY".equals(pemType)) {
            PrivateKeyInfo pkInfo = PrivateKeyInfo.getInstance(keyBytes);
            if ("RSA".equals(algorithm)) {
                return new KeyFactorySpi().generatePrivate(pkInfo);
            }
            if ("EC".equals(algorithm)) {
                return new EC().generatePrivate(pkInfo);
            }
            PKCS8EncodedKeySpec spec = new PKCS8EncodedKeySpec(keyBytes);
            return KeyFactory.getInstance(algorithm).generatePrivate(spec);
        }

        PKCS8EncodedKeySpec spec = new PKCS8EncodedKeySpec(keyBytes);
        return KeyFactory.getInstance(algorithm).generatePrivate(spec);
    }

    private PrivateKey parseEcPrivateKey(byte[] keyBytes, String algorithm) throws Exception {
        try (ASN1InputStream asn1In = new ASN1InputStream(keyBytes)) {
            ASN1Primitive asn1 = asn1In.readObject();
            try {
                ECPrivateKey ecPrivateKey = ECPrivateKey.getInstance(asn1);
                X9ECParameters ecParams = ECNamedCurveTable.getByOID(
                        (ASN1ObjectIdentifier) ecPrivateKey.getParameters());
                ECDomainParameters domainParams = new ECDomainParameters(
                        ecParams.getCurve(), ecParams.getG(), ecParams.getN(), ecParams.getH());
                ECPrivateKeyParameters privParams = new ECPrivateKeyParameters(
                        ecPrivateKey.getKey(), domainParams);
                return new BCECPrivateKey(algorithm, privParams, null);
            } catch (Exception e) {
                PrivateKeyInfo pkInfo = PrivateKeyInfo.getInstance(asn1);
                return new EC().generatePrivate(pkInfo);
            }
        }
    }

    private PrivateKey parseRsaPrivateKey(byte[] keyBytes) throws Exception {
        try (ASN1InputStream asn1In = new ASN1InputStream(keyBytes)) {
            ASN1Primitive asn1 = asn1In.readObject();
            try {
                RSAPrivateKey rsaPrivateKey = RSAPrivateKey.getInstance(asn1);
                RSAPrivateCrtKeySpec rsaSpec = new RSAPrivateCrtKeySpec(
                        rsaPrivateKey.getModulus(),
                        rsaPrivateKey.getPublicExponent(),
                        rsaPrivateKey.getPrivateExponent(),
                        rsaPrivateKey.getPrime1(),
                        rsaPrivateKey.getPrime2(),
                        rsaPrivateKey.getExponent1(),
                        rsaPrivateKey.getExponent2(),
                        rsaPrivateKey.getCoefficient());
                return KeyFactory.getInstance("RSA").generatePrivate(rsaSpec);
            } catch (Exception e) {
                PrivateKeyInfo pkInfo = PrivateKeyInfo.getInstance(asn1);
                return new KeyFactorySpi().generatePrivate(pkInfo);
            }
        }
    }

    private String detectPemType(String pem) {
        if (pem == null) return null;
        Matcher m = PEM_HEADER.matcher(pem);
        return m.find() ? m.group(1).trim().toUpperCase() : null;
    }

    private byte[] parsePemContent(String pem) {
        if (pem == null || pem.trim().isEmpty()) {
            throw new IllegalArgumentException("Missing PEM data");
        }
        String base64 = pem
            .replaceAll("-----BEGIN [^-]+-----", "")
            .replaceAll("-----END [^-]+-----", "")
            .replaceAll("\\s", "");
        return Base64.getDecoder().decode(base64);
    }

    private String sanitizeXml(String content) {
        content = content.trim();
        String[] boms = {"﻿", "￾", "\u0000﻿"};
        for (String bom : boms) {
            if (content.startsWith(bom)) {
                content = content.substring(bom.length());
            }
        }
        content = ZERO_WIDTH.matcher(content).replaceAll("");
        content = XML_COMMENT.matcher(content).replaceAll("");
        return content.trim();
    }
}
