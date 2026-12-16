package com.elepay.merchanttools.pos;

import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.regex.Pattern;
import org.bouncycastle.crypto.engines.AESEngine;
import org.bouncycastle.crypto.macs.CMac;
import org.bouncycastle.crypto.params.KeyParameter;

/**
 * Checks the message an NTAG 424 DNA tag signs on each tap (NXP AN12196, "Secure Dynamic Messaging"), with the UID
 * and read counter mirrored in plain text and no other signed input: the tag's SDMMACInputOffset equals its
 * SDMMACOffset.
 */
final class TapTagSignature {
    private static final Pattern UID = Pattern.compile("[0-9A-Fa-f]{14}");
    private static final Pattern COUNTER = Pattern.compile("[0-9A-Fa-f]{6}");
    private static final Pattern MAC = Pattern.compile("[0-9A-Fa-f]{16}");
    private static final byte[] SESSION_LABEL = {0x3C, (byte) 0xC3, 0x00, 0x01, 0x00, (byte) 0x80};

    private TapTagSignature() {}

    /** @param counter three bytes in hex, most significant first, as the tag writes it in the address */
    static boolean isValid(byte[] key, String uid, String counter, String mac) {
        if (uid == null || counter == null || mac == null || !UID.matcher(uid).matches()
                || !COUNTER.matcher(counter).matches() || !MAC.matcher(mac).matches()) {
            return false;
        }
        HexFormat hex = HexFormat.of();
        byte[] ctr = hex.parseHex(counter);
        byte[] sessionInput = new byte[16];
        System.arraycopy(SESSION_LABEL, 0, sessionInput, 0, 6);
        System.arraycopy(hex.parseHex(uid), 0, sessionInput, 6, 7);
        for (int i = 0; i < 3; i++) sessionInput[13 + i] = ctr[2 - i]; // the signature uses it least significant first
        byte[] full = cmac(cmac(key, sessionInput), new byte[0]);
        byte[] expected = new byte[8];
        for (int i = 0; i < 8; i++) expected[i] = full[2 * i + 1];
        return MessageDigest.isEqual(expected, hex.parseHex(mac));
    }

    static int counter(String counter) {
        return HexFormat.fromHexDigits(counter);
    }

    private static byte[] cmac(byte[] key, byte[] message) {
        CMac mac = new CMac(AESEngine.newInstance());
        mac.init(new KeyParameter(key));
        mac.update(message, 0, message.length);
        byte[] out = new byte[16];
        mac.doFinal(out, 0);
        return out;
    }
}
