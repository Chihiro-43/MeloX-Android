package com.lladlam.melox.playback

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.datasource.cache.Cache
import androidx.media3.datasource.cache.CacheDataSource

/** Route on the original identity, then resolve before either byte source sees a DataSpec. */
@OptIn(UnstableApi::class)
internal class ResolvedMediaSources(
    cached: DataSource.Factory,
    uncached: DataSource.Factory,
    resolver: ResolvingDataSource.Resolver,
) : DataSource.Factory {
    private val ordinary = ResolvingDataSource.Factory(cached, resolver)
    private val plugin = ResolvingDataSource.Factory(uncached, resolver)

    override fun createDataSource(): DataSource = PluginCacheRoutingDataSource(this)

    fun createRoute(dynamic: Boolean): DataSource = (if (dynamic) plugin else ordinary).createDataSource()

    companion object {
        fun create(cache: Cache, upstream: DataSource.Factory, resolver: ResolvingDataSource.Resolver) =
            ResolvedMediaSources(
                CacheDataSource.Factory()
                    .setCache(cache)
                    .setUpstreamDataSourceFactory(upstream)
                    .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR),
                upstream,
                resolver,
            )
    }
}
