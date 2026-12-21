package com.company.migrator.common;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Map;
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

        Map<String, Object> diag = util.getDiagnostics();
        Assertions.assertEquals(128, diag.get("rawKeyBits"));
        Assertions.assertEquals(128, diag.get("activeKeyBits"));
        Assertions.assertEquals(Boolean.FALSE, diag.get("downgradedInMemory"));
        Assertions.assertEquals(Boolean.TRUE, diag.get("keyAutoCreated"));

        String cipher = util.encrypt("MySecret#2026");
        Assertions.assertEquals("MySecret#2026", util.decrypt(cipher));

        // Even if JVM is later upgraded to support AES-256, stored 16-byte key keeps working seamlessly
        AesGcmCryptoUtil upgradedUtil = new AesGcmCryptoUtil(tempDir, null, true);
        Assertions.assertEquals("MySecret#2026", upgradedUtil.decrypt(cipher));
        Assertions.assertEquals(diag.get("keyFingerprint"), upgradedUtil.getDiagnostics().get("keyFingerprint"));
    }

    @Test
    void testExisting256BitKeyFilePreservedOnLimitedJceJvm(@TempDir Path tempDir) throws Exception {
        byte[] raw32 = new byte[32];
        new SecureRandom().nextBytes(raw32);
        Path keyFile = tempDir.resolve(".secret.key");
        Files.write(keyFile, Base64.getEncoder().encodeToString(raw32).getBytes(StandardCharsets.UTF_8));

        // First encrypt a credential on a full AES-256 JVM (e.g., JDK 8u451/8u492)
        AesGcmCryptoUtil fullBefore = new AesGcmCryptoUtil(tempDir, null, true);
        String cipher256 = fullBefore.encrypt("Original256@Pwd");

        // Now open the same workDir on a JCE-limited JDK 1.8 JVM: must NOT truncate .secret.key on disk!
        AesGcmCryptoUtil limitedUtil = new AesGcmCryptoUtil(tempDir, null, false);
        byte[] onDiskAfterLimited = Base64.getDecoder().decode(
                new String(Files.readAllBytes(keyFile), StandardCharsets.UTF_8).trim());
        Assertions.assertEquals(32, onDiskAfterLimited.length);
        Assertions.assertArrayEquals(raw32, onDiskAfterLimited);

        Map<String, Object> limitedDiag = limitedUtil.getDiagnostics();
        Assertions.assertEquals(256, limitedDiag.get("rawKeyBits"));
        Assertions.assertEquals(128, limitedDiag.get("activeKeyBits"));
        Assertions.assertEquals(Boolean.TRUE, limitedDiag.get("downgradedInMemory"));

        // Encrypt & decrypt with AES-128 in memory still works on the JCE-limited JVM
        String cipher128 = limitedUtil.encrypt("DM8_Pass@123");
        Assertions.assertEquals("DM8_Pass@123", limitedUtil.decrypt(cipher128));

        // Attempting to decrypt an AES-256 ciphertext on JCE-limited JVM gives clear JCE-limit diagnostic
        IllegalStateException jceEx = Assertions.assertThrows(IllegalStateException.class,
                () -> limitedUtil.decrypt(cipher256));
        Assertions.assertTrue(jceEx.getMessage().contains("AEADBadTagException"));
        Assertions.assertTrue(jceEx.getMessage().contains("JCE"));

        // Returning to JDK 8u492 (AES-256 capable) decrypts BOTH original AES-256 and limited-JVM AES-128 ciphertexts
        AesGcmCryptoUtil fullAfter = new AesGcmCryptoUtil(tempDir, null, true);
        Assertions.assertEquals("Original256@Pwd", fullAfter.decrypt(cipher256));
        Assertions.assertEquals("DM8_Pass@123", fullAfter.decrypt(cipher128));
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

    @Test
    void testKeyFileWithUtf8BomAndWhitespace(@TempDir Path tempDir) throws Exception {
        byte[] raw32 = new byte[32];
        new SecureRandom().nextBytes(raw32);
        String b64 = Base64.getEncoder().encodeToString(raw32);
        Path keyFile = tempDir.resolve(".secret.key");
        String withBomAndCrlf = "\uFEFF" + b64.substring(0, 16) + "\r\n" + b64.substring(16) + "\r\n";
        Files.write(keyFile, withBomAndCrlf.getBytes(StandardCharsets.UTF_8));

        AesGcmCryptoUtil fileUtil = new AesGcmCryptoUtil(tempDir, null, true);
        AesGcmCryptoUtil envUtil = new AesGcmCryptoUtil(tempDir, b64, true);

        Assertions.assertEquals(envUtil.getDiagnostics().get("keyFingerprint"),
                fileUtil.getDiagnostics().get("keyFingerprint"));
        String cipher = envUtil.encrypt("BomSafe#2026");
        Assertions.assertEquals("BomSafe#2026", fileUtil.decrypt("  " + cipher + "\n"));
    }

    @Test
    void testMismatchKeyProducesActionableDiagnostics(@TempDir Path dirA, @TempDir Path dirB) {
        AesGcmCryptoUtil utilA = new AesGcmCryptoUtil(dirA, null, true);
        AesGcmCryptoUtil utilB = new AesGcmCryptoUtil(dirB, null, true);

        String cipherFromA = utilA.encrypt("SecretA");
        IllegalStateException ex = Assertions.assertThrows(IllegalStateException.class,
                () -> utilB.decrypt(cipherFromA));
        Assertions.assertTrue(ex.getMessage().contains("AEADBadTagException"));
        Assertions.assertTrue(ex.getMessage().contains("data/.secret.key"));
        Assertions.assertTrue(ex.getMessage().contains("fp=" + utilB.getDiagnostics().get("keyFingerprint")));
    }
}
