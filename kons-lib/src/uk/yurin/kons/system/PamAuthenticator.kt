// SPDX-License-Identifier: GPL-3.0-or-later
package uk.yurin.kons.system

import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout.ADDRESS
import java.lang.foreign.ValueLayout.JAVA_BYTE
import java.lang.foreign.ValueLayout.JAVA_INT
import java.lang.foreign.ValueLayout.JAVA_LONG
import java.lang.invoke.MethodHandles
import java.lang.invoke.MethodType
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory

/** Outcome of authenticating a session unlock attempt. */
sealed interface AuthResult {
    data object Success : AuthResult
    data class Failure(val message: String) : AuthResult
}

/** Injectable authentication backend for the built-in lock screen. */
fun interface SessionAuthenticator {
    suspend fun authenticate(username: String, password: CharArray): AuthResult
}

/**
 * Direct JDK FFM PAM authenticator backed by `libpam.so.0`.
 *
 * Uses libc `calloc`/`malloc` for `pam_response` allocations because PAM itself
 * calls C `free()` on the response array and each response string.
 */
class PamAuthenticator(
    private val serviceCandidates: List<String> = listOf("kons", "login", "system-auth"),
) : SessionAuthenticator {
    private val logger = LoggerFactory.getLogger(PamAuthenticator::class.java)

    override suspend fun authenticate(username: String, password: CharArray): AuthResult =
        withContext(Dispatchers.IO) {
            try {
                val bindings = PamBindings.load()
                    ?: return@withContext AuthResult.Failure("Authentication service unavailable")
                val service = resolveServiceName()
                authenticateWithPam(bindings, service, username, password)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                logger.warn("PAM authentication failed unexpectedly: {}", error.message)
                AuthResult.Failure("Authentication failed")
            } finally {
                password.fill('\u0000')
            }
        }

    private fun resolveServiceName(): String =
        serviceCandidates.firstOrNull { Files.isRegularFile(Path.of("/etc/pam.d", it)) }
            ?: serviceCandidates.lastOrNull()
            ?: "login"

    private fun authenticateWithPam(
        bindings: PamBindings,
        service: String,
        username: String,
        password: CharArray,
    ): AuthResult {
        val passwordBytes = String(password).toByteArray(Charsets.UTF_8)
        var pamErrorMessage: String? = null
        try {
            Arena.ofConfined().use { arena ->
                val convHandler = PamConvCallback { numMsg, msgPtrPtr, respPtrPtr, _ ->
                    if (numMsg <= 0 || msgPtrPtr.address() == 0L || respPtrPtr.address() == 0L) {
                        return@PamConvCallback PAM_CONV_ERR
                    }
                    // struct pam_response { char *resp; int resp_retcode; } -> 16 bytes on x86_64
                    val respArray = bindings.calloc(numMsg.toLong(), PAM_RESPONSE_SIZE)
                    if (respArray.address() == 0L) return@PamConvCallback PAM_CONV_ERR
                    val respSeg = respArray.reinterpret(numMsg.toLong() * PAM_RESPONSE_SIZE)
                    val msgPtrs = msgPtrPtr.reinterpret(numMsg.toLong() * ADDRESS.byteSize())
                    for (i in 0 until numMsg) {
                        val msgAddr = msgPtrs.getAtIndex(ADDRESS, i.toLong())
                        if (msgAddr.address() == 0L) continue
                        val msgSeg = msgAddr.reinterpret(PAM_MESSAGE_SIZE)
                        val style = msgSeg.get(JAVA_INT, 0L)
                        val textPtr = msgSeg.get(ADDRESS, 8L)
                        val text = if (textPtr.address() != 0L) {
                            textPtr.reinterpret(Long.MAX_VALUE).getString(0L, Charsets.UTF_8)
                        } else {
                            null
                        }
                        when (style) {
                            PAM_PROMPT_ECHO_OFF -> {
                                val buf = bindings.malloc(passwordBytes.size.toLong() + 1L)
                                if (buf.address() == 0L) return@PamConvCallback PAM_CONV_ERR
                                val bufSeg = buf.reinterpret(passwordBytes.size.toLong() + 1L)
                                MemorySegment.copy(passwordBytes, 0, bufSeg, JAVA_BYTE, 0L, passwordBytes.size)
                                bufSeg.set(JAVA_BYTE, passwordBytes.size.toLong(), 0)
                                respSeg.set(ADDRESS, i.toLong() * PAM_RESPONSE_SIZE, buf)
                                respSeg.set(JAVA_INT, i.toLong() * PAM_RESPONSE_SIZE + 8L, 0)
                            }
                            PAM_PROMPT_ECHO_ON -> {
                                val userBytes = username.toByteArray(Charsets.UTF_8)
                                val buf = bindings.malloc(userBytes.size.toLong() + 1L)
                                if (buf.address() == 0L) return@PamConvCallback PAM_CONV_ERR
                                val bufSeg = buf.reinterpret(userBytes.size.toLong() + 1L)
                                MemorySegment.copy(userBytes, 0, bufSeg, JAVA_BYTE, 0L, userBytes.size)
                                bufSeg.set(JAVA_BYTE, userBytes.size.toLong(), 0)
                                respSeg.set(ADDRESS, i.toLong() * PAM_RESPONSE_SIZE, buf)
                                respSeg.set(JAVA_INT, i.toLong() * PAM_RESPONSE_SIZE + 8L, 0)
                            }
                            PAM_ERROR_MSG -> {
                                if (!text.isNullOrBlank()) pamErrorMessage = text
                            }
                            else -> Unit
                        }
                    }
                    respPtrPtr.reinterpret(ADDRESS.byteSize()).set(ADDRESS, 0L, respArray)
                    PAM_SUCCESS
                }

                val convStub = Linker.nativeLinker().upcallStub(
                    PAM_CONV_HANDLE.bindTo(convHandler),
                    PAM_CONV_DESCRIPTOR,
                    arena,
                )
                // struct pam_conv { conv*, appdata_ptr* } -> 16 bytes
                val convStruct = arena.allocate(16L, 8L)
                convStruct.set(ADDRESS, 0L, convStub)
                convStruct.set(ADDRESS, 8L, MemorySegment.NULL)

                val pamHandleOut = arena.allocate(ADDRESS)
                val serviceStr = arena.allocateFrom(service, Charsets.UTF_8)
                val userStr = arena.allocateFrom(username, Charsets.UTF_8)

                var status = bindings.pamStart(serviceStr, userStr, convStruct, pamHandleOut)
                val pamHandle = pamHandleOut.get(ADDRESS, 0L)
                if (status != PAM_SUCCESS || pamHandle.address() == 0L) {
                    if (pamHandle.address() != 0L) bindings.pamEnd(pamHandle, status)
                    return AuthResult.Failure("Authentication service unavailable")
                }

                try {
                    status = bindings.pamAuthenticate(pamHandle, PAM_SILENT)
                    if (status == PAM_SUCCESS) {
                        val acctStatus = bindings.pamAcctMgmt(pamHandle, PAM_SILENT)
                        if (acctStatus != PAM_SUCCESS) {
                            status = acctStatus
                        }
                    }
                    return if (status == PAM_SUCCESS) {
                        AuthResult.Success
                    } else {
                        val detail = pamErrorMessage ?: "Incorrect password"
                        AuthResult.Failure(detail)
                    }
                } finally {
                    bindings.pamEnd(pamHandle, status)
                }
            }
        } finally {
            passwordBytes.fill(0)
        }
    }

    private fun interface PamConvCallback {
        fun invoke(
            numMsg: Int,
            msg: MemorySegment,
            resp: MemorySegment,
            appdata: MemorySegment,
        ): Int
    }

    private class PamBindings(
        private val pamStartHandle: java.lang.invoke.MethodHandle,
        private val pamAuthenticateHandle: java.lang.invoke.MethodHandle,
        private val pamAcctMgmtHandle: java.lang.invoke.MethodHandle,
        private val pamEndHandle: java.lang.invoke.MethodHandle,
        private val callocHandle: java.lang.invoke.MethodHandle,
        private val mallocHandle: java.lang.invoke.MethodHandle,
    ) {
        fun pamStart(
            service: MemorySegment,
            user: MemorySegment,
            conv: MemorySegment,
            handleOut: MemorySegment,
        ): Int = (pamStartHandle.invokeExact(service, user, conv, handleOut) as Int)

        fun pamAuthenticate(handle: MemorySegment, flags: Int): Int =
            (pamAuthenticateHandle.invokeExact(handle, flags) as Int)

        fun pamAcctMgmt(handle: MemorySegment, flags: Int): Int =
            (pamAcctMgmtHandle.invokeExact(handle, flags) as Int)

        fun pamEnd(handle: MemorySegment, status: Int): Int =
            (pamEndHandle.invokeExact(handle, status) as Int)

        fun calloc(nmemb: Long, size: Long): MemorySegment =
            (callocHandle.invokeExact(nmemb, size) as MemorySegment)

        fun malloc(size: Long): MemorySegment =
            (mallocHandle.invokeExact(size) as MemorySegment)

        companion object {
            @Volatile
            private var cached: PamBindings? = null
            @Volatile
            private var loadAttempted = false

            fun load(): PamBindings? {
                if (loadAttempted) return cached
                synchronized(this) {
                    if (loadAttempted) return cached
                    loadAttempted = true
                    cached = runCatching {
                        val linker = Linker.nativeLinker()
                        val pamLookup = SymbolLookup.libraryLookup("libpam.so.0", Arena.global())
                        val libcLookup = linker.defaultLookup()
                        PamBindings(
                            pamStartHandle = linker.downcallHandle(
                                pamLookup.find("pam_start").orElseThrow(),
                                FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, ADDRESS, ADDRESS),
                            ),
                            pamAuthenticateHandle = linker.downcallHandle(
                                pamLookup.find("pam_authenticate").orElseThrow(),
                                FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT),
                            ),
                            pamAcctMgmtHandle = linker.downcallHandle(
                                pamLookup.find("pam_acct_mgmt").orElseThrow(),
                                FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT),
                            ),
                            pamEndHandle = linker.downcallHandle(
                                pamLookup.find("pam_end").orElseThrow(),
                                FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT),
                            ),
                            callocHandle = linker.downcallHandle(
                                libcLookup.find("calloc").orElseThrow(),
                                FunctionDescriptor.of(ADDRESS, JAVA_LONG, JAVA_LONG),
                            ),
                            mallocHandle = linker.downcallHandle(
                                libcLookup.find("malloc").orElseThrow(),
                                FunctionDescriptor.of(ADDRESS, JAVA_LONG),
                            ),
                        )
                    }.getOrNull()
                    return cached
                }
            }
        }
    }

    private companion object {
        const val PAM_SUCCESS = 0
        const val PAM_CONV_ERR = 19
        const val PAM_SILENT = 0x8000
        const val PAM_PROMPT_ECHO_OFF = 1
        const val PAM_PROMPT_ECHO_ON = 2
        const val PAM_ERROR_MSG = 3
        const val PAM_MESSAGE_SIZE = 16L
        const val PAM_RESPONSE_SIZE = 16L

        val PAM_CONV_DESCRIPTOR: FunctionDescriptor =
            FunctionDescriptor.of(JAVA_INT, JAVA_INT, ADDRESS, ADDRESS, ADDRESS)

        val PAM_CONV_HANDLE: java.lang.invoke.MethodHandle = MethodHandles.lookup().findVirtual(
            PamConvCallback::class.java,
            "invoke",
            MethodType.methodType(
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                MemorySegment::class.java,
                MemorySegment::class.java,
                MemorySegment::class.java,
            ),
        )
    }
}
