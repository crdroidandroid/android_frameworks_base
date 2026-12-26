package android.security.trickystore;

import android.hardware.security.keymint.Tag;
import android.hardware.security.keymint.IKeyMintDevice;
import android.os.IBinder;
import android.os.ServiceManager;
import android.os.VintfObject;
import android.util.Xml;
import org.xmlpull.v1.XmlPullParser;
import java.io.File;
import java.io.FileInputStream;
import android.os.Build;
import android.security.KeyStore2;
import android.security.KeyStoreException;
import android.system.keystore2.Domain;
import android.system.keystore2.KeyDescriptor;
import android.system.keystore2.KeyEntryResponse;
import android.os.SystemProperties;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Log;

import com.android.internal.org.bouncycastle.asn1.ASN1InputStream;
import com.android.internal.org.bouncycastle.asn1.ASN1Enumerated;
import com.android.internal.org.bouncycastle.asn1.ASN1OctetString;
import com.android.internal.org.bouncycastle.asn1.ASN1Sequence;
import com.android.internal.org.bouncycastle.asn1.ASN1TaggedObject;

import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.security.cert.CertificateFactory;
import java.io.ByteArrayInputStream;

/**
 * @hide
 */
public final class AttestationUtils {
    private static final String TAG = "AttestationUtils";

    private static volatile byte[] sBootKey;
    private static volatile byte[] sBootHash;
    private static volatile byte[] sModuleHash;
    private static volatile boolean sBootKeyFallback;
    private static volatile boolean sBootHashFallback;
    private static volatile int sKeyMintAidlVersion;
    private static volatile int sKeymasterHidlVersion;
    private static volatile boolean sBootHashExtractionInProgress = false;

    private AttestationUtils() {}

    public static byte[] getModuleHash() {
        byte[] cached = sModuleHash;
        if (cached != null) {
            return cached.length == 0 ? null : cached;
        }
        synchronized (AttestationUtils.class) {
            cached = sModuleHash;
            if (cached != null) {
                return cached.length == 0 ? null : cached;
            }
            try {
                byte[] modulesDer = KeyStore2.getInstance()
                        .getSupplementaryAttestationInfo(Tag.MODULE_HASH);
                if (modulesDer == null || modulesDer.length == 0) {
                    Log.w(TAG, "MODULE_HASH supplementary data unavailable");
                    sModuleHash = new byte[0];
                    return null;
                }
                cached = MessageDigest.getInstance("SHA-256").digest(modulesDer);
                sModuleHash = cached;
                return cached;
            } catch (KeyStoreException | java.security.NoSuchAlgorithmException e) {
                Log.w(TAG, "Unable to calculate MODULE_HASH from Keystore2", e);
                sModuleHash = new byte[0];
                return null;
            } catch (RuntimeException e) {
                Log.w(TAG, "MODULE_HASH query failed", e);
                sModuleHash = new byte[0];
                return null;
            }
        }
    }

    /**
     * Called after a successful keybox replacement, not after a failed fetch.
     * Must not take AttestationUtils.class: boot-hash derivation holds that lock
     * while it may initialize TrickyStoreService and refresh the keybox.
     * Volatile fields provide visibility without reversing the lock order.
     */
    public static void invalidateFallbackBootState() {
        if (sBootKeyFallback) sBootKey = null;
        if (sBootHashFallback) sBootHash = null;
    }

    public static boolean isNullOrZeroBootKey(byte[] key) {
        if (key == null) return true;
        for (byte value : key) {
            if (value != 0) return false;
        }
        return true;
    }

    public static boolean isNullOrZeroBootHash(byte[] hash) {
        return isNullOrZeroBootKey(hash);
    }

    public static byte[] getBootKey() {
        byte[] key = sBootKey;
        if (!isNullOrZeroBootKey(key)) return key;
        synchronized (AttestationUtils.class) {
            key = sBootKey;
            if (isNullOrZeroBootKey(key)) {
                key = getBootKeyFromProp();
                sBootKeyFallback = isNullOrZeroBootKey(key);
                if (isNullOrZeroBootKey(key)) key = getBootKeyFromKeybox();
                if (isNullOrZeroBootKey(key)) {
                    Log.w(TAG, "No boot key from prop or keybox, using random bytes");
                    key = generateRandomBytes(32);
                }
                sBootKey = key;
            }
        }
        return key;
    }

