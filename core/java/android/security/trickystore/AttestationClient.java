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

import android.app.ActivityManager;
import android.app.IActivityManager;
import android.hardware.security.keymint.KeyParameter;
import android.os.Binder;
import android.os.Process;
import android.os.RemoteException;
import android.security.postprocessor.CertificateChain;
import android.security.postprocessor.IKeystoreCertificatePostProcessor;
import android.security.postprocessor.KeyMaterial;
import android.util.Log;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;

/**
 * App-side access to {@link CertProcessorService}. The keybox never leaves system_server.
 *
 * @hide
 */
public final class AttestationClient {
    private static final String TAG = "AttestationClient";

    private static volatile IKeystoreCertificatePostProcessor sProcessor;

    private AttestationClient() {}

    /** Returns null if this process is not a target or no keybox is loaded. */
    private static IKeystoreCertificatePostProcessor getProcessor() throws RemoteException {
        IKeystoreCertificatePostProcessor processor = sProcessor;
        if (processor == null) {
            IActivityManager am = ActivityManager.getService();
            if (am == null) return null;
            processor = IKeystoreCertificatePostProcessor.Stub.asInterface(
                    am.getSpoofAttestationProcessor());
            sProcessor = processor;
        }
        return processor;
    }

    /** Re-signs a stored attested chain if needed; returns {@code chain} itself otherwise. */
    public static Certificate[] processChain(Certificate[] chain) {
        if (chain == null || chain.length == 0 || !(chain[0] instanceof X509Certificate)
                || ((X509Certificate) chain[0]).getExtensionValue(
                        CertificateGenerator.ATTESTATION_OID.getId()) == null) {
            return chain;
        }
        // Calls from within system_server are local and must not use a nested caller's UID.
        final long token = Binder.clearCallingIdentity();
        try {
            IKeystoreCertificatePostProcessor processor = getProcessor();
            if (processor == null) return chain;

            CertificateChain in = new CertificateChain();
            in.leafCertificate = chain[0].getEncoded();
            ByteArrayOutputStream rest = new ByteArrayOutputStream();
            for (int i = 1; i < chain.length; i++) {
                rest.write(chain[i].getEncoded());
            }
            in.remainingChain = rest.toByteArray();

            CertificateChain out =
                    processor.processKeystoreCertificates(in, Process.myUid());
            if (out == null || out.leafCertificate == null
                    || Arrays.equals(in.leafCertificate, out.leafCertificate)) {
                return chain;
            }
            CertificateFactory factory = CertificateFactory.getInstance("X.509");
            List<Certificate> result = new ArrayList<>();
            result.add(factory.generateCertificate(
                    new ByteArrayInputStream(out.leafCertificate)));
            if (out.remainingChain != null && out.remainingChain.length > 0) {
                result.addAll(factory.generateCertificates(
                        new ByteArrayInputStream(out.remainingChain)));
            }
            return result.toArray(new Certificate[0]);
        } catch (Exception e) {
            Log.w(TAG, "Failed to process certificate chain", e);
            return chain;
        } finally {
            Binder.restoreCallingIdentity(token);
        }
    }

    /** Returns a new key with a signed chain, or null if this process is not eligible. */
    public static KeyMaterial generateSoftwareAttestation(
            Collection<KeyParameter> params, int securityLevel) {
        final long token = Binder.clearCallingIdentity();
        try {
            IKeystoreCertificatePostProcessor processor = getProcessor();
            return processor == null ? null : processor.generateSoftwareAttestation(
                    params.toArray(new KeyParameter[0]), securityLevel, Process.myUid());
        } catch (Exception e) {
            Log.w(TAG, "Software attestation unavailable", e);
            return null;
        } finally {
            Binder.restoreCallingIdentity(token);
        }
    }
}
