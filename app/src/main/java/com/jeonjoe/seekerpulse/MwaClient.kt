package com.jeonjoe.seekerpulse

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.math.BigInteger
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.SecureRandom
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.concurrent.thread

/**
 * Mobile Wallet Adapter (MWA) client — a from-spec implementation of the
 * local association scenario, written for this app because the official
 * clientlib-ktx AAR pulls in AndroidX/coroutines and cannot be vendored into
 * this zero-dependency manual build.
 *
 * Implemented per the MWA 2.0 specification
 * (https://github.com/solana-mobile/mobile-wallet-adapter/blob/main/spec/spec.md):
 *  - association keypair (P-256), association token in
 *    solana-wallet:/v1/associate/local?association=…&port=…&v=1
 *  - WebSocket client to ws://127.0.0.1:<port>/solana-wallet requesting the
 *    com.solana.mobilewalletadapter.v1 (+ .base64) subprotocols
 *  - HELLO_REQ (Qd || P1363 ECDSA-SHA256 signature of Qd) / HELLO_RSP (Qw
 *    plus optional encrypted session properties)
 *  - ECDH P-256 + HKDF-SHA256 (salt = association public key, L = 16)
 *    deriving the AES-128-GCM session key
 *  - encrypted message wrapping: seq(4B BE) || IV(12B) || ciphertext+tag,
 *    sequence number as AAD, starting at 1 in each direction
 *  - JSON-RPC 2.0 authorize / sign_messages / deauthorize
 *
 * Read-only by design: this client never asks for private keys and never
 * sends transactions. It can connect (authorize) and sign a plain message.
 */

class MwaException(message: String) : Exception(message)

/** An installed wallet app that handles the MWA association intent. */
data class WalletApp(val packageName: String, val label: String)

data class MwaAccount(
    val addressBase64: String,
    val publicKey: ByteArray,
    val label: String?
) {
    val addressBase58: String get() = Base58.encode(publicKey)
    val shortAddress: String
        get() = addressBase58.let { if (it.length > 12) it.take(6) + "…" + it.takeLast(6) else it }
}

data class MwaAuthorization(
    val authToken: String,
    val accounts: List<MwaAccount>,
    val walletUriBase: String?
)

object Base58 {
    private const val ALPHABET = "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz"

    fun encode(input: ByteArray): String {
        if (input.isEmpty()) return ""
        var zeros = 0
        while (zeros < input.size && input[zeros].toInt() == 0) zeros++
        var num = BigInteger(1, input)
        val base = BigInteger.valueOf(58)
        val sb = StringBuilder()
        while (num > BigInteger.ZERO) {
            val divRem = num.divideAndRemainder(base)
            sb.append(ALPHABET[divRem[1].toInt()])
            num = divRem[0]
        }
        repeat(zeros) { sb.append('1') }
        return sb.reverse().toString()
    }
}

/** Minimal RFC 6455 WebSocket client sufficient for the MWA local transport. */
private class WsClient(private val port: Int) {
    private lateinit var socket: Socket
    private lateinit var input: BufferedInputStream
    private var base64Mode = false
    @Volatile var closed = false
        private set
    val messages = LinkedBlockingQueue<ByteArray>()

