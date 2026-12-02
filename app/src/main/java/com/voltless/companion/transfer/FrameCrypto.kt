package com.voltless.companion.transfer

import com.voltless.companion.protocol.Wire
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Wire-compatible with src/transfer.rs:
 *   frame  = u32 big-endian ciphertext length || ChaCha20-Poly1305(ciphertext||tag), no AAD
 *   nonce  = 8-byte little-endian counter || 3 zero bytes || 1 direction byte
 *   dir 1  = uploader (file chunks, empty frame = EOF), dir 0 = downloader (single hex SHA-256 ack)
 * Counters are independent per direction and start at 0.
 */
const val DIR_DOWNLOADER = 0
const val DIR_UPLOADER = 1

class FrameCipher(key: ByteArray) {
    private val keySpec = SecretKeySpec(key, "ChaCha20")
    private val cipher = Cipher.getInstance("ChaCha20/Poly1305/NoPadding")

    private fun nonce(counter: Long, dir: Int): ByteArray {
        val n = ByteArray(12)
        for (i in 0 until 8) n[i] = ((counter ushr (8 * i)) and 0xff).toByte()
        n[11] = dir.toByte()
        return n
    }

    fun seal(counter: Long, dir: Int, plain: ByteArray, len: Int): ByteArray {
        cipher.init(Cipher.ENCRYPT_MODE, keySpec, IvParameterSpec(nonce(counter, dir)))
        return cipher.doFinal(plain, 0, len)
    }

    /** Throws AEADBadTagException (an IOException-compatible GeneralSecurityException) on a bad tag. */
    fun open(counter: Long, dir: Int, ct: ByteArray, len: Int): ByteArray {
        cipher.init(Cipher.DECRYPT_MODE, keySpec, IvParameterSpec(nonce(counter, dir)))
        return cipher.doFinal(ct, 0, len)
    }
}

class FrameWriter(private val out: OutputStream, private val c: FrameCipher, private val dir: Int) {
    private var counter = 0L

    fun write(buf: ByteArray, len: Int) {
        val ct = c.seal(counter++, dir, buf, len)
        val frame = ByteArray(4 + ct.size)
        frame[0] = (ct.size ushr 24).toByte(); frame[1] = (ct.size ushr 16).toByte()
        frame[2] = (ct.size ushr 8).toByte(); frame[3] = ct.size.toByte()
        System.arraycopy(ct, 0, frame, 4, ct.size)
        out.write(frame)
        out.flush()
    }
}

class FrameReader(inp: InputStream, private val c: FrameCipher, private val dir: Int) {
    private val din = DataInputStream(inp)
    private var counter = 0L
    private val ctBuf = ByteArray(Wire.CHUNK + Wire.TAG_LEN)

    fun read(): ByteArray {
        val len = din.readInt() // big-endian
        if (len < Wire.TAG_LEN || len > Wire.CHUNK + Wire.TAG_LEN) throw IOException("invalid encrypted frame length: $len")
        din.readFully(ctBuf, 0, len)
        return try {
            c.open(counter++, dir, ctBuf, len)
        } catch (e: java.security.GeneralSecurityException) {
            throw IOException("authentication failed (wrong key or tampered data)")
        }
    }
}
