package web;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/**
 * Stateless byte-level cipher used by the web server.
 *
 * <p>This deliberately implements the exact same on-disk format as
 * {@code core.FileEncryptorAndDecryptor} so that files encrypted with the
 * desktop application can be decrypted in the browser and vice versa:</p>
 *
 * <ul>
 *   <li>128 bytes: lowercase hex SHA-512 hash of the password</li>
 *   <li>then: plaintext bytes with a byte addition applied</li>
 * </ul>
 *
 * <p><strong>Legacy quirk:</strong> the Swing application's loop never
 * increments its {@code keyCounter}, so every byte is actually shifted by the
 * first character of the password rather than a repeating key. To keep files
 * interchangeable with the desktop app, this class reproduces that behaviour
 * exactly. The full password is still used for the hash header.</p>
 */
public final class FileCipher {

    /** Matches the block size used by the Swing application. */
    public static final int BLOCK_SIZE = 262144;

    /** SHA-512 rendered as lowercase hex is always 128 bytes. */
    public static final int HEADER_SIZE = 128;

    private FileCipher() {
    }

    public static String hash(String key) throws NoSuchAlgorithmException {
        MessageDigest md = MessageDigest.getInstance("SHA-512");
        byte[] digest = md.digest(key.getBytes(StandardCharsets.UTF_8));
        StringBuilder sb = new StringBuilder(HEADER_SIZE);
        for (int i = 0; i < digest.length; i++) {
            sb.append(Integer.toString((digest[i] & 0xff) + 0x100, 16).substring(1));
        }
        return sb.toString();
    }

    public static byte[] hashBytes(String key) throws NoSuchAlgorithmException {
        return hash(key).getBytes(StandardCharsets.US_ASCII);
    }

    /**
     * Encrypts {@code in} into {@code out}, writing the hash header first.
     * Does not close either stream.
     */
    public static void encrypt(InputStream in, OutputStream out, String key)
            throws IOException, NoSuchAlgorithmException {
        byte keyByte = legacyKeyByte(key);
        byte[] header = hashBytes(key);
        out.write(header, 0, HEADER_SIZE);

        byte[] buffer = new byte[BLOCK_SIZE];
        int read;
        while ((read = in.read(buffer)) != -1) {
            for (int i = 0; i < read; i++) {
                buffer[i] += keyByte;
            }
            out.write(buffer, 0, read);
        }
    }

    /**
     * Verifies the hash header and decrypts the remaining bytes into
     * {@code out}. Returns {@code false} (writing nothing beyond the failed
     * verification) when the password does not match. Does not close either
     * stream.
     */
    public static boolean decrypt(InputStream in, OutputStream out, String key)
            throws IOException, NoSuchAlgorithmException {
        byte keyByte = legacyKeyByte(key);

        byte[] header = new byte[HEADER_SIZE];
        int total = 0;
        while (total < HEADER_SIZE) {
            int read = in.read(header, total, HEADER_SIZE - total);
            if (read == -1) {
                break;
            }
            total += read;
        }
        if (total < HEADER_SIZE) {
            return false;
        }

        String stored = new String(header, StandardCharsets.US_ASCII);
        if (!stored.equals(hash(key))) {
            return false;
        }

        byte[] buffer = new byte[BLOCK_SIZE];
        int read;
        while ((read = in.read(buffer)) != -1) {
            for (int i = 0; i < read; i++) {
                buffer[i] -= keyByte;
            }
            out.write(buffer, 0, read);
        }
        return true;
    }

    private static byte legacyKeyByte(String key) {
        if (key == null || key.isEmpty()) {
            throw new IllegalArgumentException("Password must not be empty");
        }
        return (byte) key.charAt(0);
    }
}