    fun connect(timeoutMs: Int) {
        socket = Socket()
        socket.connect(InetSocketAddress("127.0.0.1", port), timeoutMs)
        socket.tcpNoDelay = true
        input = BufferedInputStream(socket.getInputStream())
        val key = Base64.encodeToString(ByteArray(16).also { SecureRandom().nextBytes(it) }, Base64.NO_WRAP)
        val request = buildString {
            append("GET /solana-wallet HTTP/1.1\r\n")
            append("Host: localhost:$port\r\n")
            append("Upgrade: websocket\r\n")
            append("Connection: Upgrade\r\n")
            append("Sec-WebSocket-Key: $key\r\n")
            append("Sec-WebSocket-Version: 13\r\n")
            append(
                "Sec-WebSocket-Protocol: com.solana.mobilewalletadapter.v1, " +
                    "com.solana.mobilewalletadapter.v1.base64\r\n"
            )
            append("\r\n")
        }
        socket.getOutputStream().write(request.toByteArray(Charsets.US_ASCII))
        socket.getOutputStream().flush()

        val header = StringBuilder()
        val buf = ByteArray(1)
        while (!header.endsWith("\r\n\r\n")) {
            val n = input.read(buf)
            if (n < 0) throw IOException("Wallet closed during WebSocket handshake")
            header.append(buf[0].toInt().toChar())
            if (header.length > 16384) throw IOException("WebSocket handshake response too large")
        }
        val statusLine = header.lineSequence().firstOrNull() ?: ""
        if (!statusLine.contains("101")) {
            throw IOException("WebSocket upgrade refused: $statusLine")
        }
        base64Mode = header.contains("com.solana.mobilewalletadapter.v1.base64")
        thread(isDaemon = true, name = "mwa-ws-reader") { readLoop() }
    }

    @Synchronized
    fun send(payload: ByteArray) {
        if (closed) throw IOException("WebSocket is closed")
        if (base64Mode) {
            val text = Base64.encodeToString(payload, Base64.NO_WRAP)
            writeFrame(0x1, text.toByteArray(Charsets.US_ASCII))
        } else {
            writeFrame(0x2, payload)
        }
    }

    private fun writeFrame(opcode: Int, payload: ByteArray) {
        val out = ByteArrayOutputStream()
        out.write(0x80 or opcode)
        val maskKey = ByteArray(4).also { SecureRandom().nextBytes(it) }
        when {
            payload.size < 126 -> out.write(0x80 or payload.size)
            payload.size <= 0xFFFF -> {
                out.write(0x80 or 126)
                out.write(payload.size shr 8)
                out.write(payload.size and 0xFF)
            }
            else -> {
                out.write(0x80 or 127)
                val len = payload.size.toLong()
                for (i in 7 downTo 0) out.write(((len shr (8 * i)) and 0xFF).toInt())
            }
        }
        out.write(maskKey)
        for (i in payload.indices) {
            out.write(payload[i].toInt() xor maskKey[i % 4].toInt())
        }
        val os = socket.getOutputStream()
        os.write(out.toByteArray())
        os.flush()
    }

    private fun readFully(n: Int): ByteArray {
        val buf = ByteArray(n)
        var off = 0
        while (off < n) {
            val r = input.read(buf, off, n - off)
            if (r < 0) throw IOException("WebSocket stream ended")
            off += r
        }
        return buf
    }

    private fun readLoop() {
        var fragment = ByteArrayOutputStream()
        var fragmentOpcode = -1
        try {
            while (!closed) {
                val b0 = input.read()
                if (b0 < 0) break
                val b1 = input.read()
                if (b1 < 0) break
                val fin = (b0 and 0x80) != 0
                val opcode = b0 and 0x0F
                val masked = (b1 and 0x80) != 0
                var length = (b1 and 0x7F).toLong()
                if (length == 126L) {
                    val ext = readFully(2)
                    length = ((ext[0].toInt() and 0xFF) shl 8 or (ext[1].toInt() and 0xFF)).toLong()
                } else if (length == 127L) {
                    val ext = readFully(8)
                    length = ByteBuffer.wrap(ext).long
                }
                if (length > 4_000_000) throw IOException("WebSocket frame too large")
                val maskKey = if (masked) readFully(4) else null
                val payload = readFully(length.toInt())
                if (maskKey != null) {
                    for (i in payload.indices) {
                        payload[i] = (payload[i].toInt() xor maskKey[i % 4].toInt()).toByte()
                    }
                }
                when (opcode) {
                    0x8 -> { // close
                        try { writeFrame(0x8, ByteArray(0)) } catch (_: Exception) {}
                        break
                    }
                    0x9 -> synchronized(this) { writeFrame(0xA, payload) } // ping -> pong
                    0xA -> Unit // pong
                    0x0, 0x1, 0x2 -> {
                        if (opcode != 0) {
                            fragment = ByteArrayOutputStream()
                            fragmentOpcode = opcode
                        }
                        fragment.write(payload)
                        if (fin) {
                            val data = fragment.toByteArray()
                            fragment = ByteArrayOutputStream()
                            if (data.isNotEmpty()) { // empty = APP_PING, ignore
                                val decoded = if (fragmentOpcode == 0x1 || base64Mode) {
                                    try {
                                        Base64.decode(String(data, Charsets.US_ASCII), Base64.DEFAULT)
                                    } catch (_: Exception) {
                                        data
                                    }
                                } else data
                                messages.put(decoded)
                            }
                            fragmentOpcode = -1
                        }
                    }
                }
            }
        } catch (_: Exception) {
            // Reader ends; pollers observe `closed`.
        } finally {
            closed = true
        }
    }

