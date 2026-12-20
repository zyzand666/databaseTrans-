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
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.Set;
import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * AES-GCM credential encryption (256-bit when JVM JCE supports it, automatically falling back to 128-bit on
 * older JDK 8 installations with limited JCE policy). Key loaded from env MIGRATOR_SECRET_KEY or auto-generated
 * in workDir/.secret.key.
 */
public class AesGcmCryptoUtil {
    private static final Logger log = LoggerFactory.getLogger(AesGcmCryptoUtil.class);
    private static final String ALGORITHM = "AES/GCM/NoPadding";
    private static final int IV_LENGTH = 12;
    private static final int TAG_BITS = 128;

    private final SecretKey secretKey;
    private final SecretKey fallback128Key;
    private final SecureRandom secureRandom = new SecureRandom();

    public AesGcmCryptoUtil(Path workDir) {
        this(workDir, System.getenv("MIGRATOR_SECRET_KEY"), supportsAes256());
    }

    AesGcmCryptoUtil(Path workDir, String envKey, boolean aes256Supported) {
        KeyBundle bundle = loadOrCreateKey(workDir, envKey, aes256Supported);
        this.secretKey = bundle.primary;
        this.fallback128Key = bundle.fallback128;
    }

    private static class KeyBundle {
        final SecretKey primary;
        final SecretKey fallback128;

        KeyBundle(SecretKey primary, SecretKey fallback128) {
            this.primary = primary;
            this.fallback128 = fallback128;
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

    private KeyBundle loadOrCreateKey(Path workDir, String envKey, boolean aes256Supported) {
        try {
            byte[] keyBytes;
            boolean fromFile = false;
            Path keyFile = null;

            if (envKey != null && !envKey.trim().isEmpty()) {
                keyBytes = Base64.getDecoder().decode(envKey.trim());
            } else {
                Files.createDirectories(workDir);
                keyFile = workDir.resolve(".secret.key");
                fromFile = true;
                if (Files.exists(keyFile)) {
                    String content = new String(Files.readAllBytes(keyFile), StandardCharsets.UTF_8).trim();
                    keyBytes = Base64.getDecoder().decode(content);
                } else {
                    int keyLen = aes256Supported ? 32 : 16;
                    keyBytes = new byte[keyLen];
                    secureRandom.nextBytes(keyBytes);
                    String encoded = Base64.getEncoder().encodeToString(keyBytes);
                    writeKeyFileSecurely(keyFile, encoded.getBytes(StandardCharsets.UTF_8));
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

            if (keyBytes.length == 32 && !aes256Supported) {
                byte[] downgraded = Arrays.copyOf(keyBytes, 16);
                if (fromFile && keyFile != null) {
                    String encoded = Base64.getEncoder().encodeToString(downgraded);
                    writeKeyFileSecurely(keyFile, encoded.getBytes(StandardCharsets.UTF_8));
                    log.warn("Detected 256-bit key in {} on a JCE-limited JVM (max AES-128). "
                            + "Automatically normalized key file to 128-bit for compatibility.",
                            keyFile.toAbsolutePath());
                } else {
                    log.warn("Detected 256-bit MIGRATOR_SECRET_KEY on a JCE-limited JVM (max AES-128). "
                            + "Automatically using first 128 bits for compatibility.");
                }
                return new KeyBundle(new SecretKeySpec(downgraded, "AES"), null);
            }

            SecretKey primary = new SecretKeySpec(keyBytes, "AES");
            SecretKey fallback128 = keyBytes.length == 32
                    ? new SecretKeySpec(Arrays.copyOf(keyBytes, 16), "AES")
                    : null;
            return new KeyBundle(primary, fallback128);
        } catch (Exception e) {
            throw new IllegalStateException("Failed to initialize AES secret key: " + e.getMessage(), e);
        }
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
        if (cipherText == null || cipherText.isEmpty()) {
            return "";
        }
        try {
            return decryptWithKey(cipherText, secretKey);
        } catch (Exception primaryEx) {
            if (fallback128Key != null) {
                try {
                    return decryptWithKey(cipherText, fallback128Key);
                } catch (Exception ignored) {
                    // Fall through and report primary exception
                }
            }
            throw new IllegalStateException(
                    "Failed to decrypt credential (" + primaryEx.getClass().getSimpleName() + ": "
                            + primaryEx.getMessage() + ")",
                    primaryEx);
        }
    }

    private String decryptWithKey(String cipherText, SecretKey key) throws Exception {
        byte[] decoded = Base64.getDecoder().decode(cipherText);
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
