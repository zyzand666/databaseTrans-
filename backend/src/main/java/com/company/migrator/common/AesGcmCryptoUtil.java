package com.company.migrator.common;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import javax.crypto.AEADBadTagException;
import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * AES-GCM credential encryption (256-bit when JVM JCE supports it, automatically falling back to 128-bit in memory on
 * older JDK 8 installations with limited JCE policy without modifying/truncating existing key files on disk).
 * Key loaded from env MIGRATOR_SECRET_KEY, system property -Dmigrator.secret-key, or auto-generated in workDir/.secret.key.
 */
public class AesGcmCryptoUtil {
    private static final Logger log = LoggerFactory.getLogger(AesGcmCryptoUtil.class);
    private static final String ALGORITHM = "AES/GCM/NoPadding";
    private static final int IV_LENGTH = 12;
    private static final int TAG_BITS = 128;
    private static final int MIN_CIPHER_BYTES = IV_LENGTH + (TAG_BITS / 8);

    private final SecretKey secretKey;
    private final SecretKey fallback128Key;
    private final boolean aes256Supported;
    private final int rawKeyBits;
    private final int activeKeyBits;
    private final boolean downgradedInMemory;
    private final String keySource;
    private final boolean keyAutoCreated;
    private final String keyFingerprint;
    private final SecureRandom secureRandom = new SecureRandom();

    public AesGcmCryptoUtil(Path workDir) {
        this(workDir, resolveConfiguredKey(), resolveConfiguredKeySource(), supportsAes256());
    }

    AesGcmCryptoUtil(Path workDir, String envKey, boolean aes256Supported) {
        this(workDir, envKey, (envKey != null && !envKey.trim().isEmpty()) ? "ENV" : "FILE", aes256Supported);
    }

    private AesGcmCryptoUtil(Path workDir, String configuredKey, String configuredSource, boolean aes256Supported) {
        this.aes256Supported = aes256Supported;
        KeyBundle bundle = loadOrCreateKey(workDir, configuredKey, configuredSource, aes256Supported);
        this.secretKey = bundle.primary;
        this.fallback128Key = bundle.fallback128;
        this.rawKeyBits = bundle.rawKeyBits;
        this.activeKeyBits = bundle.activeKeyBits;
        this.downgradedInMemory = bundle.downgradedInMemory;
        this.keySource = bundle.keySource;
        this.keyAutoCreated = bundle.keyAutoCreated;
        this.keyFingerprint = bundle.keyFingerprint;
        log.info("AES-GCM credential cipher initialized: mode=AES-{}-GCM, rawKeyBits={}, source={}, "
                        + "aes256Supported={}, downgradedInMemory={}, autoCreated={}, keyFp={}",
                activeKeyBits, rawKeyBits, keySource, aes256Supported, downgradedInMemory, keyAutoCreated, keyFingerprint);
    }

    private static String resolveConfiguredKey() {
        String env = System.getenv("MIGRATOR_SECRET_KEY");
        if (env != null && !env.trim().isEmpty()) {
            return env;
        }
        String prop = System.getProperty("migrator.secret-key");
        if (prop != null && !prop.trim().isEmpty()) {
            return prop;
        }
        return null;
    }

    private static String resolveConfiguredKeySource() {
        String env = System.getenv("MIGRATOR_SECRET_KEY");
        if (env != null && !env.trim().isEmpty()) {
            return "ENV";
        }
        String prop = System.getProperty("migrator.secret-key");
        if (prop != null && !prop.trim().isEmpty()) {
            return "SYS_PROP";
        }
        return "FILE";
    }

    private static class KeyBundle {
        final SecretKey primary;
        final SecretKey fallback128;
        final int rawKeyBits;
        final int activeKeyBits;
        final boolean downgradedInMemory;
        final String keySource;
        final boolean keyAutoCreated;
        final String keyFingerprint;

        KeyBundle(SecretKey primary, SecretKey fallback128, int rawKeyBits, int activeKeyBits,
                  boolean downgradedInMemory, String keySource, boolean keyAutoCreated, String keyFingerprint) {
            this.primary = primary;
            this.fallback128 = fallback128;
            this.rawKeyBits = rawKeyBits;
            this.activeKeyBits = activeKeyBits;
            this.downgradedInMemory = downgradedInMemory;
            this.keySource = keySource;
            this.keyAutoCreated = keyAutoCreated;
            this.keyFingerprint = keyFingerprint;
        }
    }

    static boolean supportsAes256() {
        try {
            if (Cipher.getMaxAllowedKeyLength("AES") < 256) {
                return false;
            }
            Cipher cipher = Cipher.getInstance(ALGORITHM);
            cipher.init(
                    Cipher.ENCRYPT_MODE,
                    new SecretKeySpec(new byte[32], "AES"),
                    new GCMParameterSpec(TAG_BITS, new byte[IV_LENGTH]));
            return true;
        } catch (Exception e) {
            log.warn("JVM does not support AES-256-GCM ({}: {}), will use AES-128-GCM",
                    e.getClass().getSimpleName(), e.getMessage());
            return false;
        }
    }

