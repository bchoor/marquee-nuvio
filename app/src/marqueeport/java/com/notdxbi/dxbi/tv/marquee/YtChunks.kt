package com.notdxbi.dxbi.tv.marquee

import androidx.media3.datasource.DataSource

/** The Play build plays no YouTube files itself, so every address goes straight through */
class YtChunks(private val upstream: DataSource.Factory) : DataSource.Factory {
    override fun createDataSource(): DataSource = upstream.createDataSource()
}
