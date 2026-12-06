/*
 * SPDX-FileCopyrightText: crDroid Android Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.server.pm;

import android.annotation.Nullable;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.content.pm.SigningDetails;
import android.content.pm.SigningInfo;
import android.util.Base64;
import android.util.PackageUtils;
import android.util.Slog;

import java.security.cert.CertificateException;
import java.util.Arrays;
import java.util.Map;

/**
 * Reports the original signature of re-signed Google system apps to GMS, which
 * only serves some APIs to callers carrying Google's certificate.
 */
final class GmsSignatureOverrides {

    private static final String TAG = "GmsSignatureOverrides";

    // Pixel platform key used for Quick Share Extension.
    private static final String PIXEL_PLATFORM_CERT_2025 =
            "MIIFyDCCA7CgAwIBAgIUIafeer8K+VAhNKycvbPwyfAbGWYwDQYJKoZIhvcNAQEL" +
            "BQAwdDELMAkGA1UEBhMCVVMxEzARBgNVBAgTCkNhbGlmb3JuaWExFjAUBgNVBAcT" +
            "DU1vdW50YWluIFZpZXcxFDASBgNVBAoTC0dvb2dsZSBJbmMuMRAwDgYDVQQLEwdB" +
            "bmRyb2lkMRAwDgYDVQQDEwdBbmRyb2lkMCAXDTI1MDcwMTIwNDYyMFoYDzIwNTUw" +
            "NzAxMjA0NjIwWjB0MQswCQYDVQQGEwJVUzETMBEGA1UECBMKQ2FsaWZvcm5pYTEW" +
            "MBQGA1UEBxMNTW91bnRhaW4gVmlldzEUMBIGA1UEChMLR29vZ2xlIEluYy4xEDAO" +
            "BgNVBAsTB0FuZHJvaWQxEDAOBgNVBAMTB0FuZHJvaWQwggIiMA0GCSqGSIb3DQEB" +
            "AQUAA4ICDwAwggIKAoICAQC23rML8mMpcI3RfgljZeJIOeuf4LZ1Y27F5b1rQ9Zv" +
            "Ovuc/I/V/KjSJws8PtK4+pvbydxRjKxpOE9jud2GepIF5/ylHfEhk120hAjhH8QX" +
            "S3atg7KpDa6gnQp3AIbYc5AT/QY0E5WfOc1S7LpQMouODkIXNqr6KT45TOm/NcJe" +
            "0RtoLqZNXLdDYB3oRsOGy971cyXFug0PU31fv/7JNQhlqkPrOpNZSMnC5kOQE7Yc" +
            "BStg/AGFtuxxj0AMIgVF6aDzcpXjRrQdNMi/yuZsPvWfjHWJe2bXTX0fBrqiw371" +
            "2Xm3+1o9aJZwPEbc+6MSLvf7b+OCZ4qUI5XyZkibVUFOCXRkXAtpgOyIBOtdYZEI" +
            "gAeWNLpHzaWKRBZ4MR1WYQseStxJ7rHfA1FiudiqrX85VwlmYHe0SshdtAYr4zmj" +
            "VukQFq1VE9MFSJbtZhCUc7hmVieOMxetkuJcyBKbIEcw8VJLCd4jy6NfMnSbGgex" +
            "aPGzT4uLj4OnNWdKWvPVA7ynKkB8Ssj8b9wgDPSHQJDqpu+Aq3ERygJAb6RVWFea" +
            "QJxJPlaHIzV2P5P3ypdAyuxlzuSQdDoAVPotSWdaCUtAMTeyPXSc7WotDhU0um6y" +
            "vegSOqL/14zcVIuByeuBfV+E7NqNDSaLmnMPmEdhUC+oP5Za63vxbL9m4E/aQppP" +
            "3wIDAQABo1AwTjAMBgNVHRMEBTADAQH/MB0GA1UdDgQWBBTB1tlUkUSWge0AIACC" +
            "R3iW9DfqkzAfBgNVHSMEGDAWgBTB1tlUkUSWge0AIACCR3iW9DfqkzANBgkqhkiG" +
            "9w0BAQsFAAOCAgEAlzkmrmTbajgZjNES1sp0urGE0ELkcbQJJPDZK6mysJMe6hHQ" +
            "cWVYPdrgeL7o3zID0keg7387tal2OEM1Ta/AbnusoY5arZThEfzX/fp7xuw2POft" +
            "tbEtonvx0xK53DtH9h1S0wPOvfBtJdHvM4cbQtwMoYtxOmAbZkzSQw+U2sM1CmvH" +
            "2damArPe3stAYD2WHwvBLaOLREbNFcV1XNz5PhS0xKKUs/7DGtHQBw7lmnuMa8x3" +
            "tYK2QeyVWsdFYaYfv8o0u3ZnZCJtsjhmhEe8VHP+PfhGKMqyeqN1Ce5fSe2/yyJR" +
            "XAI1VMs3f6eHDl75AsgaAjxoEN/HQDzlc6pHzM+XCK7orykyP8oAUe6OqQIWj6pY" +
            "1gxRpuSAnKYDlsllQFm8hsdRzKBjRRCBHdTrtDvJOt5MjTsuCyu8T0fNyLl0keM/" +
            "mMMo0yrSisXG7EeeqVXetzu7F/Zj5fGmjvinN5c00MYNSfAqz8J3zLtWX0EmnzQY" +
            "Mv0l0glT1k25CFZl5oorQ6PrauSwUgZmVX1ooKQuLVn6Tl5wTVXVofW3ovsPmg61" +
            "cBSE4thfigkCBx/iZQcX38FUUMtq+7sRO/+2+kzSihXZ0qnUxMYqKtong6pvsh7u" +
            "FllfSp1Qk78ZvmnR6EeUJ8sJdmsGg0kvcW4qk71FYWucBVXT2AD9hVBlmNQ=";

    private static final Map<String, Signature> SIGNATURES = Map.of(
            "com.google.android.mosey", decode(PIXEL_PLATFORM_CERT_2025));

    private GmsSignatureOverrides() {}

    private static Signature decode(String cert) {
        return new Signature(Base64.decode(cert, Base64.DEFAULT));
    }

    @Nullable
    static Signature getSignature(String packageName) {
        return packageName != null ? SIGNATURES.get(packageName) : null;
    }

    static void apply(PackageInfo packageInfo, Signature signature, long flags) {
        final Signature[] signatures = new Signature[]{signature};
        if ((flags & PackageManager.GET_SIGNATURES) != 0) {
            packageInfo.signatures = signatures;
        }
        if ((flags & PackageManager.GET_SIGNING_CERTIFICATES) != 0) {
            try {
                packageInfo.signingInfo = new SigningInfo(new SigningDetails(signatures,
                        SigningDetails.SignatureSchemeVersion.SIGNING_BLOCK_V3,
                        SigningDetails.toSigningKeys(signatures), null));
            } catch (CertificateException e) {
                Slog.e(TAG, "Failed to build signing info", e);
            }
        }
    }

    static boolean hasCertificate(Signature signature, byte[] certificate, int type) {
        final byte[] encoded = signature.toByteArray();
        switch (type) {
            case PackageManager.CERT_INPUT_RAW_X509:
                return Arrays.equals(encoded, certificate);
            case PackageManager.CERT_INPUT_SHA256:
                return Arrays.equals(PackageUtils.computeSha256DigestBytes(encoded), certificate);
            default:
                return false;
        }
    }
}