    private KeyBundle loadOrCreateKey(Path workDir, String envKey, String configuredSource, boolean aes256Supported) {
        try {
            byte[] keyBytes;
            String source = configuredSource != null ? configuredSource : "FILE";
            boolean autoCreated = false;
            Path keyFile = null;

            if (envKey != null && !envKey.trim().isEmpty()) {
                keyBytes = decodeBase64Key(envKey);
            } else {
                source = "FILE";
                Files.createDirectories(workDir);
                keyFile = workDir.resolve(".secret.key");
                if (Files.exists(keyFile)) {
                    String content = new String(Files.readAllBytes(keyFile), StandardCharsets.UTF_8);
                    keyBytes = decodeBase64Key(content);
                } else {
                    int keyLen = aes256Supported ? 32 : 16;
                    keyBytes = new byte[keyLen];
                    secureRandom.nextBytes(keyBytes);
                    String encoded = Base64.getEncoder().encodeToString(keyBytes);
                    writeKeyFileSecurely(keyFile, encoded.getBytes(StandardCharsets.UTF_8));
                    autoCreated = true;
                    if (keyLen == 16) {
                        log.warn("Current JVM has limited JCE policy (AES max 128-bit). Generated 128-bit AES key at {}. "
                                + "Upgrade to JDK 8u161+ or enable JCE Unlimited Strength Policy for AES-256.",
                                keyFile.toAbsolutePath());
                    }
                }
            }

            if (keyBytes.length != 16 && keyBytes.length != 32) {
                throw new IllegalStateException("Invalid AES key length: " + keyBytes.length);
            }

            int rawBits = keyBytes.length * 8;
            String fp = computeKeyFingerprint(keyBytes);

            if (keyBytes.length == 32 && !aes256Supported) {
                // Never overwrite/truncate existing 256-bit key file on disk; derive 128-bit key in memory only
                // so upgrading or moving back to JDK 8u161+ keeps the original 256-bit key intact.
                byte[] downgraded = Arrays.copyOf(keyBytes, 16);
                if (keyFile != null) {
                    log.warn("Detected 256-bit key in {} on a JCE-limited JVM (max AES-128). "
                            + "Preserving original 256-bit key file intact and using first 128 bits in memory for compatibility.",
                            keyFile.toAbsolutePath());
                } else {
                    log.warn("Detected 256-bit key from {} on a JCE-limited JVM (max AES-128). "
                            + "Automatically using first 128 bits in memory for compatibility.", source);
                }
                return new KeyBundle(new SecretKeySpec(downgraded, "AES"), null,
                        rawBits, 128, true, source, autoCreated, fp);
            }

            SecretKey primary = new SecretKeySpec(keyBytes, "AES");
            SecretKey fallback128 = keyBytes.length == 32
                    ? new SecretKeySpec(Arrays.copyOf(keyBytes, 16), "AES")
                    : null;
            return new KeyBundle(primary, fallback128,
                    rawBits, rawBits, false, source, autoCreated, fp);
        } catch (Exception e) {
            throw new IllegalStateException("Failed to initialize AES secret key: " + e.getMessage(), e);
        }
    }

    private static byte[] decodeBase64Key(String raw) {
        if (raw == null) {
            throw new IllegalArgumentException("Empty AES secret key");
        }
        String cleaned = raw;
        if (!cleaned.isEmpty() && cleaned.charAt(0) == '\uFEFF') {
            cleaned = cleaned.substring(1);
        }
        cleaned = cleaned.replaceAll("\\s+", "");
        if (cleaned.isEmpty()) {
            throw new IllegalArgumentException("Empty AES secret key");
        }
        return Base64.getDecoder().decode(cleaned);
    }

