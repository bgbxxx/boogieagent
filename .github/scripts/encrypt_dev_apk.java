import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

public class EncryptDevApk {
    private static final byte[] MAGIC = "NIOBIE01".getBytes(StandardCharsets.US_ASCII);
    private static final int SALT_LEN = 16;
    private static final int NONCE_LEN = 12;
    private static final int CHUNK_SIZE = 65536;
    private static final int KDF_ROUNDS = 10_000;

    private static SecretKeySpec deriveKey(String secret, byte[] salt) throws Exception {
        byte[] secretBytes = secret.trim().getBytes(StandardCharsets.UTF_8);
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        md.update(salt);
        md.update(secretBytes);
        byte[] key = md.digest();
        for (int i = 1; i < KDF_ROUNDS; i++) {
            md.reset();
            md.update(key);
            md.update(salt);
            md.update(secretBytes);
            key = md.digest();
        }
        return new SecretKeySpec(key, "AES");
    }

    private static byte[] deriveChunkIv(byte[] baseNonce, int chunkIndex, byte isFinal) {
        byte[] iv = Arrays.copyOf(baseNonce, NONCE_LEN);
        iv[7] ^= isFinal;
        iv[8] ^= (byte) (chunkIndex >>> 24);
        iv[9] ^= (byte) (chunkIndex >>> 16);
        iv[10] ^= (byte) (chunkIndex >>> 8);
        iv[11] ^= (byte) chunkIndex;
        return iv;
    }

    private static byte[] buildAad(int chunkIndex, byte isFinal) {
        byte[] aad = new byte[13];
        System.arraycopy(MAGIC, 0, aad, 0, 8);
        aad[8] = (byte) (chunkIndex >>> 24);
        aad[9] = (byte) (chunkIndex >>> 16);
        aad[10] = (byte) (chunkIndex >>> 8);
        aad[11] = (byte) chunkIndex;
        aad[12] = isFinal;
        return aad;
    }

    private static void readFully(BufferedInputStream in, byte[] buf, int len) throws IOException {
        int off = 0;
        while (off < len) {
            int n = in.read(buf, off, len - off);
            if (n < 0) {
                throw new IOException("Unexpected EOF while reading input file");
            }
            off += n;
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 2) {
            System.err.println("Usage: java encrypt_dev_apk.java <input.apk> <output.apk.enc>");
            System.exit(1);
        }
        String secret = System.getenv("NIOBI_DEV_APK_KEY");
        if (secret == null || secret.trim().isEmpty()) {
            System.err.println("Missing NIOBI_DEV_APK_KEY environment variable");
            System.exit(1);
        }

        File inFile = new File(args[0]);
        File outFile = new File(args[1]);
        if (!inFile.isFile()) {
            System.err.println("Input file not found: " + inFile.getPath());
            System.exit(1);
        }

        SecureRandom rng = new SecureRandom();
        byte[] salt = new byte[SALT_LEN];
        byte[] baseNonce = new byte[NONCE_LEN];
        rng.nextBytes(salt);
        rng.nextBytes(baseNonce);

        SecretKeySpec keySpec = deriveKey(secret, salt);
        long remaining = inFile.length();

        try (BufferedInputStream bis = new BufferedInputStream(new FileInputStream(inFile), CHUNK_SIZE);
             DataOutputStream dos = new DataOutputStream(new BufferedOutputStream(new FileOutputStream(outFile), CHUNK_SIZE))) {
            dos.write(MAGIC);
            dos.write(salt);
            dos.write(baseNonce);
            dos.writeInt(CHUNK_SIZE);

            byte[] plainBuf = new byte[CHUNK_SIZE];
            int chunkIndex = 0;

            if (remaining == 0) {
                byte isFinal = 1;
                Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
                cipher.init(Cipher.ENCRYPT_MODE, keySpec, new GCMParameterSpec(128, deriveChunkIv(baseNonce, 0, isFinal)));
                cipher.updateAAD(buildAad(0, isFinal));
                byte[] ct = cipher.doFinal(new byte[0]);
                dos.writeByte(isFinal);
                dos.writeInt(ct.length);
                dos.write(ct);
            } else {
                while (remaining > 0) {
                    int toRead = (int) Math.min(CHUNK_SIZE, remaining);
                    readFully(bis, plainBuf, toRead);
                    remaining -= toRead;
                    byte isFinal = (remaining == 0) ? (byte) 1 : (byte) 0;

                    Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
                    cipher.init(Cipher.ENCRYPT_MODE, keySpec, new GCMParameterSpec(128, deriveChunkIv(baseNonce, chunkIndex, isFinal)));
                    cipher.updateAAD(buildAad(chunkIndex, isFinal));
                    byte[] ct = cipher.doFinal(plainBuf, 0, toRead);

                    dos.writeByte(isFinal);
                    dos.writeInt(ct.length);
                    dos.write(ct);
                    chunkIndex++;
                }
            }
            dos.flush();
        }
        System.out.println("Encrypted OK: " + inFile.getName() + " -> " + outFile.getName() + " (" + outFile.length() + " bytes)");
    }
}
