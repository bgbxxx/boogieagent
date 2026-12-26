package com.boogie.agent

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.AEADBadTagException
import javax.crypto.BadPaddingException
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

object DevApkCrypto {
    private val MAGIC = "NIOBIE01".toByteArray(Charsets.US_ASCII)
    private const val SALT_LEN = 16
    private const val NONCE_LEN = 12
    private const val GCM_TAG_LEN = 16
    private const val KDF_ROUNDS = 10_000
    private const val KEY_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz23456789-_"

    class InvalidKeyException(message: String, cause: Throwable? = null) : IOException(message, cause)
    class CorruptedFileException(message: String, cause: Throwable? = null) : IOException(message, cause)

    fun generateRandomKey(length: Int = 28): String {
        val rng = SecureRandom()
        val sb = StringBuilder(length)
        repeat(length) {
            sb.append(KEY_ALPHABET[rng.nextInt(KEY_ALPHABET.length)])
        }
        return sb.toString()
    }

    fun maskKey(raw: String): String {
        val clean = raw.trim()
        return when {
            clean.isEmpty() -> ""
            clean.length <= 6 -> "••••"
            else -> "${clean.take(3)}•••${clean.takeLast(3)}"
        }
    }

    private fun deriveKey(secret: String, salt: ByteArray): SecretKeySpec {
        val secretBytes = secret.trim().toByteArray(Charsets.UTF_8)
        val md = MessageDigest.getInstance("SHA-256")
        md.update(salt)
        md.update(secretBytes)
        var key = md.digest()
        for (i in 1 until KDF_ROUNDS) {
            md.reset()
            md.update(key)
            md.update(salt)
            md.update(secretBytes)
            key = md.digest()
        }
        return SecretKeySpec(key, "AES")
    }

    private fun deriveChunkIv(baseNonce: ByteArray, chunkIndex: Int, isFinal: Byte): ByteArray {
        val iv = baseNonce.copyOf(NONCE_LEN)
        iv[7] = (iv[7].toInt() xor (isFinal.toInt() and 0xFF)).toByte()
        iv[8] = (iv[8].toInt() xor ((chunkIndex ushr 24) and 0xFF)).toByte()
        iv[9] = (iv[9].toInt() xor ((chunkIndex ushr 16) and 0xFF)).toByte()
        iv[10] = (iv[10].toInt() xor ((chunkIndex ushr 8) and 0xFF)).toByte()
        iv[11] = (iv[11].toInt() xor (chunkIndex and 0xFF)).toByte()
        return iv
    }

    private fun buildAad(chunkIndex: Int, isFinal: Byte): ByteArray {
        val aad = ByteArray(13)
        System.arraycopy(MAGIC, 0, aad, 0, 8)
        aad[8] = ((chunkIndex ushr 24) and 0xFF).toByte()
        aad[9] = ((chunkIndex ushr 16) and 0xFF).toByte()
        aad[10] = ((chunkIndex ushr 8) and 0xFF).toByte()
        aad[11] = (chunkIndex and 0xFF).toByte()
        aad[12] = isFinal
        return aad
    }

    fun decryptFile(encFile: File, outFile: File, secretKey: String) {
        val cleanSecret = secretKey.trim()
        if (cleanSecret.isEmpty()) {
            throw InvalidKeyException("Не задан ключ расшифровки dev APK")
        }
        if (outFile.exists()) outFile.delete()

        try {
            DataInputStream(BufferedInputStream(FileInputStream(encFile), 65536)).use { dis ->
                val magic = ByteArray(MAGIC.size)
                dis.readFully(magic)
                if (!magic.contentEquals(MAGIC)) {
                    throw CorruptedFileException("Неверный формат зашифрованного APK")
                }

                val salt = ByteArray(SALT_LEN)
                val baseNonce = ByteArray(NONCE_LEN)
                dis.readFully(salt)
                dis.readFully(baseNonce)
                val chunkSize = dis.readInt()
                if (chunkSize < 1024 || chunkSize > 4 * 1024 * 1024) {
                    throw CorruptedFileException("Некорректный размер блока ($chunkSize)")
                }

                val keySpec = deriveKey(cleanSecret, salt)
                val maxCipherLen = chunkSize + GCM_TAG_LEN
                val cipherBuf = ByteArray(maxCipherLen)
                var chunkIndex = 0
                var sawFinal = false

                BufferedOutputStream(FileOutputStream(outFile), 65536).use { bos ->
                    while (true) {
                        val flagsInt = dis.read()
                        if (flagsInt < 0) {
                            throw CorruptedFileException("Зашифрованный APK обрезан до конца")
                        }
                        if (flagsInt != 0 && flagsInt != 1) {
                            throw CorruptedFileException("Повреждён заголовок блока #$chunkIndex")
                        }
                        val isFinal = flagsInt.toByte()
                        val cipherLen = dis.readInt()
                        if (cipherLen < GCM_TAG_LEN || cipherLen > maxCipherLen) {
                            throw CorruptedFileException("Некорректная длина блока #$chunkIndex ($cipherLen)")
                        }
                        dis.readFully(cipherBuf, 0, cipherLen)

                        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                        cipher.init(
                            Cipher.DECRYPT_MODE,
                            keySpec,
                            GCMParameterSpec(128, deriveChunkIv(baseNonce, chunkIndex, isFinal))
                        )
                        cipher.updateAAD(buildAad(chunkIndex, isFinal))

                        val plain = try {
                            cipher.doFinal(cipherBuf, 0, cipherLen)
                        } catch (e: AEADBadTagException) {
                            throw InvalidKeyException(
                                if (chunkIndex == 0) "Неверный ключ расшифровки dev APK"
                                else "Неверный ключ или повреждён зашифрованный APK",
                                e
                            )
                        } catch (e: BadPaddingException) {
                            throw InvalidKeyException("Неверный ключ расшифровки dev APK", e)
                        }

                        if (plain.isNotEmpty()) {
                            bos.write(plain)
                        }
                        chunkIndex++
                        if (flagsInt == 1) {
                            sawFinal = true
                            if (dis.read() != -1) {
                                throw CorruptedFileException("Лишние байты после конца зашифрованного APK")
                            }
                            break
                        }
                    }
                    bos.flush()
                }
                if (!sawFinal) {
                    throw CorruptedFileException("Не найден завершающий блок APK")
                }
            }

            if (!verifyApkHeader(outFile)) {
                throw CorruptedFileException("После расшифровки получился некорректный APK-архив")
            }
        } catch (e: EOFException) {
            outFile.delete()
            throw CorruptedFileException("Зашифрованный APK загружен не полностью", e)
        } catch (e: Exception) {
            outFile.delete()
            throw e
        }
    }

    private fun verifyApkHeader(file: File): Boolean {
        if (!file.isFile || file.length() < 4) return false
        return try {
            FileInputStream(file).use { fis ->
                val hdr = ByteArray(4)
                fis.read(hdr) == 4 &&
                    hdr[0] == 0x50.toByte() &&
                    hdr[1] == 0x4B.toByte() &&
                    hdr[2] == 0x03.toByte() &&
                    hdr[3] == 0x04.toByte()
            }
        } catch (_: Exception) {
            false
        }
    }
}
