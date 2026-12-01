package com.cdvirtual.app.feature.youtube

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/**
 * Segmentação HTTP Range para arquivos grandes.
 * Cada segmento é persistido em arquivo próprio, permitindo retomada mesmo
 * quando a conexão cai depois de vários segmentos concluídos.
 */
internal class VideoCacheSegmentedTransfer(
    private val client: OkHttpClient,
    private val workers: Int = DEFAULT_WORKERS,
    private val segmentBytes: Long = DEFAULT_SEGMENT_BYTES
) {
    private val semaphore = Semaphore(workers)

    init {
        require(workers in 1..16)
        require(segmentBytes >= 1L * 1024L * 1024L)
    }

    suspend fun download(
        url: String,
        headers: Map<String, String>,
        expectedMimeType: String,
        destination: File,
        expectedBytes: Long,
        onProgress: (Long) -> Unit
    ): Boolean {
        if (expectedBytes < segmentBytes * 2) return false
        val total = probe(url, headers, expectedMimeType) ?: return false
        if (total != expectedBytes) throw IOException("O tamanho confirmado por HTTP Range diverge do informado pelo provedor.")

        val directory = File(destination.parentFile, destination.name + ".segments")
        if (destination.exists() && destination.length() > 0L) {
            if (!directory.exists()) return false
            if (!destination.delete()) throw IOException("Não foi possível reiniciar a montagem segmentada.")
        }
        if (!directory.exists() && !directory.mkdirs()) throw IOException("Não foi possível criar a pasta de segmentos.")
        val count = ((total + segmentBytes - 1L) / segmentBytes).toInt()
        val completedBytes = java.util.concurrent.atomic.AtomicLong(
            (0 until count).sumOf { index ->
                val expected = segmentLength(index, count, total)
                File(directory, segmentName(index)).takeIf { it.isFile && it.length() == expected }?.length() ?: 0L
            }
        )
        onProgress(completedBytes.get())
        coroutineScope {
            (0 until count).map { index ->
                async(Dispatchers.IO) {
                    val start = index * segmentBytes
                    val end = minOf(total - 1L, start + segmentBytes - 1L)
                    val expectedLength = end - start + 1L
                    val target = File(directory, segmentName(index))
                    if (target.isFile && target.length() == expectedLength) return@async

                    semaphore.withPermit {
                        var lastFailure: Exception? = null
                        var succeeded = false
                        for (attempt in 0 until MAX_ATTEMPTS) {
                            val temp = File(directory, segmentName(index) + ".tmp")
                            try {
                                temp.delete()
                                val request = Request.Builder().url(url).apply {
                                    headers.forEach { (name, value) -> header(name, value) }
                                    header("Range", "bytes=$start-$end")
                                }.get().build()
                                client.newCall(request).execute().use { response ->
                                    if (response.code != 206) throw IOException("A fonte deixou de aceitar intervalos HTTP (HTTP ${response.code}).")
                                    if (!response.request.url.isHttps) throw IOException("A fonte redirecionou para uma conexão insegura.")
                                    val responseMime = response.header("Content-Type")
                                        ?.substringBefore(';')?.trim()?.lowercase(java.util.Locale.ROOT)
                                    val requestedMime = expectedMimeType.substringBefore(';').trim().lowercase(java.util.Locale.ROOT)
                                    if (responseMime != null && responseMime != requestedMime && responseMime != "application/octet-stream") {
                                        throw IOException("O tipo MIME do segmento não corresponde à faixa solicitada.")
                                    }
                                    val range = parseVideoCacheContentRange(response.header("Content-Range"))
                                        ?: throw IOException("Content-Range inválido no segmento $index.")
                                    if (range.start != start || range.endInclusive != end || range.totalBytes != total) {
                                        throw IOException("A fonte retornou um intervalo diferente do solicitado no segmento $index.")
                                    }
                                    val body = response.body ?: throw IOException("Segmento sem corpo HTTP.")
                                    FileOutputStream(temp, false).use { output ->
                                        val input = body.byteStream()
                                        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                                        var received = 0L
                                        while (true) {
                                            val read = input.read(buffer)
                                            if (read < 0) break
                                            received += read
                                            if (received > expectedLength) throw IOException("Segmento excedeu o tamanho solicitado.")
                                            output.write(buffer, 0, read)
                                        }
                                        output.flush()
                                        output.fd.sync()
                                        if (received != expectedLength) throw IOException("Segmento incompleto: $received/$expectedLength.")
                                    }
                                }
                                if (target.exists() && !target.delete()) throw IOException("Não foi possível substituir segmento parcial.")
                                if (!temp.renameTo(target)) throw IOException("Não foi possível confirmar segmento concluído.")
                                onProgress(completedBytes.addAndGet(expectedLength))
                                succeeded = true
                                lastFailure = null
                                break
                            } catch (cancelled: CancellationException) {
                                temp.delete()
                                throw cancelled
                            } catch (failure: Exception) {
                                temp.delete()
                                lastFailure = failure
                                if (attempt + 1 < MAX_ATTEMPTS) kotlinx.coroutines.delay(500L * (1L shl attempt).coerceAtMost(8L))
                            }
                        }
                        if (!succeeded) throw lastFailure ?: IOException("Falha desconhecida no segmento $index.")
                    }
                }
            }.awaitAll()
        }

        withContext(Dispatchers.IO) {
            FileOutputStream(destination, false).use { output ->
                val buffer = ByteArray(256 * 1024)
                for (index in 0 until count) {
                    val segment = File(directory, segmentName(index))
                    val expected = segmentLength(index, count, total)
                    if (!segment.isFile || segment.length() != expected) {
                        throw IOException("O segmento $index não está íntegro; os demais foram preservados.")
                    }
                    segment.inputStream().use { input ->
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            output.write(buffer, 0, read)
                        }
                    }
                }
                output.flush()
                output.fd.sync()
            }
            if (destination.length() != total) throw IOException("A montagem dos segmentos gerou tamanho incorreto.")
            directory.listFiles()?.forEach { it.delete() }
            directory.delete()
        }
        return true
    }

    private suspend fun probe(url: String, headers: Map<String, String>, expectedMimeType: String): Long? = withContext(Dispatchers.IO) {
        val request = Request.Builder().url(url).apply {
            headers.forEach { (name, value) -> header(name, value) }
            header("Range", "bytes=0-0")
        }.get().build()
        client.newCall(request).execute().use { response ->
            if (response.code == 200) return@withContext null
            if (response.code != 206 || !response.request.url.isHttps) {
                throw IOException("Não foi possível confirmar suporte seguro a HTTP Range (HTTP ${response.code}).")
            }
            val responseMime = response.header("Content-Type")
                ?.substringBefore(';')?.trim()?.lowercase(java.util.Locale.ROOT)
            val requestedMime = expectedMimeType.substringBefore(';').trim().lowercase(java.util.Locale.ROOT)
            if (responseMime != null && responseMime != requestedMime && responseMime != "application/octet-stream") {
                throw IOException("O tipo MIME da sondagem não corresponde à faixa solicitada.")
            }
            val range = parseVideoCacheContentRange(response.header("Content-Range"))
                ?: throw IOException("A fonte retornou Content-Range inválido na sondagem.")
            if (range.start != 0L || range.endInclusive != 0L) {
                throw IOException("A fonte retornou intervalo inválido na sondagem.")
            }
            range.totalBytes
        }
    }

    private fun segmentLength(index: Int, count: Int, total: Long): Long =
        minOf(segmentBytes, total - index * segmentBytes)

    private fun segmentName(index: Int) = index.toString().padStart(8, '0') + ".part"

    companion object {
        const val DEFAULT_WORKERS = 6
        const val DEFAULT_SEGMENT_BYTES = 8L * 1024L * 1024L
        private const val MAX_ATTEMPTS = 4
    }
}