    fun close() {
        closed = true
        try { socket.close() } catch (_: Exception) {}
    }
}

class MwaSession private constructor(
    private val ws: WsClient,
    private val sessionKey: SecretKeySpec,
    startSeqRx: Int
) {
    private var seqTx = 0
    private var seqRx = startSeqRx
    private var nextId = 1
    @Volatile var authorization: MwaAuthorization? = null
        private set

    val isOpen: Boolean get() = !ws.closed

    companion object {
        private const val IDENTITY_NAME = "SeekerPulse"
        private const val IDENTITY_URI = "https://github.com/AdriLuas/seekerpulse"
        // Per MWA spec, identity.icon is a path relative to identity.uri.
        private const val IDENTITY_ICON = "favicon.ico"

        /** True if any installed app handles the solana-wallet: association URI. */
        fun isWalletAvailable(context: Context): Boolean =
            findWalletApps(context).isNotEmpty()

        // Well-known Solana wallet packages, checked in addition to the
        // intent query in case a wallet registers its handler in a way the
        // generic query misses. A package only counts if it actually
        // resolves the association intent when targeted directly.
        private val KNOWN_WALLET_PACKAGES = listOf(
            "app.phantom",                 // Phantom
            "com.solflare.mobile",         // Solflare
            "app.backpack",                // Backpack
            "com.backpack.app",            // Backpack (alt id)
            "com.luma.wallet",             // Glow
            "finance.ultimate.wallet",     // Ultimate
            "com.solanamobile.wallet",     // Seeker wallet
            "com.solanamobile.seedvault"   // Seeker Seed Vault
        )

        /**
         * All installed wallet apps that can handle an MWA local
         * association, for the wallet chooser. Deduped by package, this
         * app and the system resolver excluded, sorted by label.
         */
        fun findWalletApps(context: Context): List<WalletApp> {
            val pm = context.packageManager
            val base = Intent(
                Intent.ACTION_VIEW, Uri.parse("solana-wallet:/v1/associate/local")
            ).addCategory(Intent.CATEGORY_BROWSABLE)
            val found = LinkedHashMap<String, String>()

            @Suppress("DEPRECATION")
            val resolved = try {
                pm.queryIntentActivities(base, PackageManager.MATCH_ALL)
            } catch (_: Exception) {
                emptyList()
            }
            for (info in resolved) {
                val pkg = info.activityInfo?.packageName ?: continue
                if (pkg == context.packageName || pkg == "android") continue
                val label = try {
                    info.loadLabel(pm).toString()
                } catch (_: Exception) {
                    pkg
                }
                if (label.isNotBlank()) found.putIfAbsent(pkg, label)
            }

            for (pkg in KNOWN_WALLET_PACKAGES) {
                if (found.containsKey(pkg) || pkg == context.packageName) continue
                try {
                    val targeted = Intent(base).setPackage(pkg)
                    @Suppress("DEPRECATION")
                    if (pm.resolveActivity(targeted, PackageManager.MATCH_ALL) != null) {
                        val label = pm.getApplicationLabel(
                            pm.getApplicationInfo(pkg, 0)
                        ).toString()
                        found[pkg] = label.ifBlank { pkg }
                    }
                } catch (_: Exception) {
                    // Not installed / not visible — skip.
                }
            }

            return found.entries
                .map { WalletApp(it.key, it.value) }
                .sortedBy { it.label.lowercase() }
        }

        /**
         * Runs one local association + session establishment + authorize.
         * [launchIntent] is invoked on the calling thread with the association
         * intent; the caller must start it (startActivityForResult) so the
         * wallet app comes to the foreground and starts its WebSocket server.
         * Blocking: call from a background thread.
         */
        fun connect(
            launchIntent: (Intent) -> Unit,
            authToken: String? = null,
            targetPackage: String? = null
        ): MwaSession {
            val associationKey = generateP256KeyPair()
            val associationPub = encodeP256PublicKey(associationKey.public as ECPublicKey)
            val token = Base64.encodeToString(
                associationPub, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP
            )
            val port = 49152 + SecureRandom().nextInt(65535 - 49152)
            val uri = Uri.Builder()
                .scheme("solana-wallet")
                .appendEncodedPath("v1/associate/local")
                .appendQueryParameter("association", token)
                .appendQueryParameter("port", port.toString())
                .appendQueryParameter("v", "1")
                .build()
            val intent = Intent(Intent.ACTION_VIEW, uri)
                .addCategory(Intent.CATEGORY_BROWSABLE)
            // Target the wallet the user picked in the chooser so Android
            // does not silently route to a default wallet.
            if (!targetPackage.isNullOrBlank()) intent.setPackage(targetPackage)
            launchIntent(intent)

            // The wallet starts a WebSocket server on `port`; retry until it listens.
            val ws = WsClient(port)
            val deadline = System.currentTimeMillis() + 30_000
            var lastError: Exception? = null
            while (true) {
                try {
                    ws.connect(2_000)
                    break
                } catch (e: Exception) {
                    lastError = e
                    if (System.currentTimeMillis() > deadline) {
                        throw MwaException(
                            "Wallet did not start a Mobile Wallet Adapter session " +
                                "(${lastError?.message ?: "timeout"}). " +
                                "Is a compatible wallet (Phantom, Solflare, Seeker wallet) installed?"
                        )
                    }
                    Thread.sleep(300)
                }
            }

            try {
                // HELLO_REQ: Qd || Sa
                val sessionKeyPair = generateP256KeyPair()
                val qd = encodeP256PublicKey(sessionKeyPair.public as ECPublicKey)
                val signature = Signature.getInstance("SHA256withECDSA").apply {
                    initSign(associationKey.private)
                    update(qd)
                }.sign()
                ws.send(qd + derToP1363(signature))

                // HELLO_RSP: Qw [|| encrypted session properties]
                val helloRsp = ws.messages.poll(15, TimeUnit.SECONDS)
                    ?: throw MwaException("Wallet did not answer HELLO_REQ (timeout).")
                if (helloRsp.size < 65) throw MwaException("Malformed HELLO_RSP from wallet.")
                val qw = helloRsp.copyOfRange(0, 65)
                val walletPub = decodeP256PublicKey(qw)

                val agreement = KeyAgreement.getInstance("ECDH")
                agreement.init(sessionKeyPair.private)
                agreement.doPhase(walletPub, true)
                var secret = agreement.generateSecret()
                if (secret.size > 32) secret = secret.copyOfRange(secret.size - 32, secret.size)
                if (secret.size < 32) secret = ByteArray(32 - secret.size) + secret
                val aesKey = SecretKeySpec(hkdfSha256L16(secret, associationPub), "AES")

                val session = MwaSession(ws, aesKey, 0)
                if (helloRsp.size > 65) {
                    // Encrypted session properties; consumes wallet seq #1.
                    session.decrypt(helloRsp.copyOfRange(65, helloRsp.size))
                }
                session.authorize(authToken)
                return session
            } catch (e: Exception) {
                ws.close()
                if (e is MwaException) throw e
                throw MwaException("Wallet connection failed: ${e.message}")
            }
        }

        private fun generateP256KeyPair(): KeyPair {
            val params = AlgorithmParameters.getInstance("EC").apply {
                init(ECGenParameterSpec("secp256r1"))
            }
            val spec = params.getParameterSpec(ECParameterSpec::class.java)
            return KeyPairGenerator.getInstance("EC").apply { initialize(spec) }.generateKeyPair()
        }

        private fun encodeP256PublicKey(key: ECPublicKey): ByteArray {
            val x = key.w.affineX.toByteArray()
            val y = key.w.affineY.toByteArray()
            val out = ByteArray(65)
            out[0] = 0x04
            System.arraycopy(x, maxOf(0, x.size - 32), out, 1 + maxOf(0, 32 - x.size), minOf(32, x.size))
            System.arraycopy(y, maxOf(0, y.size - 32), out, 33 + maxOf(0, 32 - y.size), minOf(32, y.size))
            return out
        }

        private fun decodeP256PublicKey(encoded: ByteArray): ECPublicKey {
            require(encoded.size >= 65 && encoded[0].toInt() == 0x04) { "Invalid EC public key" }
            val x = BigInteger(1, encoded.copyOfRange(1, 33))
            val y = BigInteger(1, encoded.copyOfRange(33, 65))
            val params = AlgorithmParameters.getInstance("EC").apply {
                init(ECGenParameterSpec("secp256r1"))
            }
            val spec = params.getParameterSpec(ECParameterSpec::class.java)
            return KeyFactory.getInstance("EC")
                .generatePublic(ECPublicKeySpec(ECPoint(x, y), spec)) as ECPublicKey
        }

        /** DER ECDSA signature -> P1363 (r || s, 32 bytes each). */
        private fun derToP1363(der: ByteArray): ByteArray {
            var offset = 0
            require(der[offset++].toInt() == 0x30) { "Invalid DER signature" }
            var len = der[offset++].toInt() and 0xFF
            if (len and 0x80 != 0) offset += len and 0x7F
            fun readInt(): ByteArray {
                require(der[offset++].toInt() == 0x02) { "Invalid DER integer" }
                val l = der[offset++].toInt() and 0xFF
                val bytes = der.copyOfRange(offset, offset + l)
                offset += l
                val out = ByteArray(32)
                System.arraycopy(
                    bytes, maxOf(0, bytes.size - 32), out,
                    maxOf(0, 32 - bytes.size), minOf(32, bytes.size)
                )
                return out
            }
            return readInt() + readInt()
        }

        /** HKDF-SHA256 with empty info, L=16 — exactly as the official clientlib. */
        private fun hkdfSha256L16(ikm: ByteArray, salt: ByteArray): ByteArray {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(salt, "HmacSHA256"))
            val prk = mac.doFinal(ikm)
            mac.init(SecretKeySpec(prk, "HmacSHA256"))
            return mac.doFinal(byteArrayOf(0x01)).copyOf(16)
        }
    }

    // ---------- encrypted JSON-RPC ----------

    @Synchronized
    private fun encrypt(plaintext: ByteArray): ByteArray {
        val seq = ++seqTx
        val seqBytes = ByteBuffer.allocate(4).putInt(seq).array()
        val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, sessionKey, GCMParameterSpec(128, iv))
        cipher.updateAAD(seqBytes)
        return seqBytes + iv + cipher.doFinal(plaintext)
    }

    @Synchronized
    private fun decrypt(payload: ByteArray): ByteArray {
        if (payload.size < 4 + 12 + 16) throw MwaException("Encrypted wallet message too short.")
        val seq = ByteBuffer.wrap(payload, 0, 4).int
        if (seq != seqRx + 1) {
            throw MwaException("Wallet message sequence error (got $seq, expected ${seqRx + 1}).")
        }
        seqRx = seq
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.DECRYPT_MODE, sessionKey,
            GCMParameterSpec(128, payload, 4, 12)
        )
        cipher.updateAAD(payload, 0, 4)
        return cipher.doFinal(payload, 16, payload.size - 16)
    }

    /** Blocking JSON-RPC call. Call from a background thread. */
    fun rpc(method: String, params: JSONObject, timeoutMs: Long = 120_000): JSONObject {
        val id = nextId++
        val request = JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", id)
            .put("method", method)
            .put("params", params)
        ws.send(encrypt(request.toString().toByteArray(Charsets.UTF_8)))
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            val remaining = deadline - System.currentTimeMillis()
            if (remaining <= 0) throw MwaException("Wallet did not respond to $method (timeout).")
            val raw = ws.messages.poll(minOf(remaining, 1000), TimeUnit.MILLISECONDS)
            if (raw == null) {
                if (ws.closed) throw MwaException("Wallet closed the session during $method.")
                continue
            }
            val response = JSONObject(String(decrypt(raw), Charsets.UTF_8))
            if (response.optInt("id", -1) != id) continue
            response.optJSONObject("error")?.let { error ->
                val code = error.optInt("code", 0)
                val message = error.optString("message", "Wallet error")
                throw MwaException(walletErrorText(code, message))
            }
            return response.optJSONObject("result") ?: JSONObject()
        }
    }

    private fun walletErrorText(code: Int, message: String): String = when (code) {
        -1 -> "Authorization failed or was declined in the wallet."
        -3 -> "The wallet declined to sign."
        -6 -> "The wallet cannot sign that many payloads at once."
        -7 -> "The wallet does not support the Solana mainnet chain."
        else -> "Wallet error $code: $message"
    }

    private fun authorize(authToken: String?) {
        val identity = JSONObject()
            .put("uri", IDENTITY_URI)
            .put("icon", IDENTITY_ICON)
            .put("name", IDENTITY_NAME)
        val params = JSONObject()
            .put("identity", identity)
            .put("chain", "solana:mainnet")
            .put("cluster", "mainnet-beta")
            .put("features", JSONArray().put("solana:signMessages"))
        if (!authToken.isNullOrBlank()) params.put("auth_token", authToken)
        val result = rpc("authorize", params)
        val accountsJson = result.optJSONArray("accounts")
            ?: throw MwaException("Wallet returned no accounts.")
        val accounts = ArrayList<MwaAccount>()
        for (i in 0 until accountsJson.length()) {
            val account = accountsJson.optJSONObject(i) ?: continue
            val addressB64 = account.optString("address")
            if (addressB64.isEmpty()) continue
            accounts.add(
                MwaAccount(
                    addressBase64 = addressB64,
                    publicKey = Base64.decode(addressB64, Base64.DEFAULT),
                    label = account.optString("label").ifEmpty { null }
                )
            )
        }
        if (accounts.isEmpty()) throw MwaException("Wallet returned no usable accounts.")
        authorization = MwaAuthorization(
            authToken = result.optString("auth_token"),
            accounts = accounts,
            walletUriBase = result.optString("wallet_uri_base").ifEmpty { null }
        )
    }

    /**
     * Signs a plain-text message with the first authorized account.
     * Returns the signed payload (message || 64-byte Ed25519 signature).
     * Blocking: call from a background thread. Never sends a transaction.
     */
    fun signMessage(message: String): ByteArray {
        val auth = authorization ?: throw MwaException("Wallet is not connected.")
        val account = auth.accounts.first()
        val params = JSONObject()
            .put("addresses", JSONArray().put(account.addressBase64))
            .put(
                "payloads",
                JSONArray().put(
                    Base64.encodeToString(message.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
                )
            )
        val result = rpc("sign_messages", params)
        val signed = result.optJSONArray("signed_payloads")
            ?: throw MwaException("Wallet returned no signed payload.")
        if (signed.length() == 0) throw MwaException("Wallet returned no signed payload.")
        return Base64.decode(signed.optString(0), Base64.DEFAULT)
    }

    fun disconnect(deauthorize: Boolean = false) {
        try {
            val token = authorization?.authToken
            if (deauthorize && !token.isNullOrBlank() && isOpen) {
                rpc("deauthorize", JSONObject().put("auth_token", token), 10_000)
            }
        } catch (_: Exception) {
            // Best effort; closing the socket ends the session anyway.
        } finally {
            authorization = null
            ws.close()
        }
    }
}
