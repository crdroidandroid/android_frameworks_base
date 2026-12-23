/*
 * Copyright (C) 2026 crDroid Android Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package android.security.trickystore;

import android.app.AppGlobals;
import android.hardware.security.keymint.KeyParameter;
import android.hardware.security.keymint.Tag;
import android.os.Binder;
import android.os.Build;
import android.os.IBinder;
import android.os.Process;
import android.os.RemoteException;
import android.os.ServiceManager;
import android.security.keymaster.KeymasterDefs;
import android.security.postprocessor.CertificateChain;
import android.security.postprocessor.IKeystoreCertificatePostProcessor;
import android.security.postprocessor.KeyMaterial;
import android.util.Log;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.SecureRandom;
import java.security.cert.Certificate;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collection;
import java.util.Collections;
import java.util.Date;
import java.util.List;

import javax.security.auth.x500.X500Principal;

/**
 * @hide
 */
public final class CertProcessorService extends IKeystoreCertificatePostProcessor.Stub {
    private static final String TAG = "CertProcessorService";

    static final String SERVICE_NAME = "trickystore_cert_processor.service";

    private static volatile CertProcessorService sInstance;

    /** The processor binder for {@code uid}, or null if it has no use for it. */
    public static IBinder getForCaller(int uid) {
        final long token = Binder.clearCallingIdentity();
        try {
            return getTargetPackages(uid) != null
                    && TrickyStoreService.getInstance().hasKeyboxes() ? sInstance : null;
        } finally {
            Binder.restoreCallingIdentity(token);
        }
    }

    /** Only keystore2 may act for another UID; everyone else acts for themselves. */
    private static int resolveCallerUid(int claimedUid) {
        final int uid = Binder.getCallingUid();
        return uid == Process.KEYSTORE_UID ? claimedUid : uid;
    }

    @Override
    public CertificateChain processKeystoreCertificates(CertificateChain in, int callerUid) {
        final int uid = resolveCallerUid(callerUid);
        final long token = Binder.clearCallingIdentity();
        try {
            return processCertificates(in, uid);
        } finally {
            Binder.restoreCallingIdentity(token);
        }
    }

    private static CertificateChain processCertificates(CertificateChain in, int callerUid) {
        if (in == null || in.leafCertificate == null || in.leafCertificate.length == 0) {
            return in;
        }
        final String[] packages = getTargetPackages(callerUid);
        if (packages == null) {
            return in;
        }
        try {
            CertificateFactory factory = CertificateFactory.getInstance("X.509");
            X509Certificate leaf = (X509Certificate) factory.generateCertificate(
                    new ByteArrayInputStream(in.leafCertificate));
            Collection<? extends Certificate> rest = (in.remainingChain == null
                    || in.remainingChain.length == 0)
                    ? Collections.emptyList()
                    : factory.generateCertificates(new ByteArrayInputStream(in.remainingChain));

            List<Certificate> chain = new ArrayList<>(rest.size() + 1);
            chain.add(leaf);
            chain.addAll(rest);
            Certificate[] original = chain.toArray(new Certificate[0]);

            Certificate[] hacked = CertificateHacker.hackCertificateChain(original, packages);
            if (hacked == null || hacked == original || hacked.length == 0) {
                return in;
            }

            CertificateChain out = new CertificateChain();
            out.leafCertificate = hacked[0].getEncoded();
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            for (int i = 1; i < hacked.length; i++) {
                baos.write(hacked[i].getEncoded());
            }
            out.remainingChain = baos.toByteArray();
            Log.i(TAG, "Re-signed attestation leaf with keybox (" + hacked.length
                    + " certificates)");
            return out;
        } catch (CertificateException | IOException e) {
            Log.w(TAG, "Failed to post-process certificate chain: " + e);
            return in;
        }
    }

    @Override
    public KeyMaterial generateSoftwareAttestation(
            KeyParameter[] params, int securityLevel, int callerUid) {
        final int uid = resolveCallerUid(callerUid);
        final long token = Binder.clearCallingIdentity();
        try {
            return generateAttestation(params, securityLevel, uid);
        } finally {
            Binder.restoreCallingIdentity(token);
        }
    }

    /** Packages of {@code uid}, or null if none of them is a configured target. */
    private static String[] getTargetPackages(int uid) {
        try {
            String[] packages = AppGlobals.getPackageManager().getPackagesForUid(uid);
            return TrickyStoreService.getInstance().isAttestationTarget(uid, packages)
                    ? packages : null;
        } catch (RemoteException e) {
            return null;
        }
    }

