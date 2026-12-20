package com.company.migrator.common;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.Base64;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class AesGcmCryptoUtilTest {

    @Test
    void testFreshKeyGenerationOnLimitedJceJvm(@TempDir Path tempDir) throws Exception {
        AesGcmCryptoUtil util = new AesGcmCryptoUtil(tempDir, null, false);
        Path keyFile = tempDir.resolve(".secret.key");
        Assertions.assertTrue(Files.exists(keyFile));
        byte[] stored = Base64.getDecoder().decode(new String(Files.readAllBytes(keyFile), StandardCharsets.UTF_8).trim());
        Assertions.assertEquals(16, stored.length);

        String cipher = util.encrypt("MySecret#2026");
        Assertions.assertEquals("MySecret#2026", util.decrypt(cipher));

        // Even if JVM is later upgraded to support AES-256, stored 16-byte key keeps working seamlessly
        AesGcmCryptoUtil upgradedUtil = new AesGcmCryptoUtil(tempDir, null, true);
        Assertions.assertEquals("MySecret#2026", upgradedUtil.decrypt(cipher));
    }

    @Test
    void testExisting256BitKeyFileAutoNormalizedOnLimitedJceJvm(@TempDir Path tempDir) throws Exception {
        byte[] raw32 = new byte[32];
        new SecureRandom().nextBytes(raw32);
        Path keyFile = tempDir.resolve(".secret.key");
        Files.write(keyFile, Base64.getEncoder().encodeToString(raw32).getBytes(StandardCharsets.UTF_8));

        AesGcmCryptoUtil util = new AesGcmCryptoUtil(tempDir, null, false);
        byte[] normalized = Base64.getDecoder().decode(new String(Files.readAllBytes(keyFile), StandardCharsets.UTF_8).trim());
        Assertions.assertEquals(16, normalized.length);

        String cipher = util.encrypt("DM8_Pass@123");
        Assertions.assertEquals("DM8_Pass@123", util.decrypt(cipher));
    }

    @Test
    void testEnv256BitKeyFallbackAcrossJdkUpgrade(@TempDir Path tempDir) {
        byte[] raw32 = new byte[32];
        new SecureRandom().nextBytes(raw32);
        String envKey = Base64.getEncoder().encodeToString(raw32);

        AesGcmCryptoUtil limitedUtil = new AesGcmCryptoUtil(tempDir, envKey, false);
        String cipherFrom128 = limitedUtil.encrypt("OraclePwd!99");
        Assertions.assertEquals("OraclePwd!99", limitedUtil.decrypt(cipherFrom128));

        AesGcmCryptoUtil fullUtil = new AesGcmCryptoUtil(tempDir, envKey, true);
        // Decrypts legacy 128-bit ciphertext via fallback128Key
        Assertions.assertEquals("OraclePwd!99", fullUtil.decrypt(cipherFrom128));
        // Encrypts new values with 256-bit key
        String cipherFrom256 = fullUtil.encrypt("NewPwd!88");
        Assertions.assertEquals("NewPwd!88", fullUtil.decrypt(cipherFrom256));
    }
}