    private static String computeKeyFingerprint(byte[] keyBytes) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            md.update("mig-key-fp:".getBytes(StandardCharsets.UTF_8));
            byte[] digest = md.digest(keyBytes);
            StringBuilder sb = new StringBuilder(8);
            for (int i = 0; i < 4 && i < digest.length; i++) {
                sb.append(String.format("%02x", digest[i] & 0xff));
            }
            return sb.toString();
        } catch (Exception e) {
            return "unknown";
        }
    }

    public Map<String, Object> getDiagnostics() {
        Map<String, Object> map = new LinkedHashMap<String, Object>();
        map.put("algorithm", ALGORITHM);
        map.put("aes256Supported", Boolean.valueOf(aes256Supported));
        map.put("rawKeyBits", Integer.valueOf(rawKeyBits));
        map.put("activeKeyBits", Integer.valueOf(activeKeyBits));
        map.put("downgradedInMemory", Boolean.valueOf(downgradedInMemory));
        map.put("keySource", keySource);
        map.put("keyAutoCreated", Boolean.valueOf(keyAutoCreated));
        map.put("keyFingerprint", keyFingerprint);
        return Collections.unmodifiableMap(map);
    }

    private void writeKeyFileSecurely(Path keyFile, byte[] data) throws IOException {
        if (!Files.exists(keyFile)) {
            try {
                Set<PosixFilePermission> perms = PosixFilePermissions.fromString("rw-------");
                Files.createFile(keyFile, PosixFilePermissions.asFileAttribute(perms));
            } catch (UnsupportedOperationException ignored) {
                // Non-POSIX filesystem (e.g. Windows): smoothly skip initial POSIX attributes
            } catch (FileAlreadyExistsException ignored) {
                // Concurrent creation; will overwrite and enforce permissions below
            } catch (Exception e) {
                log.debug("Could not pre-create secret key file with POSIX 600 attributes: {}", e.getMessage());
            }
        }
        Files.write(keyFile, data,
                StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
        restrictKeyFilePermissions(keyFile);
    }

    private void restrictKeyFilePermissions(Path keyFile) {
        if (keyFile == null) {
            return;
        }
        try {
            if (Files.getFileStore(keyFile).supportsFileAttributeView(PosixFileAttributeView.class)) {
                Set<PosixFilePermission> perms = PosixFilePermissions.fromString("rw-------");
                Files.setPosixFilePermissions(keyFile, perms);
            }
        } catch (UnsupportedOperationException ignored) {
            // Non-POSIX filesystem (e.g. Windows): smoothly skip
        } catch (Exception e) {
            log.warn("Unable to set POSIX 600 permissions on secret key file {}: {}",
                    keyFile.toAbsolutePath(), e.getMessage());
        }
    }

    public String encrypt(String plainText) {
        if (plainText == null) {
            return "";
        }
        try {
            byte[] iv = new byte[IV_LENGTH];
            secureRandom.nextBytes(iv);
            Cipher cipher = Cipher.getInstance(ALGORITHM);
            cipher.init(Cipher.ENCRYPT_MODE, secretKey, new GCMParameterSpec(TAG_BITS, iv));
            byte[] encrypted = cipher.doFinal(plainText.getBytes(StandardCharsets.UTF_8));
            ByteBuffer bb = ByteBuffer.allocate(iv.length + encrypted.length);
            bb.put(iv);
            bb.put(encrypted);
            return Base64.getEncoder().encodeToString(bb.array());
        } catch (Exception e) {
            throw new IllegalStateException(
                    "Failed to encrypt value (" + e.getClass().getSimpleName() + ": " + e.getMessage() + ")", e);
        }
    }

    public String decrypt(String cipherText) {
        if (cipherText == null || cipherText.trim().isEmpty()) {
            return "";
        }
        String normalizedCipher = cipherText.trim();
        try {
            return decryptWithKey(normalizedCipher, secretKey);
        } catch (Exception primaryEx) {
            if (fallback128Key != null) {
                try {
                    return decryptWithKey(normalizedCipher, fallback128Key);
                } catch (Exception ignored) {
                    // Fall through and report primary exception
                }
            }
            String detail = primaryEx.getClass().getSimpleName() + ": " + primaryEx.getMessage();
            if (primaryEx instanceof AEADBadTagException) {
                if (downgradedInMemory) {
                    throw new IllegalStateException(
                            "Failed to decrypt credential (" + detail
                                    + ") - 当前 JVM 受 JCE 策略限制仅支持 AES-128，但主密钥为 256 位，无法解密此前由 AES-256 加密的凭据"
                                    + "（keySource=" + keySource + ", fp=" + keyFingerprint
                                    + "）；请升级至 JDK 8u161+ / 开启 JCE Unlimited 策略，或在「数据源管理」中重新编辑保存密码",
                            primaryEx);
                }
                throw new IllegalStateException(
                        "Failed to decrypt credential (" + detail
                                + ") - 当前主密钥与管控库中已加密凭据不匹配（keySource=" + keySource
                                + ", keyBits=" + rawKeyBits + ", activeBits=" + activeKeyBits
                                + ", fp=" + keyFingerprint
                                + (keyAutoCreated ? ", autoCreated=true" : "")
                                + "）；请检查是否与原环境同步了同一份 data/.secret.key（或环境变量 MIGRATOR_SECRET_KEY / -Dmigrator.secret-key）、"
                                + "启动工作目录是否一致，或在「数据源管理」中重新编辑保存该数据源密码",
                        primaryEx);
            }
            throw new IllegalStateException("Failed to decrypt credential (" + detail + ")", primaryEx);
        }
    }

    private String decryptWithKey(String cipherText, SecretKey key) throws Exception {
        byte[] decoded = Base64.getDecoder().decode(cipherText);
        if (decoded.length < MIN_CIPHER_BYTES) {
            throw new IllegalArgumentException("Ciphertext too short: " + decoded.length + " bytes");
        }
        ByteBuffer bb = ByteBuffer.wrap(decoded);
        byte[] iv = new byte[IV_LENGTH];
        bb.get(iv);
        byte[] encrypted = new byte[bb.remaining()];
        bb.get(encrypted);
        Cipher cipher = Cipher.getInstance(ALGORITHM);
        cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, iv));
        byte[] plain = cipher.doFinal(encrypted);
        return new String(plain, StandardCharsets.UTF_8);
    }
}