    private static KeyMaterial generateAttestation(
            KeyParameter[] params, int securityLevel, int callerUid) {
        final String[] packages = getTargetPackages(callerUid);
        if (packages == null) {
            throw new IllegalStateException("UID " + callerUid + " is not an attestation target");
        }
        CertificateGenerator.KeyGenParameters kpParams = new CertificateGenerator.KeyGenParameters();
        kpParams.packages = packages;
        for (KeyParameter p : params) {
            int tag = p.tag;
            if (tag == Tag.ALGORITHM) {
                kpParams.algorithm = p.value.getAlgorithm();
            } else if (tag == Tag.KEY_SIZE) {
                kpParams.keySize = p.value.getInteger();
            } else if (tag == Tag.EC_CURVE) {
                kpParams.ecCurve = p.value.getEcCurve();
            } else if (tag == Tag.PURPOSE) {
                kpParams.purpose.add(p.value.getKeyPurpose());
            } else if (tag == Tag.DIGEST) {
                kpParams.digest.add(p.value.getDigest());
            } else if (tag == Tag.PADDING) {
                kpParams.padding.add(p.value.getPaddingMode());
            } else if (tag == Tag.ATTESTATION_CHALLENGE) {
                kpParams.attestationChallenge = p.value.getBlob();
            } else if (tag == Tag.RSA_PUBLIC_EXPONENT) {
                kpParams.rsaPublicExponent = BigInteger.valueOf(p.value.getLongInteger());
            } else if (tag == Tag.RSA_OAEP_MGF_DIGEST) {
                kpParams.rsaOaepMgfDigest.add(p.value.getDigest());
            } else if (tag == Tag.CERTIFICATE_SERIAL) {
                kpParams.certificateSerial = new BigInteger(1, p.value.getBlob());
            } else if (tag == Tag.CERTIFICATE_NOT_BEFORE) {
                kpParams.certificateNotBefore = new Date(p.value.getDateTime());
            } else if (tag == Tag.CERTIFICATE_NOT_AFTER) {
                kpParams.certificateNotAfter = new Date(p.value.getDateTime());
            } else if (tag == Tag.CERTIFICATE_SUBJECT) {
                kpParams.certificateSubject = new X500Principal(p.value.getBlob());
            } else if (tag == Tag.ATTESTATION_APPLICATION_ID) {
                kpParams.attestationApplicationId = p.value.getBlob();
            } else if (tag == Tag.ATTESTATION_ID_BRAND) {
                kpParams.brand = identityBytes(Build.BRAND_FOR_ATTESTATION, Build.BRAND);
            } else if (tag == Tag.ATTESTATION_ID_DEVICE) {
                kpParams.device = identityBytes(Build.DEVICE_FOR_ATTESTATION, Build.DEVICE);
            } else if (tag == Tag.ATTESTATION_ID_PRODUCT) {
                kpParams.product = identityBytes(Build.PRODUCT_FOR_ATTESTATION, Build.PRODUCT);
            } else if (tag == Tag.ATTESTATION_ID_MANUFACTURER) {
                kpParams.manufacturer = identityBytes(
                        Build.MANUFACTURER_FOR_ATTESTATION, Build.MANUFACTURER);
            } else if (tag == Tag.ATTESTATION_ID_MODEL) {
                kpParams.model = identityBytes(Build.MODEL_FOR_ATTESTATION, Build.MODEL);
            } else {
                kpParams.addUserAuthParameter(p);
            }
        }

        if (kpParams.algorithm == 0) {
            kpParams.algorithm = KeymasterDefs.KM_ALGORITHM_EC;
        }
        if (kpParams.keySize == 0) {
            kpParams.keySize = kpParams.algorithm == KeymasterDefs.KM_ALGORITHM_RSA ? 2048 : 256;
        }
        if (kpParams.certificateSubject == null) {
            kpParams.certificateSubject = new X500Principal("CN=Android Keystore Key");
        }
        if (kpParams.certificateSerial == null) {
            kpParams.certificateSerial = new BigInteger(63, new SecureRandom());
        }
        if (kpParams.certificateNotBefore == null) {
            kpParams.certificateNotBefore = new Date();
        }
        if (kpParams.certificateNotAfter == null) {
            Calendar cal = Calendar.getInstance();
            cal.add(Calendar.YEAR, 1);
            kpParams.certificateNotAfter = cal.getTime();
        }

        KeyPair kp = CertificateGenerator.generateKeyPair(kpParams);
        if (kp == null) {
            throw new IllegalStateException("Failed to generate software key pair");
        }
        List<Certificate> chain = CertificateGenerator.generateCertificateChain(
                kp, kpParams, securityLevel, callerUid);
        if (chain == null || chain.isEmpty()) {
            throw new IllegalStateException("Failed to generate software certificate chain");
        }

        KeyMaterial out = new KeyMaterial();
        out.keyData = kp.getPrivate().getEncoded();
        try {
            out.certificate = chain.get(0).getEncoded();
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            for (int i = 1; i < chain.size(); i++) {
                baos.write(chain.get(i).getEncoded());
            }
            out.certificateChain = baos.toByteArray();
        } catch (IOException | CertificateException e) {
            throw new IllegalStateException("Failed to encode software certificate", e);
        }
        Log.i(TAG, "Generated software attestation (" + chain.size() + " certificates)");
        return out;
    }

    private static byte[] identityBytes(String forAttestation, String fallback) {
        String value = (forAttestation == null || forAttestation.isEmpty()
                || "unknown".equalsIgnoreCase(forAttestation)) ? fallback : forAttestation;
        return (value == null || value.isEmpty())
                ? null : value.getBytes(StandardCharsets.UTF_8);
    }

    public static void register() {
        try {
            CertProcessorService service = new CertProcessorService();
            sInstance = service;
            ServiceManager.addService(SERVICE_NAME, service);
            Log.i(TAG, "Registered " + SERVICE_NAME);
        } catch (Throwable t) {
            Log.e(TAG, "Failed to register " + SERVICE_NAME, t);
        }
    }
}
