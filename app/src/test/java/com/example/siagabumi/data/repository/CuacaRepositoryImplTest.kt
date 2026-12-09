package com.example.siagabumi.data.repository

import com.example.siagabumi.data.local.dao.CacheMetaDao
import com.example.siagabumi.data.local.dao.CuacaDao
import com.example.siagabumi.data.local.dao.FavoritDao
import com.example.siagabumi.data.local.dao.WilayahDao
import com.example.siagabumi.data.local.entity.CacheMetaEntity
import com.example.siagabumi.data.local.entity.FavoritEntity
import com.example.siagabumi.data.local.entity.PrakiraanEntity
import com.example.siagabumi.data.local.entity.WilayahEntity
import com.example.siagabumi.data.remote.CuacaApi
import com.example.siagabumi.data.remote.dto.CuacaDataDto
import com.example.siagabumi.data.remote.dto.CuacaItemDto
import com.example.siagabumi.data.remote.dto.CuacaResponseDto
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.runTest
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.HttpException
import retrofit2.Response

class CuacaRepositoryImplTest {

    private class FakeCuacaDao : CuacaDao() {
        val store = MutableStateFlow<List<PrakiraanEntity>>(emptyList())

        override fun getPrakiraanByAdm4(adm4: String): Flow<List<PrakiraanEntity>> =
            store.map { list -> list.filter { it.adm4 == adm4 } }

        override suspend fun countByAdm4(adm4: String): Int =
            store.value.count { it.adm4 == adm4 }

        override suspend fun insertAll(list: List<PrakiraanEntity>) {
            store.value = store.value + list
        }

        override suspend fun deleteByAdm4(adm4: String) {
            store.value = store.value.filterNot { it.adm4 == adm4 }
        }
    }

    private class FakeFavoritDao : FavoritDao {
        override fun getAllFavorit(): Flow<List<FavoritEntity>> = flowOf(emptyList())
        override fun isFavorit(adm4: String): Flow<Boolean> = flowOf(false)
        override suspend fun isFavoritSync(adm4: String): Boolean = false
        override suspend fun insertFavorit(favorit: FavoritEntity) {}
        override suspend fun deleteFavorit(adm4: String) {}
    }

    private class FakeCacheMetaDao : CacheMetaDao {
        private val map = mutableMapOf<String, Long>()
        override fun getLastUpdated(key: String): Flow<Long?> = flowOf(map[key])
        override suspend fun getLastUpdatedSync(key: String): Long? = map[key]
        override suspend fun setLastUpdated(meta: CacheMetaEntity) {
            map[meta.key] = meta.lastUpdated
        }
    }

    private class FakeWilayahDao(
        private val alternatives: List<String> = emptyList()
    ) : WilayahDao {
        override fun searchWilayah(query: String): Flow<List<WilayahEntity>> = flowOf(emptyList())
        override suspend fun getWilayahByKode(kode: String): WilayahEntity? = null
        override suspend fun findLevel4Wilayah(kode: String): WilayahEntity? = null
        override suspend fun findAlternativeLevel4Codes(prefix: String, excludeKode: String, limit: Int): List<String> =
            alternatives.take(limit)
        override suspend fun findFirstLevel4ByName(name: String): WilayahEntity? = null
        override suspend fun countWilayah(): Int = 0
        override suspend fun insertAll(list: List<WilayahEntity>) {}
        override suspend fun deleteAll() {}
    }

    private fun sampleResponse(): CuacaResponseDto {
        return CuacaResponseDto(
            data = listOf(
                CuacaDataDto(
                    cuaca = listOf(
                        listOf(
                            CuacaItemDto(
                                datetime = "2026-12-09T03:00:00Z",
                                localDatetime = "2026-12-09 10:00:00",
                                t = 29.0,
                                weatherDesc = "Cerah Berawan",
                                weatherDescEn = "Partly Cloudy",
                                hu = 70.0,
                                ws = 5.0,
                                wd = "E",
                                tcc = 40.0,
                                tp = 0.0
                            )
                        )
                    )
                )
            )
        )
    }

    @Test
    fun refreshCuaca_fallsBackToSiblingOn404_andCachesUnderRequestedAdm4() = runTest {
        val cuacaDao = FakeCuacaDao()
        val api = object : CuacaApi {
            override suspend fun getPrakiraanCuaca(adm4: String): CuacaResponseDto {
                if (adm4 == "32.76.01.1001") {
                    throw HttpException(Response.error<Any>(404, "Not found".toResponseBody(null)))
                }
                if (adm4 == "32.76.01.1006") {
                    return sampleResponse()
                }
                throw HttpException(Response.error<Any>(404, "Not found".toResponseBody(null)))
            }
        }

        val repo = CuacaRepositoryImpl(
            cuacaApi = api,
            cuacaDao = cuacaDao,
            favoritDao = FakeFavoritDao(),
            cacheMetaDao = FakeCacheMetaDao(),
            wilayahDao = FakeWilayahDao(alternatives = listOf("32.76.01.1006"))
        )

        val result = repo.refreshCuaca("32.76.01.1001", force = true)
        assertTrue(result.isSuccess)
        assertEquals(1, cuacaDao.countByAdm4("32.76.01.1001"))
    }

    @Test
    fun refreshCuaca_retriesOn429AndSucceeds() = runTest {
        val cuacaDao = FakeCuacaDao()
        var attempts = 0
        val api = object : CuacaApi {
            override suspend fun getPrakiraanCuaca(adm4: String): CuacaResponseDto {
                attempts++
                if (attempts == 1) {
                    throw HttpException(Response.error<Any>(429, "Too Many Requests".toResponseBody(null)))
                }
                return sampleResponse()
            }
        }

        val repo = CuacaRepositoryImpl(
            cuacaApi = api,
            cuacaDao = cuacaDao,
            favoritDao = FakeFavoritDao(),
            cacheMetaDao = FakeCacheMetaDao(),
            wilayahDao = FakeWilayahDao()
        )

        val result = repo.refreshCuaca("31.71.03.1001", force = true)
        assertTrue(result.isSuccess)
        assertEquals(2, attempts)
        assertEquals(1, cuacaDao.countByAdm4("31.71.03.1001"))
    }

    @Test
    fun refreshCuaca_returnsFailureWhenDataIsEmpty() = runTest {
        val cuacaDao = FakeCuacaDao()
        val api = object : CuacaApi {
            override suspend fun getPrakiraanCuaca(adm4: String): CuacaResponseDto {
                return CuacaResponseDto(data = emptyList())
            }
        }

        val repo = CuacaRepositoryImpl(
            cuacaApi = api,
            cuacaDao = cuacaDao,
            favoritDao = FakeFavoritDao(),
            cacheMetaDao = FakeCacheMetaDao(),
            wilayahDao = FakeWilayahDao()
        )

        val result = repo.refreshCuaca("31.71.03.1001", force = true)
        assertTrue(result.isFailure)
    }
}