    /**
     * Deterministic boot-hash fallback derived from the active keybox, used before
     * the random fallback so that — when the vbmeta prop is missing and the TEE is
     * broken — two attestations in the same boot still agree on RootOfTrust instead
     * of each getting fresh random bytes. Domain-separated from the boot KEY digest
     * (which is a plain SHA-256 of the same cert) so the two fields don't collide.
     * Returns null if no keybox is loaded.
     */
    private static byte[] deriveBootHashFromKeybox() {
        try {
            KeyBoxManager keyBoxManager = TrickyStoreService.getInstance().getKeyBoxManager();
            if (keyBoxManager == null || !keyBoxManager.hasKeyboxes()) {
                return null;
            }
            KeyBoxManager.KeyBox keybox = keyBoxManager.getKeybox("EC");
            if (keybox == null) {
                keybox = keyBoxManager.getKeybox("RSA");
            }
            if (keybox == null || keybox.certificates == null || keybox.certificates.isEmpty()) {
                return null;
            }
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            digest.update("boothash".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return digest.digest(keybox.certificates.get(0).getEncoded());
        } catch (Exception e) {
            Log.w(TAG, "Failed to derive boot hash from keybox", e);
            return null;
        }
    }

    /**
     * Derives a fallback verified-boot key from the active keybox's issuer certificate,
     * so that when the real vbmeta property is unavailable the attested key is at least
     * deterministic and tied to whatever keybox is actually signing the chain, rather than
     * an arbitrary persisted random value with no relation to anything else we attest.
     * Returns null if no keybox is currently loaded.
     */
    private static byte[] getBootKeyFromKeybox() {
        try {
            KeyBoxManager keyBoxManager = TrickyStoreService.getInstance().getKeyBoxManager();
            if (keyBoxManager == null || !keyBoxManager.hasKeyboxes()) {
                return null;
            }
            KeyBoxManager.KeyBox keybox = keyBoxManager.getKeybox("EC");
            if (keybox == null) {
                keybox = keyBoxManager.getKeybox("RSA");
            }
            if (keybox == null || keybox.certificates == null || keybox.certificates.isEmpty()) {
                return null;
            }
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return digest.digest(keybox.certificates.get(0).getEncoded());
        } catch (Exception e) {
            Log.w(TAG, "Failed to derive boot key from keybox issuer", e);
            return null;
        }
    }

    /**
     * Reads the real verified-boot public key digest from the bootloader property, so the
     * RootOfTrust key we attest matches the device's actual verified-boot chain instead of a
     * value with no relation to it. Falls back to the persisted random value only when the
     * property is unavailable.
     */
    private static byte[] getBootKeyFromProp() {
        String digest = SystemProperties.get("ro.boot.vbmeta.public_key_digest", null);
        if (digest == null || digest.isEmpty() || digest.length() != 64) {
            return null;
        }
        try {
            return hexStringToByteArray(digest);
        } catch (Exception e) {
            Log.e(TAG, "Failed to parse vbmeta.public_key_digest", e);
            return null;
        }
    }

    public static byte[] getBootHash() {
        byte[] hash = sBootHash;
        if (hash != null) return hash;
        if (sBootHashExtractionInProgress) {
            byte[] fallback = deriveBootHashFromKeybox();
            if (fallback != null) return fallback;
            return generateRandomBytes(32);
        }
        synchronized (AttestationUtils.class) {
            hash = sBootHash;
            if (hash == null) {
                hash = getBootHashFromProp();
                if (hash == null) hash = extractBootHashFromTee();
                sBootHashFallback = hash == null;
                if (hash == null) hash = deriveBootHashFromKeybox();
                if (hash == null) {
                    Log.w(TAG, "Failed to get boot hash from prop, TEE, and keybox, using random bytes");
                    hash = generateRandomBytes(32);
                }
                sBootHash = hash;
            }
        }
        return hash;
    }

    public static synchronized void initBootHash() {
        Log.i(TAG, "initBootHash: Starting boot hash initialization");
        byte[] hash = getBootHashFromProp();
        if (hash != null) {
            sBootHashFallback = false;
            sBootHash = hash;
            Log.i(TAG, "initBootHash: Existing vbmeta digest property found");
            return;
        }

        // On RKP-only devices keystore2 needs rkpd for the attestation key, but rkpd is not
        // available yet at this point: the probe blocks boot for 10 seconds, then fails.
        if (SystemProperties.getBoolean("remote_provisioning.tee.rkp_only", false)) {
            Log.i(TAG, "initBootHash: No prop; RKP-only device, skipping early TEE extraction");
        } else {
            Log.i(TAG, "initBootHash: No prop; attempting early TEE extraction");
            hash = extractBootHashFromTee();
        }
        sBootHashFallback = hash == null;
        if (hash == null) {
            Log.w(TAG, "initBootHash: No TEE digest, trying keybox-derived fallback");
            hash = deriveBootHashFromKeybox();
        }
        if (hash == null) {
            Log.w(TAG, "initBootHash: No keybox available, using per-boot random fallback");
            hash = generateRandomBytes(32);
        }

        if (hash != null) {
            sBootHash = hash;
            Log.i(TAG, "initBootHash: hash extracted/generated, setting prop");
            setVbmetaDigestProp(bytesToHex(hash));
        } else {
            Log.e(TAG, "initBootHash: Failed to extract/generate boot hash");
        }
    }

    private static void setVbmetaDigestProp(String digest) {
        final String prop = "ro.boot.vbmeta.digest";
        if (digest == null || !digest.matches("[0-9a-fA-F]{64}")) {
            Log.e(TAG, "Rejecting invalid verified-boot digest format");
            return;
        }
        try {
            SystemProperties.set(prop, digest.toLowerCase(java.util.Locale.ROOT));
            String observed = SystemProperties.get(prop, "");
            if (observed.equalsIgnoreCase(digest)) {
                Log.i(TAG, "Verified-boot digest property update confirmed");
            } else {
                Log.e(TAG, "Verified-boot digest write returned but property read-back "
                        + "did not match; length=" + observed.length());
            }
        } catch (RuntimeException e) {
            Log.e(TAG, "Unable to publish TEE-provided digest to " + prop, e);
        }
    }

    private static byte[] extractBootHashFromTee() {
        if (sBootHashExtractionInProgress) {
            return null;
        }
        sBootHashExtractionInProgress = true;
        final String alias = "trickystore_attestation_key";
        KeyStore ks = null;
        try {
            ks = KeyStore.getInstance("AndroidKeyStore");
            ks.load(null);
            if (ks.containsAlias(alias)) ks.deleteEntry(alias);

            byte[] challenge = generateRandomBytes(32);
            KeyPairGenerator kpg = KeyPairGenerator.getInstance(
                    KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore");
            KeyGenParameterSpec spec = new KeyGenParameterSpec.Builder(alias,
                    KeyProperties.PURPOSE_SIGN | KeyProperties.PURPOSE_VERIFY)
                    .setDigests(KeyProperties.DIGEST_SHA256)
                    .setAttestationChallenge(challenge)
                    .build();
            kpg.initialize(spec);
            kpg.generateKeyPair();

            KeyDescriptor descriptor = new KeyDescriptor();
            descriptor.alias = alias;
            descriptor.domain = Domain.APP;
            descriptor.nspace = KeyProperties.NAMESPACE_APPLICATION;
            descriptor.blob = null;
            KeyEntryResponse entry = KeyStore2.getInstance().getKeyEntry(descriptor);
            if (entry == null || entry.metadata == null
                    || entry.metadata.certificate == null) {
                Log.w(TAG, "TEE probe returned no Keystore2 certificate metadata");
                return null;
            }
            X509Certificate leaf = (X509Certificate) CertificateFactory.getInstance("X.509")
                    .generateCertificate(new ByteArrayInputStream(entry.metadata.certificate));
            byte[] extValue = leaf.getExtensionValue("1.3.6.1.4.1.11129.2.1.17");
            if (extValue == null) {
                Log.w(TAG, "TEE probe leaf lacks an attestation extension");
                return null;
            }

            try (ASN1InputStream extStream = new ASN1InputStream(extValue)) {
                ASN1OctetString octet = ASN1OctetString.getInstance(extStream.readObject());
                try (ASN1InputStream descriptionStream =
                        new ASN1InputStream(octet.getOctets())) {
                    ASN1Sequence description = ASN1Sequence.getInstance(
                            descriptionStream.readObject());
                    if (description.size() < 8) {
                        Log.w(TAG, "TEE probe produced an incomplete KeyDescription");
                        return null;
                    }
                    int attestationLevel = ASN1Enumerated.getInstance(
                            description.getObjectAt(1)).getValue().intValue();
                    int keymasterLevel = ASN1Enumerated.getInstance(
                            description.getObjectAt(3)).getValue().intValue();
                    if ((attestationLevel != 1 && attestationLevel != 2)
                            || (keymasterLevel != 1 && keymasterLevel != 2)) {
                        Log.w(TAG, "TEE probe was not hardware attested, attestationLevel="
                                + attestationLevel + ", keymasterLevel=" + keymasterLevel);
                        return null;
                    }
                    byte[] attestedChallenge = ASN1OctetString.getInstance(
                            description.getObjectAt(4)).getOctets();
                    if (!MessageDigest.isEqual(challenge, attestedChallenge)) {
                        Log.w(TAG, "TEE probe attestation challenge mismatch");
                        return null;
                    }
                    ASN1Sequence tee = ASN1Sequence.getInstance(description.getObjectAt(7));
                    for (int i = 0; i < tee.size(); i++) {
                        ASN1TaggedObject tagged = ASN1TaggedObject.getInstance(tee.getObjectAt(i));
                        if (tagged.getTagNo() != 704) continue;
                        ASN1Sequence rootOfTrust = ASN1Sequence.getInstance(
                                tagged.getBaseObject());
                        if (rootOfTrust.size() < 4) {
                            Log.i(TAG, "TEE reports legacy RootOfTrust without verifiedBootHash");
                            return null;
                        }
                        byte[] hash = ASN1OctetString.getInstance(
                                rootOfTrust.getObjectAt(3)).getOctets();
                        if (hash.length != 32) {
                            Log.w(TAG, "TEE returned unexpected verifiedBootHash length: "
                                    + hash.length);
                            return null;
                        }
                        if (isNullOrZeroBootHash(hash)) {
                            Log.i(TAG, "TEE reports a zeroed verifiedBootHash");
                            return null;
                        }
                        Log.i(TAG, "TEE probe returned a hardware-level verifiedBootHash");
                        return hash;
                    }
                }
            }
            Log.w(TAG, "TEE probe contained no RootOfTrust tag");
            return null;
        } catch (Exception e) {
            Log.w(TAG, "TEE boot hash probe failed; RKP provisioning may be unavailable", e);
            return null;
        } finally {
            if (ks != null) {
                try {
                    if (ks.containsAlias(alias)) ks.deleteEntry(alias);
                } catch (Exception e) {
                    Log.w(TAG, "Failed to remove temporary TEE probe key", e);
                }
            }
            sBootHashExtractionInProgress = false;
        }
    }

    public static byte[] getBootHashFromProp() {
        String digest = SystemProperties.get("ro.boot.vbmeta.digest", null);
        if (digest == null || digest.isEmpty() || digest.length() != 64) {
            return null;
        }
        try {
            byte[] hash = hexStringToByteArray(digest);
            return isNullOrZeroBootHash(hash) ? null : hash;
        } catch (Exception e) {
            Log.e(TAG, "Failed to parse vbmeta.digest", e);
            return null;
        }
    }

    public static int getOsVersion() {
        // Track the (spoofed) platform release so the attested OS version matches the
        // build the device reports. Prefer the PIF-spoofed field: the post-processor
        // builds this leaf in system_server, where Build.VERSION is unspoofed.
        Integer fromRelease = osVersionFromRelease(
                spoofedBuildField("RELEASE", Build.VERSION.RELEASE));
        if (fromRelease != null) return fromRelease;
        switch (Build.VERSION.SDK_INT) {
            case Build.VERSION_CODES.Q: return 100000;
            case Build.VERSION_CODES.R: return 110000;
            case Build.VERSION_CODES.S: return 120000;
            case Build.VERSION_CODES.S_V2: return 120100;
            case Build.VERSION_CODES.TIRAMISU: return 130000;
            case Build.VERSION_CODES.UPSIDE_DOWN_CAKE: return 140000;
            case Build.VERSION_CODES.VANILLA_ICE_CREAM: return 150000;
            default: return (Build.VERSION.SDK_INT - 20) * 10000;
        }
    }

    private static Integer osVersionFromRelease(String release) {
        if (release == null) return null;
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("^(\\d{1,2})(?:\\.(\\d{1,2}))?").matcher(release.trim());
        if (!m.find()) return null;
        int major = Integer.parseInt(m.group(1));
        int minor = m.group(2) != null ? Integer.parseInt(m.group(2)) : 0;
        return major < 1 || major > 99 ? null : major * 10000 + minor * 100;
    }

    private static String spoofedBuildField(String key, String fallback) {
        try {
            String spoofed = android.security.pif.PlayIntegritySpoofService
                    .getInstance().getSpoofedBuildField(key);
            if (spoofed != null && !spoofed.isEmpty()) return spoofed;
        } catch (Throwable ignored) {
        }
        return fallback;
    }

    public static int getAttestVersion() {
        final int halVersion = getKeyMintAidlVersion();
        if (halVersion > 0) {
            // KeyMint AIDL backend. Keybox leaves are KeyMint-shaped; cap at 3.0
            // since a v400+ leaf needs a build-matching module hash a spoofed
            // device cannot reproduce.
            return Math.max(100, Math.min(halVersion * 100, 300));
        }
        // Legacy Keymaster HIDL backend (no KeyMint AIDL HAL): report its
        // pre-KeyMint attestation version so the key is read as Keymaster, not a
        // modern KeyMint whose crypto contract (MGF1 digests, etc.) the TEE
        // cannot honour.
        final int hidlKm = getKeymasterHidlVersion();
        if (hidlKm >= 40) return 4;
        if (hidlKm >= 30) return 3;
        return 4;
    }

    public static int getKeymasterVersion() {
        int attestVersion = getAttestVersion();
        if (attestVersion < 100) {
            int hidlKm = getKeymasterHidlVersion();
            if (hidlKm > 0) return hidlKm;
        }
        return attestVersion == 4 ? 41 : attestVersion;
    }

    private static int getKeymasterHidlVersion() {
        int cached = sKeymasterHidlVersion;
        if (cached != 0) return cached;
        synchronized (AttestationUtils.class) {
            cached = sKeymasterHidlVersion;
            if (cached != 0) return cached;
            int detected = findVintfKeymasterHidlVersion();
            if (detected < 1) detected = findDeclaredKeymasterHidlVersion();
            sKeymasterHidlVersion = detected > 0 ? detected : -1;
            return sKeymasterHidlVersion;
        }
    }

    private static int findVintfKeymasterHidlVersion() {
        try {
            String[] entries = VintfObject.getHalNamesAndVersions();
            if (entries == null) return -1;
            int best = -1;
            for (String entry : entries) {
                if (entry == null) continue;
                String prefix = "android.hardware.keymaster@";
                if (!entry.startsWith(prefix)) continue;
                String ver = entry.substring(prefix.length());
                if (ver.startsWith("4.1")) best = Math.max(best, 41);
                else if (ver.startsWith("4.0")) best = Math.max(best, 40);
                else if (ver.startsWith("3.0")) best = Math.max(best, 30);
            }
            return best;
        } catch (RuntimeException | LinkageError e) {
            return -1;
        }
    }

    private static int findDeclaredKeymasterHidlVersion() {
        final String[] dirs = {
                "/vendor/etc/vintf", "/odm/etc/vintf",
                "/system/etc/vintf", "/system_ext/etc/vintf"
        };
        int best = -1;
        for (String dir : dirs) {
            best = Math.max(best,
                    readKeymasterHidlFromManifest(new File(dir, "manifest.xml")));
            File[] fragments = new File(dir, "manifest").listFiles();
            if (fragments == null) continue;
            for (File fragment : fragments) {
                if (fragment.isFile() && fragment.getName().endsWith(".xml")) {
                    best = Math.max(best, readKeymasterHidlFromManifest(fragment));
                }
            }
        }
        return best;
    }

    private static int readKeymasterHidlFromManifest(File file) {
        if (!file.isFile()) return -1;
        int best = -1;
        try (FileInputStream stream = new FileInputStream(file)) {
            XmlPullParser parser = Xml.newPullParser();
            parser.setInput(stream, "UTF-8");
            boolean inKmHal = false;
            String halName = null;
            int ver = -1;
            for (int event = parser.getEventType(); event != XmlPullParser.END_DOCUMENT;
                    event = parser.next()) {
                if (event == XmlPullParser.START_TAG) {
                    String tag = parser.getName();
                    if ("hal".equals(tag)) {
                        String format = parser.getAttributeValue(null, "format");
                        inKmHal = format == null || "hidl".equals(format);
                        halName = null;
                        ver = -1;
                    } else if (inKmHal && "name".equals(tag)) {
                        String text = parser.nextText().trim();
                        if (halName == null) halName = text;
                    } else if (inKmHal && "version".equals(tag)) {
                        String v = parser.nextText().trim();
                        if ("4.1".equals(v)) ver = Math.max(ver, 41);
                        else if ("4.0".equals(v)) ver = Math.max(ver, 40);
                        else if ("3.0".equals(v)) ver = Math.max(ver, 30);
                    } else if (inKmHal && "fqname".equals(tag)) {
                        String fq = parser.nextText().trim();
                        if (fq.startsWith("@4.1::")) ver = Math.max(ver, 41);
                        else if (fq.startsWith("@4.0::")) ver = Math.max(ver, 40);
                        else if (fq.startsWith("@3.0::")) ver = Math.max(ver, 30);
                    }
                } else if (event == XmlPullParser.END_TAG && "hal".equals(parser.getName())) {
                    if (inKmHal && "android.hardware.keymaster".equals(halName) && ver > 0) {
                        best = Math.max(best, ver);
                    }
                    inKmHal = false;
                }
            }
        } catch (Exception ignored) {
        }
        return best;
    }

    private static int getKeyMintAidlVersion() {
        int cached = sKeyMintAidlVersion;
        if (cached != 0) return cached;
        synchronized (AttestationUtils.class) {
            cached = sKeyMintAidlVersion;
            if (cached != 0) return cached;

            int declared = findDeclaredKeyMintVersion();
            if (declared < 1) declared = findVintfKeyMintVersion();
            final int running = findRunningKeyMintVersion();
            final int detected = declared > 0
                    ? (running > 0 ? Math.min(declared, running) : declared)
                    : running;
            if (detected > 0) {
                sKeyMintAidlVersion = detected;
                Log.i(TAG, "KeyMint default HAL version: VINTF=" + declared
                        + ", runtime=" + running + ", effective=" + detected);
                return detected;
            }
            sKeyMintAidlVersion = -1;
            Log.w(TAG, "KeyMint HAL version unavailable; using Android SDK fallback");
            return -1;
        }
    }

    private static int findVintfKeyMintVersion() {
        try {
            String[] entries = VintfObject.getHalNamesAndVersions();
            if (entries == null) return -1;
            int version = -1;
            for (String entry : entries) {
                if (entry == null) continue;
                String prefix = "android.hardware.security.keymint@";
                if (!entry.startsWith(prefix)) continue;
                try {
                    int v = Integer.parseInt(entry.substring(prefix.length()));
                    if (v > 0 && v < 100) version = minKnownVersion(version, v);
                } catch (NumberFormatException ignored) {
                    // Unversioned HAL entries are normal on older platforms.
                }
            }
            return version;
        } catch (RuntimeException | LinkageError e) {
            Log.d(TAG, "Unable to query VINTF HAL versions", e);
            return -1;
        }
    }

    private static int findRunningKeyMintVersion() {
        try {
            IBinder binder = ServiceManager.checkService(
                    "android.hardware.security.keymint.IKeyMintDevice/default");
            if (binder == null) return -1;
            IKeyMintDevice device = IKeyMintDevice.Stub.asInterface(binder);
            int version = device.getInterfaceVersion();
            return version > 0 && version < 100 ? version : -1;
        } catch (Exception | LinkageError e) {
            Log.d(TAG, "Unable to query runtime KeyMint HAL version", e);
            return -1;
        }
    }

    private static int findDeclaredKeyMintVersion() {
        final String[] dirs = {
                "/vendor/etc/vintf", "/odm/etc/vintf",
                "/system/etc/vintf", "/system_ext/etc/vintf"
        };
        int version = -1;
        for (String dir : dirs) {
            version = minKnownVersion(version,
                    readKeyMintVersionFromManifest(new File(dir, "manifest.xml")));

            String sku = SystemProperties.get("ro.boot.product.hardware.sku", "");
            if (!sku.isEmpty() && sku.matches("[A-Za-z0-9_.-]+")) {
                version = minKnownVersion(version, readKeyMintVersionFromManifest(
                        new File(dir, "manifest_" + sku + ".xml")));
            }
            File[] fragments = new File(dir, "manifest").listFiles();
            if (fragments == null) continue;
            for (File fragment : fragments) {
                if (fragment.isFile() && fragment.getName().endsWith(".xml")) {
                    version = minKnownVersion(version,
                            readKeyMintVersionFromManifest(fragment));
                }
            }
        }
        return version;
    }

    private static int minKnownVersion(int a, int b) {
        return a < 1 ? b : (b < 1 ? a : Math.min(a, b));
    }

    private static int readKeyMintVersionFromManifest(File file) {
        if (!file.isFile()) return -1;
        int found = -1;
        try (FileInputStream stream = new FileInputStream(file)) {
            XmlPullParser parser = Xml.newPullParser();
            parser.setInput(stream, "UTF-8");
            int halDepth = -1;
            int interfaceDepth = -1;
            boolean aidl = false;
            String halName = null;
            String versionText = null;
            String interfaceName = null;
            boolean defaultInstance = false;
            boolean matched = false;
            for (int event = parser.getEventType(); event != XmlPullParser.END_DOCUMENT;
                    event = parser.next()) {
                if (event == XmlPullParser.START_TAG) {
                    String tag = parser.getName();
                    if ("hal".equals(tag) && halDepth < 0) {
                        halDepth = parser.getDepth();
                        aidl = "aidl".equals(parser.getAttributeValue(null, "format"));
                        halName = null;
                        versionText = null;
                        matched = false;
                    } else if (aidl && halDepth > 0) {
                        if ("interface".equals(tag)) {
                            interfaceDepth = parser.getDepth();
                            interfaceName = null;
                            defaultInstance = false;
                        } else if ("name".equals(tag)) {
                            String value = parser.nextText().trim();
                            if (interfaceDepth > 0) interfaceName = value;
                            else if (parser.getDepth() == halDepth + 1) halName = value;
                        } else if ("version".equals(tag)
                                && parser.getDepth() == halDepth + 1) {
                            versionText = parser.nextText().trim();
                        } else if ("instance".equals(tag) && interfaceDepth > 0) {
                            defaultInstance |= "default".equals(parser.nextText().trim());
                        } else if ("fqname".equals(tag)) {
                            String value = parser.nextText().trim();
                            if (value.equals("IKeyMintDevice/default")
                                    || value.endsWith("::IKeyMintDevice/default")) {
                                matched = true;
                            }
                        }
                    }
                } else if (event == XmlPullParser.END_TAG) {
                    String tag = parser.getName();
                    if (interfaceDepth > 0 && "interface".equals(tag)
                            && parser.getDepth() == interfaceDepth) {
                        matched |= "IKeyMintDevice".equals(interfaceName) && defaultInstance;
                        interfaceDepth = -1;
                    } else if (halDepth > 0 && "hal".equals(tag)
                            && parser.getDepth() == halDepth) {
                        if (aidl && "android.hardware.security.keymint".equals(halName)
                                && matched) {
                            int parsed = 1; // AIDL VINTF defaults to version 1.
                            if (versionText != null) {
                                try {
                                    parsed = Integer.parseInt(versionText);
                                } catch (NumberFormatException e) {
                                    parsed = -1;
                                }
                            }
                            if (parsed > 0 && parsed < 100) {
                                found = minKnownVersion(found, parsed);
                            }
                        }
                        halDepth = -1;
                        interfaceDepth = -1;
                    }
                }
            }
        } catch (Exception e) {
            Log.d(TAG, "Unable to parse VINTF manifest " + file.getPath(), e);
        }
        return found;
    }

    /**
     * Resolve the three patch levels from a single configuration snapshot.
     * The result is [system (YYYYMM), vendor (YYYYMMDD), boot (YYYYMMDD)].
     */
    public static int[] getPatchLevels(String[] packages) {
        TrickyStoreService.CustomPatchLevel customLevel =
                TrickyStoreService.getInstance().getCustomPatchLevelForPackage(packages);
        int system = getPatchLevelFromConfig(customLevel, false);
        int vendor = getVendorPatchLevelFromConfig(customLevel, true);
        int boot = getBootPatchLevelFromConfig(customLevel, true);
        return new int[] {system, vendor, boot};
    }

    private static int getPatchLevelFromConfig(
            TrickyStoreService.CustomPatchLevel level, boolean isLong) {
        if (level != null && level.system != null) {
            Integer parsed = parsePatchLevel(level.system, isLong);
            if (parsed != null) return parsed;
        }
        return getFallbackPatchLevel(isLong);
    }

    private static int getVendorPatchLevelFromConfig(
            TrickyStoreService.CustomPatchLevel level, boolean isLong) {
        if (level != null && level.vendor != null) {
            Integer parsed = parsePatchLevel(level.vendor, isLong);
            if (parsed != null) return parsed;
        }
        return getFallbackPatchLevel(isLong);
    }

    private static int getBootPatchLevelFromConfig(
            TrickyStoreService.CustomPatchLevel level, boolean isLong) {
        if (level != null && level.boot != null) {
            Integer parsed = parsePatchLevel(level.boot, isLong);
            if (parsed != null) return parsed;
        }
        return getFallbackPatchLevel(isLong);
    }

    public static int getPatchLevel(boolean isLong) {
        return getPatchLevel(isLong, null);
    }

    public static int getPatchLevel(boolean isLong, String[] packages) {
        return getPatchLevelFromConfig(
                TrickyStoreService.getInstance().getCustomPatchLevelForPackage(packages), isLong);
    }

    public static int getVendorPatchLevel(boolean isLong) {
        return getVendorPatchLevel(isLong, null);
    }

    public static int getVendorPatchLevel(boolean isLong, String[] packages) {
        return getVendorPatchLevelFromConfig(
                TrickyStoreService.getInstance().getCustomPatchLevelForPackage(packages), isLong);
    }

    public static int getBootPatchLevel(boolean isLong) {
        return getBootPatchLevel(isLong, null);
    }

    public static int getBootPatchLevel(boolean isLong, String[] packages) {
        return getBootPatchLevelFromConfig(
                TrickyStoreService.getInstance().getCustomPatchLevelForPackage(packages), isLong);
    }

    /** Check YYYYMM or YYYYMMDD patch dates (with optional dashes), including leap years. */
    public static boolean isValidPatchLevel(String value) {
        return parsePatchDate(value) != null;
    }

    private static final java.util.regex.Pattern PATCH_DATE_FORMAT =
            java.util.regex.Pattern.compile(
                    "(?:[0-9]{6}|[0-9]{8}|[0-9]{4}-[0-9]{2}|[0-9]{4}-[0-9]{2}-[0-9]{2})");

    /** Returns year, month and day. Month-only patch dates resolve to the first day. */
    private static int[] parsePatchDate(String value) {
        if (value == null) return null;
        String trimmed = value.trim();
        if (!PATCH_DATE_FORMAT.matcher(trimmed).matches()) return null;
        String normalized = trimmed.replace("-", "");
        if (normalized.length() != 6 && normalized.length() != 8) return null;
        for (int i = 0; i < normalized.length(); i++) {
            char c = normalized.charAt(i);
            if (c < '0' || c > '9') return null;
        }
        try {
            int year = Integer.parseInt(normalized.substring(0, 4));
            int month = Integer.parseInt(normalized.substring(4, 6));
            int day = normalized.length() == 8
                    ? Integer.parseInt(normalized.substring(6, 8)) : 1;
            return isValidPatchDate(year, month, day)
                    ? new int[] {year, month, day} : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static boolean isValidPatchDate(int year, int month, int day) {
        return year >= 2024 && year <= java.time.Year.now().getValue()
                && month >= 1 && month <= 12
                && day >= 1 && day <= java.time.YearMonth.of(year, month).lengthOfMonth();
    }

    private static Integer parsePatchLevel(String value, boolean isLong) {
        if (value == null || value.equalsIgnoreCase("no") || value.equalsIgnoreCase("prop")) {
            return null;
        }
        int[] date = parsePatchDate(value);
        if (date == null) {
            Log.w(TAG, "Ignoring invalid patch level: " + value);
            return null;
        }
        return isLong ? date[0] * 10000 + date[1] * 100 + date[2]
                : date[0] * 100 + date[1];
    }

    private static int getFallbackPatchLevel(boolean isLong) {
        // Match the (spoofed) build security patch so the attested level agrees with the
        // OS the device reports; the current month is only a last resort. Prefer the PIF
        // field: the post-processor runs in system_server where props are unspoofed.
        String patch = spoofedBuildField("SECURITY_PATCH",
                SystemProperties.get("ro.build.version.security_patch", ""));
        if (patch != null && !patch.isEmpty()) {
            Integer parsed = parsePatchLevel(patch, isLong);
            if (parsed != null) return parsed;
        }
        java.time.YearMonth now = java.time.YearMonth.now(java.time.ZoneOffset.UTC);
        int year = now.getYear();
        int month = now.getMonthValue();
        return isLong ? year * 10000 + month * 100 + 5 : year * 100 + month;
    }

    public static int convertPatchLevel(String patchString, boolean isLong) {
        int[] date = parsePatchDate(patchString);
        if (date != null) {
            return isLong ? date[0] * 10000 + date[1] * 100 + date[2]
                    : date[0] * 100 + date[1];
        }
        // An unparseable patch string must not silently attest a stale 202404 date; fall
        // back to the current month so a blank/absent value still passes STRONG integrity.
        Log.e(TAG, "Invalid patch level format: " + patchString);
        return getFallbackPatchLevel(isLong);
    }

    public static byte[] computeModuleHash() {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return digest.digest(new byte[0]);
        } catch (Exception e) {
            Log.e(TAG, "Failed to compute module hash", e);
            return new byte[32];
        }
    }

    private static byte[] generateRandomBytes(int length) {
        byte[] bytes = new byte[length];
        new SecureRandom().nextBytes(bytes);
        return bytes;
    }

    private static byte[] hexStringToByteArray(String hex) {
        int len = hex.length();
        if ((len & 1) != 0) throw new IllegalArgumentException("Odd hexadecimal length");
        byte[] data = new byte[len / 2];
        for (int i = 0; i < len; i += 2) {
            int hi = Character.digit(hex.charAt(i), 16);
            int lo = Character.digit(hex.charAt(i + 1), 16);
            if (hi < 0 || lo < 0) {
                throw new IllegalArgumentException("Invalid hexadecimal character");
            }
            data[i / 2] = (byte) ((hi << 4) | lo);
        }
        return data;
    }

    public static String bytesToHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder();
        for (byte b : bytes) {
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }
}
