package com.example.siagabumi.data.repository

import com.example.siagabumi.data.local.dao.CacheMetaDao
import com.example.siagabumi.data.local.dao.CuacaDao
import com.example.siagabumi.data.local.dao.FavoritDao
import com.example.siagabumi.data.local.entity.CacheMetaEntity
import com.example.siagabumi.data.local.entity.FavoritEntity
import com.example.siagabumi.data.mapper.CuacaMapper
import com.example.siagabumi.data.remote.CuacaApi
import com.example.siagabumi.domain.model.PrakiraanCuaca
import com.example.siagabumi.domain.model.Wilayah
import com.example.siagabumi.domain.repository.CuacaRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import com.example.siagabumi.data.local.dao.WilayahDao
import com.example.siagabumi.data.local.entity.PrakiraanEntity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.ResponseBody.Companion.toResponseBody
import retrofit2.HttpException
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class CuacaRepositoryImpl @Inject constructor(
    private val cuacaApi: CuacaApi,
    private val cuacaDao: CuacaDao,
    private val favoritDao: FavoritDao,
    private val cacheMetaDao: CacheMetaDao,
    private val wilayahDao: WilayahDao
) : CuacaRepository {

    private val requestMutex = Mutex()
    private val recentFetchTimestamps = ConcurrentHashMap<String, Long>()

    companion object {
        const val CACHE_TTL_MILLIS = 6 * 60 * 60 * 1000L // 6 hours
        private const val RAPID_REFETCH_GUARD_MS = 10_000L
        private fun cacheKey(adm4: String) = "cuaca_$adm4"
    }

    override fun getPrakiraanCuaca(adm4: String): Flow<List<PrakiraanCuaca>> {
        return cuacaDao.getPrakiraanByAdm4(adm4).map { list ->
            list.map { CuacaMapper.toDomain(it) }
        }
    }

    override fun getCacheLastUpdated(adm4: String): Flow<Long?> {
        return cacheMetaDao.getLastUpdated(cacheKey(adm4))
    }

    override suspend fun refreshCuaca(adm4: String, force: Boolean): Result<Unit> {
        return try {
            val cleanAdm4 = if (adm4.isBlank() || adm4 == "{adm4}") {
                WilayahRepositoryImpl.DEFAULT_WILAYAH.kode
            } else {
                adm4.trim()
            }

            // If adm4 has fewer than 3 dots (e.g. 35.78 or 32), resolve to a level 4 child
            val resolvedAdm4 = if (cleanAdm4.count { it == '.' } < 3) {
                wilayahDao.findLevel4Wilayah(cleanAdm4)?.kode ?: cleanAdm4
            } else {
                cleanAdm4
            }

            requestMutex.withLock {
                val key = cacheKey(resolvedAdm4)
                val lastUpdated = cacheMetaDao.getLastUpdatedSync(key)
                val cachedCount = cuacaDao.countByAdm4(resolvedAdm4)
                val lastAttempt = recentFetchTimestamps[resolvedAdm4] ?: 0L
                val withinGuardWindow = (System.currentTimeMillis() - lastAttempt) < RAPID_REFETCH_GUARD_MS

                if (cachedCount > 0 && ((!force && isCacheValid(lastUpdated)) || withinGuardWindow)) {
                    return Result.success(Unit)
                }

                recentFetchTimestamps[resolvedAdm4] = System.currentTimeMillis()

                val entities = fetchWithRetryAndFallback(resolvedAdm4)
                if (entities.isEmpty()) {
                    return Result.failure(
                        IllegalStateException("Data cuaca untuk wilayah ini belum tersedia di BMKG. Coba pilih kelurahan/kecamatan lain.")
                    )
                }

                val normalizedEntities = entities.map {
                    it.copy(
                        id = "${resolvedAdm4}_${it.datetimeUtc.ifEmpty { it.localDatetime }}",
                        adm4 = resolvedAdm4
                    )
                }
                cuacaDao.replacePrakiraan(resolvedAdm4, normalizedEntities)
                if (resolvedAdm4 != cleanAdm4) {
                    val cleanEntities = normalizedEntities.map {
                        it.copy(
                            id = "${cleanAdm4}_${it.datetimeUtc.ifEmpty { it.localDatetime }}",
                            adm4 = cleanAdm4
                        )
                    }
                    cuacaDao.replacePrakiraan(cleanAdm4, cleanEntities)
                }
                cacheMetaDao.setLastUpdated(CacheMetaEntity(key, System.currentTimeMillis()))
                Result.success(Unit)
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: HttpException) {
            val message = when (e.code()) {
                404 -> "Data cuaca untuk wilayah ini belum tersedia di server BMKG. Silakan pilih kelurahan atau kecamatan terdekat."
                429 -> "Server BMKG sedang sibuk membatasi permintaan. Tunggu sebentar lalu ketuk Coba Lagi."
                else -> "Server BMKG mengalami gangguan (kode ${e.code()}). Silakan coba lagi nanti."
            }
            Result.failure(Exception(message, e))
        } catch (e: IOException) {
            Result.failure(Exception("Gagal terhubung ke server BMKG. Periksa koneksi internet Anda.", e))
        } catch (e: Exception) {
            Result.failure(Exception("Gagal memuat prakiraan cuaca: ${e.localizedMessage ?: "kesalahan tidak diketahui"}", e))
        }
    }

    private suspend fun fetchWithRetryAndFallback(resolvedAdm4: String): List<PrakiraanEntity> {
        var primaryNotFound = false
        try {
            val primaryResponse = fetchWithRateLimitRetry(resolvedAdm4)
            val primaryEntities = CuacaMapper.toPrakiraanList(resolvedAdm4, primaryResponse)
            if (primaryEntities.isNotEmpty()) {
                return primaryEntities
            }
        } catch (e: HttpException) {
            if (e.code() == 404) {
                primaryNotFound = true
            } else {
                throw e
            }
        }

        // Fallback to valid sibling adm4 in the same kecamatan/kabupaten when BMKG lacks data for this specific village
        val candidates = buildFallbackCandidates(resolvedAdm4)
        for (candidate in candidates) {
            try {
                delay(250)
                val fallbackResp = cuacaApi.getPrakiraanCuaca(candidate)
                val fallbackEntities = CuacaMapper.toPrakiraanList(candidate, fallbackResp)
                if (fallbackEntities.isNotEmpty()) {
                    return fallbackEntities
                }
            } catch (e: HttpException) {
                if (e.code() == 404) continue
                if (e.code() == 429) throw e
            }
        }

        if (primaryNotFound) {
            throw HttpException(
                retrofit2.Response.error<Any>(
                    404,
                    "".toResponseBody(null)
                )
            )
        }
        return emptyList()
    }

    private suspend fun fetchWithRateLimitRetry(adm4: String): com.example.siagabumi.data.remote.dto.CuacaResponseDto {
        return try {
            cuacaApi.getPrakiraanCuaca(adm4)
        } catch (e: HttpException) {
            if (e.code() == 429) {
                delay(1500)
                cuacaApi.getPrakiraanCuaca(adm4)
            } else {
                throw e
            }
        }
    }

    private suspend fun buildFallbackCandidates(adm4: String): List<String> {
        val candidates = LinkedHashSet<String>()
        val parts = adm4.split('.')
        if (parts.size == 4) {
            val adm3 = "${parts[0]}.${parts[1]}.${parts[2]}"
            val adm2 = "${parts[0]}.${parts[1]}"

            wilayahDao.findAlternativeLevel4Codes(adm3, adm4, limit = 3).forEach {
                candidates.add(it)
            }
            if (parts[3] == "1001") {
                candidates.add("$adm3.2001")
                candidates.add("$adm3.1002")
            }
            if (candidates.size < 3) {
                wilayahDao.findAlternativeLevel4Codes(adm2, adm4, limit = 2).forEach {
                    candidates.add(it)
                }
            }
        }
        return candidates.take(3)
    }

    override fun isFavorit(adm4: String): Flow<Boolean> {
        return favoritDao.isFavorit(adm4)
    }

    override suspend fun toggleFavorit(wilayah: Wilayah) {
        val isFav = favoritDao.isFavoritSync(wilayah.kode)
        if (isFav) {
            favoritDao.deleteFavorit(wilayah.kode)
        } else {
            val parts = wilayah.namaLengkap.split(",").map { it.trim() }
            val desa = parts.getOrNull(0) ?: wilayah.nama
            val kec = parts.getOrNull(1) ?: ""
            val kot = parts.getOrNull(2) ?: ""
            val prov = parts.getOrNull(3) ?: ""

            favoritDao.insertFavorit(
                FavoritEntity(
                    adm4 = wilayah.kode,
                    desa = desa,
                    kecamatan = kec,
                    kotkab = kot,
                    provinsi = prov
                )
            )
        }
    }

    override fun getAllFavorit(): Flow<List<Wilayah>> {
        return favoritDao.getAllFavorit().map { list ->
            list.map { fav ->
                val namaLengkap = listOf(fav.desa, fav.kecamatan, fav.kotkab, fav.provinsi)
                    .filter { it.isNotEmpty() }
                    .joinToString(", ")
                Wilayah(
                    kode = fav.adm4,
                    nama = fav.desa,
                    level = 4,
                    parentKode = null,
                    namaLengkap = namaLengkap
                )
            }
        }
    }

    private fun isCacheValid(lastUpdated: Long?): Boolean {
        if (lastUpdated == null) return false
        return (System.currentTimeMillis() - lastUpdated) < CACHE_TTL_MILLIS
    }
}
