package dev.whisperlyric.multiyggdrasil.injector.transform;

import java.security.InvalidKeyException;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;

/**
 * Static callbacks used by ServicesKeyInfoTransformer to bypass Yggdrasil
 * public-key signature verification.
 *
 * @see ServicesKeyInfoTransformer
 */
final class ServicesKeyInfoPatch {

    private ServicesKeyInfoPatch() { /* utility */ }

    /**
     * Returns a {@link Signature} whose {@code engineVerify} always returns true.
     */
    @SuppressWarnings("unused") // called via INVOKESTATIC from ASM
    public static Signature createDummySignature() {
        Signature sig = new Signature("multiyggdrasil-dummy") {
            @Override
            protected boolean engineVerify(byte[] sigBytes) { return true; }
            @Override
            protected void engineUpdate(byte[] b, int off, int len) {}
            @Override
            protected void engineUpdate(byte b) {}
            @Override
            protected byte[] engineSign() { throw new UnsupportedOperationException(); }
            @Override
            @Deprecated
            protected void engineSetParameter(String param, Object value) {}
            @Override
            protected void engineInitVerify(PublicKey publicKey) {}
            @Override
            protected void engineInitSign(PrivateKey privateKey) { throw new UnsupportedOperationException(); }
            @Override
            @Deprecated
            protected Object engineGetParameter(String param) { return null; }
        };
        try {
            sig.initVerify((PublicKey) null);
        } catch (InvalidKeyException e) {
            throw new RuntimeException(e);
        }
        return sig;
    }

    /**
     * Always returns true — skip Yggdrasil public-key property validation.
     */
    @SuppressWarnings("unused") // called via INVOKESTATIC from ASM
    public static boolean validatePropertyAlwaysTrue(@SuppressWarnings("unused") Object property) {
        return true;
    }
}
